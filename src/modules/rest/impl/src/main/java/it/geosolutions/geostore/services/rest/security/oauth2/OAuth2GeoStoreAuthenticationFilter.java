/* ====================================================================
 *
 * Copyright (C) 2022-2025 GeoSolutions S.A.S.
 * http://www.geo-solutions.it
 *
 * GPLv3 + Classpath exception
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.
 *
 * ====================================================================
 *
 * This software consists of voluntary contributions made by developers
 * of GeoSolutions.  For more information on GeoSolutions, please see
 * <http://www.geo-solutions.it/>.
 *
 */
package it.geosolutions.geostore.services.rest.security.oauth2;

import static com.google.common.collect.Lists.newArrayList;
import static it.geosolutions.geostore.core.security.password.SecurityUtils.getUsername;
import static it.geosolutions.geostore.services.rest.SessionServiceDelegate.PROVIDER_KEY;
import static it.geosolutions.geostore.services.rest.security.oauth2.OAuth2Utils.*;

import it.geosolutions.geostore.core.model.User;
import it.geosolutions.geostore.core.model.UserAttribute;
import it.geosolutions.geostore.core.model.UserGroup;
import it.geosolutions.geostore.core.model.UserGroupAttribute;
import it.geosolutions.geostore.core.model.enums.Role;
import it.geosolutions.geostore.services.UserGroupService;
import it.geosolutions.geostore.services.UserService;
import it.geosolutions.geostore.services.exception.BadRequestServiceEx;
import it.geosolutions.geostore.services.exception.NotFoundServiceEx;
import it.geosolutions.geostore.services.rest.security.RestAuthenticationEntryPoint;
import it.geosolutions.geostore.services.rest.security.TokenAuthenticationCache;
import java.io.IOException;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.servlet.FilterChain;
import javax.servlet.ServletException;
import javax.servlet.ServletRequest;
import javax.servlet.ServletResponse;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.HttpSession;
import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.core.config.Configurator;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.OAuth2ClientContext;
import org.springframework.security.oauth2.client.filter.OAuth2ClientAuthenticationProcessingFilter;
import org.springframework.security.oauth2.client.http.AccessTokenRequiredException;
import org.springframework.security.oauth2.client.resource.OAuth2AccessDeniedException;
import org.springframework.security.oauth2.client.resource.UserRedirectRequiredException;
import org.springframework.security.oauth2.client.token.AccessTokenRequest;
import org.springframework.security.oauth2.client.token.grant.code.AuthorizationCodeResourceDetails;
import org.springframework.security.oauth2.common.DefaultOAuth2AccessToken;
import org.springframework.security.oauth2.common.OAuth2AccessToken;
import org.springframework.security.oauth2.provider.OAuth2Authentication;
import org.springframework.security.oauth2.provider.token.RemoteTokenServices;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.authentication.preauth.PreAuthenticatedAuthenticationToken;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Base filter class for an OAuth2 authentication filter.
 *
 * <p>This class handles OAuth2 authentication including user auto-creation, token caching, and
 * robust principal resolution (security principal -> introspection map -> JWT claims). It can
 * augment user role/groups from token claims.
 */
public abstract class OAuth2GeoStoreAuthenticationFilter
        extends OAuth2ClientAuthenticationProcessingFilter {

    private static final Logger LOGGER =
            LogManager.getLogger(OAuth2GeoStoreAuthenticationFilter.class);

    private static final String SOURCE_SERVICE_USER_GROUP_ATTRIBUTE_NAME = "sourceService";

    public static final String OAUTH2_AUTHENTICATION_KEY = "oauth2.authentication";
    public static final String OAUTH2_AUTHENTICATION_TYPE_KEY = "oauth2.authenticationType";
    public static final String OAUTH2_ACCESS_TOKEN_CHECK_KEY = "oauth2.AccessTokenCheckResponse";

    private static final String SECURITY_LOGGER_NAME =
            "it.geosolutions.geostore.services.rest.security";

    private final AuthenticationEntryPoint authEntryPoint;
    private final TokenAuthenticationCache cache;
    private volatile boolean sensitiveLoggingConfigured = false;

    @Autowired protected UserService userService;
    @Autowired protected UserGroupService userGroupService;
    protected RemoteTokenServices tokenServices;
    protected OAuth2Configuration configuration;

    public OAuth2GeoStoreAuthenticationFilter(
            RemoteTokenServices tokenServices,
            GeoStoreOAuthRestTemplate oAuth2RestTemplate,
            OAuth2Configuration configuration,
            TokenAuthenticationCache tokenAuthenticationCache) {
        super("/**");
        super.setTokenServices(tokenServices);
        this.tokenServices = tokenServices;
        super.restTemplate = oAuth2RestTemplate;
        this.configuration = configuration;
        this.authEntryPoint = configuration.getAuthenticationEntryPoint();
        this.cache = tokenAuthenticationCache;
    }

    public UserService getUserService() {
        return userService;
    }

    public void setUserService(UserService userService) {
        this.userService = userService;
    }

    public UserGroupService getUserGroupService() {
        return userGroupService;
    }

    public void setUserGroupService(UserGroupService userGroupService) {
        this.userGroupService = userGroupService;
    }

    public RemoteTokenServices getTokenServices() {
        return tokenServices;
    }

    public void setTokenServices(RemoteTokenServices tokenServices) {
        this.tokenServices = tokenServices;
    }

    public OAuth2Configuration getConfiguration() {
        return configuration;
    }

    public void setConfiguration(OAuth2Configuration configuration) {
        this.configuration = configuration;
    }

    @Override
    public void doFilter(ServletRequest req, ServletResponse res, FilterChain chain)
            throws IOException, ServletException {
        configureSensitiveLogging();
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (configuration.isEnabled() && !configuration.isInvalid() && authentication == null) {
            super.doFilter(req, res, chain);
        } else if (req instanceof HttpServletRequest) {
            addRequestAttributes((HttpServletRequest) req, authentication);
        }
        if (configuration.isEnabled() && configuration.isInvalid()) {
            LOGGER.info(
                    "Skipping configured OAuth2 authentication. One or more mandatory properties are missing (clientId, clientSecret, authorizationUri, tokenUri).");
        }
        chain.doFilter(req, res);
    }

    @Override
    public Authentication attemptAuthentication(
            HttpServletRequest request, HttpServletResponse response) {

        Authentication authentication;
        String token = OAuth2Utils.tokenFromParamsOrBearer(ACCESS_TOKEN_PARAM, request);

        if (token != null) {
            request.setAttribute(OAUTH2_AUTHENTICATION_TYPE_KEY, OAuth2AuthenticationType.BEARER);
        } else {
            request.setAttribute(OAUTH2_AUTHENTICATION_TYPE_KEY, OAuth2AuthenticationType.USER);
        }

        if (token != null) {
            authentication = cache.get(token);
            if (authentication == null) {
                authentication =
                        authenticateAndUpdateCache(
                                request, response, token, new DefaultOAuth2AccessToken(token));
            } else {
                TokenDetails details = tokenDetails(authentication);
                if (details != null) {
                    // Expose the cached tokens and provider to downstream handlers (the
                    // logout endpoint above all) BEFORE any re-authentication: once the
                    // access token has expired, the cached details are the only reliable
                    // source for the ID token and the provider selection.
                    exposeTokenDetails(request, token, details);
                    OAuth2AccessToken accessToken = details.getAccessToken();
                    if (accessToken.isExpired()) {
                        authentication =
                                authenticateAndUpdateCache(request, response, token, accessToken);
                    } else {
                        // Re-sync role from DB so that role changes (promotions/demotions)
                        // take effect immediately without waiting for token expiry.
                        authentication = refreshCachedUserRole(authentication, token);
                    }
                }
            }
        } else {
            // Populate the AccessTokenRequest with HTTP parameters (code, state)
            // from the callback URL. When the rest template is created programmatically
            // (e.g. by CompositeOpenIdConnectFilter), the AccessTokenRequest is not
            // request-scoped and must be manually populated.
            populateAccessTokenRequest(request);

            // Only clear OAuth2 state for non-callback requests (initial login, etc).
            // For callbacks (request contains an authorization code), clearState() would
            // destroy the preserved state needed by the AuthorizationCodeAccessTokenProvider
            // for CSRF verification against the state parameter returned by the IdP.
            if (request.getParameter("code") == null) {
                clearState();
            }
            authentication = authenticateAndUpdateCache(request, response, null, null);
            token =
                    (String)
                            Objects.requireNonNull(RequestContextHolder.getRequestAttributes())
                                    .getAttribute(ACCESS_TOKEN_PARAM, 0);
            if (token != null) {
                request.setAttribute(ACCESS_TOKEN_PARAM, token);
                request.setAttribute(
                        OAUTH2_AUTHENTICATION_TYPE_KEY, OAuth2AuthenticationType.BEARER);
                request.setAttribute(
                        ID_TOKEN_PARAM,
                        RequestContextHolder.getRequestAttributes()
                                .getAttribute(ID_TOKEN_PARAM, 0));
                request.setAttribute(
                        REFRESH_TOKEN_PARAM,
                        RequestContextHolder.getRequestAttributes()
                                .getAttribute(REFRESH_TOKEN_PARAM, 0));
            }
        }

        return authentication;
    }

    private TokenDetails tokenDetails(Authentication authentication) {
        Object details = authentication != null ? authentication.getDetails() : null;
        return (details instanceof TokenDetails) ? (TokenDetails) details : null;
    }

    /**
     * Publishes the cached token details as request attributes so that downstream handlers (the
     * session/logout endpoint in particular) can resolve the provider, the ID token and the refresh
     * token even when the access token is expired and re-authentication fails.
     */
    private void exposeTokenDetails(
            HttpServletRequest request, String token, TokenDetails details) {
        request.setAttribute(PROVIDER_KEY, details.getProvider());
        request.setAttribute(ACCESS_TOKEN_PARAM, token);
        if (details.getIdToken() != null) {
            request.setAttribute(ID_TOKEN_PARAM, details.getIdToken());
        }
        OAuth2AccessToken cached = details.getAccessToken();
        if (cached != null
                && cached.getRefreshToken() != null
                && cached.getRefreshToken().getValue() != null) {
            request.setAttribute(REFRESH_TOKEN_PARAM, cached.getRefreshToken().getValue());
        }
    }

    /**
     * Re-reads the user's current role from the database and, if it has changed since the
     * authentication was cached, rebuilds the authentication with the updated authority. This
     * ensures that role changes (promotions/demotions via admin UI or DB) take effect immediately
     * without waiting for token expiry or cache eviction.
     */
    private Authentication refreshCachedUserRole(Authentication authentication, String token) {
        Object principal = authentication.getPrincipal();
        if (!(principal instanceof User)) {
            return authentication;
        }
        User cachedUser = (User) principal;
        String username = cachedUser.getName();
        if (username == null || userService == null) {
            return authentication;
        }
        try {
            User dbUser = userService.get(username);
            if (dbUser != null && dbUser.getRole() != cachedUser.getRole()) {
                LOGGER.info(
                        "Role changed in DB for user '{}': {} -> {}. Updating cached authentication.",
                        username,
                        cachedUser.getRole(),
                        dbUser.getRole());
                cachedUser.setRole(dbUser.getRole());
                SimpleGrantedAuthority authority =
                        new SimpleGrantedAuthority("ROLE_" + dbUser.getRole().toString());
                PreAuthenticatedAuthenticationToken updated =
                        new PreAuthenticatedAuthenticationToken(
                                cachedUser,
                                authentication.getCredentials(),
                                Collections.singletonList(authority));
                updated.setDetails(authentication.getDetails());
                cache.putCacheEntry(token, updated);
                return updated;
            }
        } catch (NotFoundServiceEx e) {
            LOGGER.debug("User '{}' not found in DB during role refresh.", username);
        }
        return authentication;
    }

    private Authentication authenticateAndUpdateCache(
            HttpServletRequest request,
            HttpServletResponse response,
            String token,
            OAuth2AccessToken accessToken) {
        final String requestToken = token;
        Authentication authentication = performOAuthAuthentication(request, response, accessToken);
        if (authentication != null) {
            SecurityContextHolder.getContext().setAuthentication(authentication);
            TokenDetails tokenDetails = tokenDetails(authentication);
            if (tokenDetails != null) {
                OAuth2AccessToken accessTokenDetails = tokenDetails.getAccessToken();
                if (accessTokenDetails != null) {
                    token = accessTokenDetails.getValue();
                    Objects.requireNonNull(RequestContextHolder.getRequestAttributes())
                            .setAttribute(ACCESS_TOKEN_PARAM, accessTokenDetails.getValue(), 0);
                    if (accessTokenDetails.getRefreshToken() != null
                            && accessTokenDetails.getRefreshToken().getValue() != null) {
                        RequestContextHolder.getRequestAttributes()
                                .setAttribute(
                                        REFRESH_TOKEN_PARAM,
                                        accessTokenDetails.getRefreshToken().getValue(),
                                        0);
                    }
                }
                if (tokenDetails.getIdToken() != null) {
                    Objects.requireNonNull(RequestContextHolder.getRequestAttributes())
                            .setAttribute(ID_TOKEN_PARAM, tokenDetails.getIdToken(), 0);
                }
            }
            if (token != null) {
                cache.putCacheEntry(token, authentication);
            } else {
                LOGGER.info("Skipping cache insert: no access token available yet.");
            }
            // Also cache under the token the client actually presented when it differs from
            // the one resolved from the rest template context: bearer requests always look up
            // the cache with the token they hold, so a key mismatch would force a remote
            // re-authentication on every request and break logout (no cached TokenDetails).
            if (requestToken != null && !requestToken.equals(token)) {
                cache.putCacheEntry(requestToken, authentication);
            }
        }
        Objects.requireNonNull(RequestContextHolder.getRequestAttributes())
                .setAttribute(PROVIDER_KEY, configuration.getProvider(), 0);
        return authentication;
    }

    /**
     * Populates the rest template's AccessTokenRequest with the HTTP request parameters. This is
     * required when the rest template is created programmatically (not via Spring's request-scoped
     * proxy) so that the authorization code and state parameters from the OAuth2 callback URL are
     * available to the AuthorizationCodeAccessTokenProvider.
     */
    private void populateAccessTokenRequest(HttpServletRequest request) {
        OAuth2ClientContext clientContext = restTemplate.getOAuth2ClientContext();
        AccessTokenRequest accessTokenRequest = clientContext.getAccessTokenRequest();
        if (accessTokenRequest == null) return;

        String code = request.getParameter("code");
        if (code != null) {
            // Reset the AccessTokenRequest to a clean state before populating.
            // The same instance is shared across requests (not request-scoped), so
            // stale stateKey/preservedState from previous requests would trigger
            // CSRF checks in AuthorizationCodeAccessTokenProvider.
            accessTokenRequest.setStateKey(null);
            accessTokenRequest.setPreservedState(null);
            accessTokenRequest.setAuthorizationCode(code);
            // Drop any token left in the shared client context by a previous session:
            // OAuth2RestTemplate would return it instead of exchanging the fresh code
            // (or, once expired, attempt a refresh with a dead refresh token, failing
            // every login until restart).
            clientContext.setAccessToken(null);
            // Set currentUri to the configured redirect URI (not the actual request URL)
            // so the token exchange sends the correct redirect_uri to the IdP.
            // The actual request URL may differ due to reverse proxy or path rewriting.
            accessTokenRequest.setCurrentUri(configuration.getRedirectUri());
            LOGGER.info(
                    "Populated AccessTokenRequest with authorization code from callback (code length={})",
                    code.length());
        } else {
            LOGGER.info(
                    "No authorization code in callback request (URI={})", request.getRequestURI());
        }
    }

    private void clearState() {
        OAuth2ClientContext clientContext = restTemplate.getOAuth2ClientContext();
        // The client context is shared across requests: a token left behind by a previous
        // session must not be reused for a new unauthenticated login attempt.
        clientContext.setAccessToken(null);
        final AccessTokenRequest accessTokenRequest = clientContext.getAccessTokenRequest();
        if (accessTokenRequest != null && accessTokenRequest.getStateKey() != null) {
            clientContext.removePreservedState(accessTokenRequest.getStateKey());
        }
        if (accessTokenRequest != null) {
            try {
                accessTokenRequest.setAuthorizationCode(null);
                accessTokenRequest.remove(ACCESS_TOKEN_PARAM);
            } finally {
                SecurityContextHolder.clearContext();
                HttpServletRequest request =
                        ((ServletRequestAttributes)
                                        Objects.requireNonNull(
                                                RequestContextHolder.getRequestAttributes()))
                                .getRequest();
                HttpSession session = request.getSession(false);
                if (session != null) {
                    session.invalidate();
                }
                LOGGER.info("Cleaned out Session Access Token Request!");
            }
        }
    }

    protected Authentication performOAuthAuthentication(
            HttpServletRequest request,
            HttpServletResponse response,
            OAuth2AccessToken accessToken) {
        LOGGER.info("About to perform remote authentication.");
        debugSensitive("Access Token: {}", accessToken);
        String principal = null;
        PreAuthenticatedAuthenticationToken result = null;
        try {
            LOGGER.info("Trying to get the pre-authenticated principal.");
            principal = getPreAuthenticatedPrincipal(request, response, accessToken);
        } catch (IOException | ServletException e1) {
            LOGGER.error("Error obtaining pre-authenticated principal: {}", e1.getMessage(), e1);
        }

        LOGGER.info("Pre-authenticated principal = {}, trying to authenticate", principal);

        if (StringUtils.isNotBlank(principal)) {
            result = createPreAuthentication(principal, request, response);
        }
        return result;
    }

    /**
     * Resolve principal with fallbacks: 1) Spring security principal 2) Introspection/extension map
     * 3) JWT claims (ID Token, else Access Token, else bearer param)
     */
    protected String getPreAuthenticatedPrincipal(
            HttpServletRequest req, HttpServletResponse resp, OAuth2AccessToken accessToken)
            throws IOException, ServletException {

        // 0) Configure and attach tokens to the rest template
        LOGGER.info("Configuring the REST Resource Template");
        configureRestTemplate();

        if (accessToken != null && StringUtils.isNotEmpty(accessToken.getValue())) {
            LOGGER.info("Setting the access token on the OAuth2ClientContext");
            restTemplate.getOAuth2ClientContext().setAccessToken(accessToken);
        }

        // 1) Setup services
        LOGGER.info("Setting up OAuth2 Filter services and resource template");
        setRestTemplate(restTemplate);
        setTokenServices(tokenServices);

        // 2) Attempt authentication (introspection / user-info)
        Authentication authentication = null;
        try {
            authentication = super.attemptAuthentication(req, resp);
            req.setAttribute(OAUTH2_AUTHENTICATION_KEY, authentication);

            if (authentication instanceof OAuth2Authentication) {
                OAuth2Authentication oa = (OAuth2Authentication) authentication;
                LOGGER.info(
                        "isClientOnly={}, userAuth={}",
                        oa.isClientOnly(),
                        oa.getUserAuthentication());
            }

            // Stash Access Token Check Response (introspection result) if present
            if (authentication instanceof OAuth2Authentication) {
                OAuth2Authentication oAuth2Authentication = (OAuth2Authentication) authentication;
                Object map =
                        oAuth2Authentication
                                .getOAuth2Request()
                                .getExtensions()
                                .get(OAUTH2_ACCESS_TOKEN_CHECK_KEY);
                if (map instanceof Map) {
                    req.setAttribute(OAUTH2_ACCESS_TOKEN_CHECK_KEY, map);
                }
            }

            if (authentication != null) {
                LOGGER.info(
                        "Authenticated OAuth request for principal {}",
                        authentication.getPrincipal());
            }
        } catch (Exception e) {
            handleOAuthException(e, req, resp);
        }

        // 3) Primary: Spring's principal
        String username =
                (authentication != null ? getUsername(authentication.getPrincipal()) : null);
        if (StringUtils.isNotBlank(username)) {
            LOGGER.info("Authenticated OAuth request with user (security principal) {}", username);
            return username;
        }

        // 4) Fallback #1: introspection/extension map
        String fromExt = null;
        Object extObj = req.getAttribute(OAUTH2_ACCESS_TOKEN_CHECK_KEY);
        if (extObj instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> ext = (Map<String, Object>) extObj;

            // Prefer configured keys
            fromExt =
                    coalesce(
                            findFirstIgnoreCase(ext, configuration.getUniqueUsername()),
                            findFirstIgnoreCase(ext, configuration.getPrincipalKey()));

            // Common keys
            if (StringUtils.isBlank(fromExt)) {
                fromExt =
                        coalesce(
                                findFirstIgnoreCase(ext, "upn"),
                                findFirstIgnoreCase(ext, "preferred_username"),
                                findFirstIgnoreCase(ext, "unique_name"),
                                findFirstIgnoreCase(ext, "user_name"),
                                findFirstIgnoreCase(ext, "username"),
                                findFirstIgnoreCase(ext, "email"),
                                findFirstIgnoreCase(ext, "sub"),
                                findFirstIgnoreCase(ext, "oid"));
            }
        }
        if (StringUtils.isNotBlank(fromExt)) {
            LOGGER.info("Authenticated OAuth request with user (introspection) {}", fromExt);
            return fromExt;
        }

        // 5) Fallback #2: JWT claims (ID Token preferred, else Access Token, else bearer/param)
        String idToken = OAuth2Utils.getIdToken();
        String jwtForClaims = idToken;
        if (jwtForClaims == null && accessToken != null) jwtForClaims = accessToken.getValue();
        if (jwtForClaims == null)
            jwtForClaims = OAuth2Utils.tokenFromParamsOrBearer(ACCESS_TOKEN_PARAM, req);

        if (StringUtils.isNotBlank(jwtForClaims)) {
            JWTHelper helper = decodeAndValidateJwt(jwtForClaims);
            if (helper != null) {
                String fromJwt =
                        coalesce(
                                getClaim(helper, configuration.getUniqueUsername()),
                                getClaim(helper, configuration.getPrincipalKey()));

                if (StringUtils.isBlank(fromJwt)) {
                    fromJwt =
                            coalesce(
                                    getClaim(helper, "upn"),
                                    getClaim(helper, "preferred_username"),
                                    getClaim(helper, "unique_name"),
                                    getClaim(helper, "email"),
                                    getClaim(helper, "sub"),
                                    getClaim(helper, "oid"));
                }

                if (StringUtils.isNotBlank(fromJwt)) {
                    LOGGER.info("Authenticated OAuth request with user (JWT claims) {}", fromJwt);
                    return fromJwt;
                }
            }
        }

        // 6) Nothing worked
        LOGGER.warn(
                "Principal could not be resolved from security principal, introspection, or JWT claims.");
        setAuthErrorIfAbsent(
                req,
                "Could not resolve the user identity from the identity provider response: "
                        + "no username found in the security principal, the userinfo/introspection "
                        + "response, or the token claims. Check the principalKey/uniqueUsername "
                        + "configuration for the provider.");
        return null;
    }

    private String coalesce(String... values) {
        if (values == null) return null;
        for (String v : values) {
            if (StringUtils.isNotBlank(v)) return v;
        }
        return null;
    }

    private String getClaim(JWTHelper helper, String key) {
        if (helper == null || StringUtils.isBlank(key)) return null;
        try {
            return helper.getClaim(key, String.class);
        } catch (Exception e) {
            return null;
        }
    }

    /** Case-insensitive, searches also one nested level if the map contains sub-maps. */
    @SuppressWarnings("unchecked")
    private String findFirstIgnoreCase(Map<String, Object> map, String key) {
        if (map == null || StringUtils.isBlank(key)) return null;
        for (Map.Entry<String, Object> e : map.entrySet()) {
            if (key.equalsIgnoreCase(String.valueOf(e.getKey()))) {
                return e.getValue() != null ? String.valueOf(e.getValue()) : null;
            }
        }
        for (Object v : map.values()) {
            if (v instanceof Map) {
                String found = findFirstIgnoreCase((Map<String, Object>) v, key);
                if (StringUtils.isNotBlank(found)) return found;
            }
        }
        return null;
    }

    private void handleOAuthException(Exception e, HttpServletRequest req, HttpServletResponse resp)
            throws IOException, ServletException {
        if (e instanceof UserRedirectRequiredException
                && configuration.isEnableRedirectEntryPoint()) {
            handleUserRedirection(req, resp);
            return;
        }

        String errorDetail;
        if (e instanceof BadCredentialsException) {
            if (e.getCause() instanceof OAuth2AccessDeniedException) {
                errorDetail =
                        "The identity provider denied the token exchange: "
                                + deepestMessage(e.getCause());
                LOGGER.warn(
                        "OAuth2 access denied by provider: {}",
                        e.getCause().getMessage(),
                        e.getCause());
            } else {
                errorDetail = "Bad credentials: " + deepestMessage(e);
                LOGGER.warn("OAuth2 bad credentials: {}", e.getMessage(), e);
            }
        } else if (e instanceof ResourceAccessException
                || (e instanceof OAuth2AccessDeniedException
                        && e.getCause() instanceof ResourceAccessException)) {
            errorDetail =
                    "The identity provider token endpoint is unreachable: " + deepestMessage(e);
            LOGGER.error("Could not reach OAuth2 token endpoint: {}", deepestMessage(e), e);
        } else if (e instanceof HttpStatusCodeException) {
            errorDetail =
                    "The identity provider rejected the token validation request with status "
                            + ((HttpStatusCodeException) e).getRawStatusCode()
                            + ": the access token may be expired or revoked, or the "
                            + "userinfo/introspection endpoint may be misconfigured.";
            LOGGER.warn("OAuth2 token validation rejected by provider: {}", e.getMessage(), e);
        } else {
            errorDetail = "Authentication error: " + deepestMessage(e);
            LOGGER.warn("OAuth2 authentication error: {}", e.getMessage(), e);
        }

        req.setAttribute(RestAuthenticationEntryPoint.OAUTH2_AUTH_ERROR_KEY, errorDetail);
    }

    /** Walks the cause chain and returns the most specific (deepest) non-null message. */
    private static String deepestMessage(Throwable t) {
        String message = t.getMessage();
        Throwable current = t;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
            if (current.getMessage() != null) message = current.getMessage();
        }
        return message != null ? message : t.getClass().getSimpleName();
    }

    /**
     * Records the reason of an authentication failure so that downstream handlers (the login
     * callback, the REST entry point) can report the actual cause to the client instead of a
     * generic failure. The first recorded reason wins: later, more generic ones do not overwrite
     * it.
     */
    private void setAuthErrorIfAbsent(HttpServletRequest request, String message) {
        if (request != null
                && request.getAttribute(RestAuthenticationEntryPoint.OAUTH2_AUTH_ERROR_KEY)
                        == null) {
            request.setAttribute(RestAuthenticationEntryPoint.OAUTH2_AUTH_ERROR_KEY, message);
        }
    }

    private void handleUserRedirection(HttpServletRequest req, HttpServletResponse resp)
            throws IOException, ServletException {
        if (req.getRequestURI().contains(configuration.getProvider() + "/login")) {
            authEntryPoint.commence(req, resp, null);
        } else {
            if (resp.getStatus() != 302) {
                final AccessTokenRequest accessTokenRequest =
                        restTemplate.getOAuth2ClientContext().getAccessTokenRequest();
                if (accessTokenRequest.getPreservedState() != null
                        && accessTokenRequest.getStateKey() != null) {
                    accessTokenRequest.remove("state");
                    accessTokenRequest.remove(accessTokenRequest.getStateKey());
                    accessTokenRequest.setPreservedState(null);
                }
            }
        }
    }

    /** Configures the REST template with values from the OAuth2 configuration. */
    protected void configureRestTemplate() {
        AuthorizationCodeResourceDetails details =
                (AuthorizationCodeResourceDetails) restTemplate.getResource();

        details.setClientId(configuration.getClientId());
        details.setClientSecret(configuration.getClientSecret());
        this.tokenServices.setClientId(configuration.getClientId());
        this.tokenServices.setClientSecret(configuration.getClientSecret());
        details.setAccessTokenUri(configuration.getAccessTokenUri());
        details.setUserAuthorizationUri(configuration.getAuthorizationUri());
        details.setPreEstablishedRedirectUri(configuration.getRedirectUri());
        this.tokenServices.setCheckTokenEndpointUrl(configuration.getCheckTokenEndpointUrl());

        final String scopesJoined =
                (configuration.getScopes() == null)
                        ? ""
                        : Stream.of(configuration.getScopes()).collect(Collectors.joining(","));
        details.setScope(parseScopes(scopesJoined));
    }

    private void configureSensitiveLogging() {
        if (!sensitiveLoggingConfigured && configuration.isLogSensitiveInfo()) {
            sensitiveLoggingConfigured = true;
            Configurator.setLevel(SECURITY_LOGGER_NAME, Level.DEBUG);
            LOGGER.warn(
                    "logSensitiveInfo is ENABLED for provider '{}'. "
                            + "Security logger '{}' set to DEBUG. "
                            + "Token contents and credentials may appear in logs. "
                            + "Do NOT use in production.",
                    configuration.getProvider(),
                    SECURITY_LOGGER_NAME);
        }
    }

    /**
     * Logs potentially sensitive details (token values, claim contents, resolved roles/groups) only
     * when the provider explicitly enables {@code logSensitiveInfo}. Raising the logger level alone
     * is not enough: this prevents tokens and claims from leaking into DEBUG logs enabled for
     * ordinary troubleshooting.
     */
    private void debugSensitive(String message, Object... args) {
        if (configuration != null && configuration.isLogSensitiveInfo()) {
            LOGGER.debug(message, args);
        }
    }

    protected List<String> parseScopes(String commaSeparatedScopes) {
        List<String> scopes = newArrayList();
        if (StringUtils.isBlank(commaSeparatedScopes)) return scopes;
        Collections.addAll(scopes, commaSeparatedScopes.split(","));
        return scopes;
    }

    /**
     * Create PreAuthenticatedAuthenticationToken from resolved username. Uses token claims to
     * optionally augment roles/groups.
     */
    public PreAuthenticatedAuthenticationToken createPreAuthentication(
            String username, HttpServletRequest request, HttpServletResponse response) {

        if (StringUtils.isBlank(username)) {
            LOGGER.error("Cannot create authentication: empty username.");
            return null;
        }

        LOGGER.info("Retrieving user with authorities for username: {}", username);
        User user = retrieveUserWithAuthorities(username, request, response);
        if (user == null) {
            LOGGER.error("User retrieval failed for username: {}", username);
            setAuthErrorIfAbsent(
                    request,
                    "User '"
                            + username
                            + "' was authenticated by the identity provider but could not be "
                            + "found or created in GeoStore (check autoCreateUser and the "
                            + "server logs).");
            return null;
        }
        // Mark the user as trusted (externally authenticated via OAuth2/OIDC).
        // This prevents getAuthUserDetails() from doing a redundant DB lookup —
        // the User object already carries role and groups resolved from token claims.
        user.setTrusted(true);

        // Collect both ID token and access token for claim enrichment.
        // Some claims (e.g. realm_access, resource_access) are only in the access token,
        // while others (e.g. email, name) are only in the ID token.
        String idToken = OAuth2Utils.getIdToken();
        OAuth2AccessToken accessToken = null;
        try {
            accessToken = restTemplate.getOAuth2ClientContext().getAccessToken();
        } catch (Exception e) {
            LOGGER.debug("No access token in context yet.", e);
        }

        String idTokenValue = idToken;
        String accessTokenValue = accessToken != null ? accessToken.getValue() : null;
        // Use ID token as primary, access token as fallback
        String tokenForClaims = (idTokenValue != null) ? idTokenValue : accessTokenValue;
        LOGGER.info(
                "Token selection for claims: idToken={}, accessToken={}, using={}",
                idTokenValue != null ? "present" : "null",
                accessTokenValue != null ? "present" : "null",
                tokenForClaims != null
                        ? (tokenForClaims.equals(idTokenValue) ? "ID_TOKEN" : "ACCESS_TOKEN")
                        : "NONE");
        if (StringUtils.isNotBlank(tokenForClaims)
                && (StringUtils.isNotBlank(configuration.getGroupsClaim())
                        || StringUtils.isNotBlank(configuration.getRolesClaim()))) {
            // Read userinfo/introspection response stored by getPreAuthenticatedPrincipal()
            @SuppressWarnings("unchecked")
            Map<String, Object> userinfoMap =
                    (Map<String, Object>) request.getAttribute(OAUTH2_ACCESS_TOKEN_CHECK_KEY);
            addAuthoritiesFromToken(user, tokenForClaims, accessTokenValue, userinfoMap);
        }

        // Build the auth token AFTER claim processing so the granted authority
        // reflects the role resolved from token claims, not the stale DB role.
        SimpleGrantedAuthority authority =
                new SimpleGrantedAuthority("ROLE_" + user.getRole().toString());
        PreAuthenticatedAuthenticationToken authenticationToken =
                new PreAuthenticatedAuthenticationToken(
                        user, null, Collections.singletonList(authority));

        authenticationToken.setDetails(
                new TokenDetails(accessToken, idToken, configuration.getBeanName()));
        return authenticationToken;
    }

    /**
     * Decode and validate a JWT (ID token or access token). Returns null if the token is null or
     * cannot be decoded. (Kept protected for potential subclass use.)
     */
    protected JWTHelper decodeAndValidateJwt(String jwt) {
        if (jwt == null) {
            LOGGER.warn("No JWT provided for decoding.");
            return null;
        }
        try {
            return new JWTHelper(jwt);
        } catch (Exception e) {
            LOGGER.error("Failed to decode or validate JWT", e);
            return null;
        }
    }

    /**
     * Add authorities from token claims: - recompute Role if roles claim is present (supports
     * demotion), - reconcile remote groups for THIS provider against IdP groups. Delegates to the
     * overloaded version with a null userinfo map.
     */
    protected void addAuthoritiesFromToken(User user, String tokenString) {
        addAuthoritiesFromToken(user, tokenString, null, null);
    }

    /**
     * Add authorities from token claims with optional access token and userinfo fallback. Tries the
     * primary token (usually ID token) first; if a claim is not found, falls back to the access
     * token (which in Keycloak contains realm_access, resource_access, groups, etc.), and finally
     * to the userinfo map.
     */
    @SuppressWarnings("unchecked")
    protected void addAuthoritiesFromToken(
            User user,
            String tokenString,
            String accessTokenString,
            Map<String, Object> userinfoMap) {
        LOGGER.info(
                "Syncing authorities from token claims for user '{}' (id={}, currentRole={}).",
                user.getName(),
                user.getId(),
                user.getRole());

        JWTHelper primaryHelper = null;
        try {
            primaryHelper = new JWTHelper(tokenString);
        } catch (Exception e) {
            LOGGER.warn("Primary token is not a valid JWT; will try fallbacks.", e);
        }

        // Build a separate helper for the access token (if different from the primary).
        // In Keycloak, claims like realm_access, resource_access, and groups are typically
        // only present in the access token, not in the ID token.
        JWTHelper accessHelper = null;
        if (accessTokenString != null && !accessTokenString.equals(tokenString)) {
            try {
                accessHelper = new JWTHelper(accessTokenString);
                LOGGER.info("Access token available as fallback for claim resolution.");
            } catch (Exception e) {
                LOGGER.warn("Access token is not a valid JWT; skipping as fallback.", e);
            }
        }

        // ----- Roles -----
        Role currentRole = user.getRole();
        String rolesClaimName = configuration.getRolesClaim();
        Object rawRoles = null;
        if (StringUtils.isNotBlank(rolesClaimName)) {
            // 1) Try primary token (usually ID token)
            if (primaryHelper != null) {
                rawRoles = primaryHelper.getClaim(rolesClaimName, Object.class);
                debugSensitive(
                        "Roles claim '{}' from primary token: {} (type={})",
                        rolesClaimName,
                        rawRoles,
                        rawRoles != null ? rawRoles.getClass().getSimpleName() : "null");
            }
            // 2) Fallback: access token (Keycloak puts realm_access here)
            if (rawRoles == null && accessHelper != null) {
                rawRoles = accessHelper.getClaim(rolesClaimName, Object.class);
                debugSensitive(
                        "Roles claim '{}' from access token (fallback): {} (type={})",
                        rolesClaimName,
                        rawRoles,
                        rawRoles != null ? rawRoles.getClass().getSimpleName() : "null");
            }
            // 3) Fallback: userinfo map
            if (rawRoles == null && userinfoMap != null) {
                rawRoles = ClaimPathResolver.resolveIgnoreCase(userinfoMap, rolesClaimName);
                debugSensitive(
                        "Roles claim '{}' from userinfo: {} (type={})",
                        rolesClaimName,
                        rawRoles,
                        rawRoles != null ? rawRoles.getClass().getSimpleName() : "null");
            }
        } else {
            LOGGER.info("No rolesClaim configured.");
        }

        if (rawRoles != null) {
            List<String> oidcRoles = ClaimPathResolver.toStringList(rawRoles);
            if (oidcRoles == null) oidcRoles = Collections.emptyList();
            debugSensitive(
                    "Resolved role strings from token: {} (roleMappings={})",
                    oidcRoles,
                    configuration.getRoleMappings());
            Role defaultRole = configuration.getAuthenticatedDefaultRole();
            Role newRole = computeRole(oidcRoles, defaultRole);
            user.setRole(newRole);
            LOGGER.info("User role set from token. {} -> {}", currentRole, newRole);
        } else if (StringUtils.isNotBlank(rolesClaimName)) {
            // rolesClaim is configured but missing from the token — the IdP is the
            // source of truth.  Fall back to authenticatedDefaultRole (USER by default)
            // instead of preserving whatever is in the database.
            Role defaultRole =
                    configuration.getAuthenticatedDefaultRole() != null
                            ? configuration.getAuthenticatedDefaultRole()
                            : Role.USER;
            user.setRole(defaultRole);
            LOGGER.info(
                    "Roles claim '{}' missing in token and userinfo -> "
                            + "falling back to authenticatedDefaultRole: {} (was: {})",
                    rolesClaimName,
                    defaultRole,
                    currentRole);
        } else {
            LOGGER.info("No rolesClaim configured -> preserving current role: {}", currentRole);
        }

        // ----- Groups -----
        List<String> oidcGroups = Collections.emptyList();
        String groupsClaimName = configuration.getGroupsClaim();
        if (groupsClaimName != null) {
            LOGGER.info("Resolving groups from claim '{}'", groupsClaimName);
            List<String> fromJwt = null;
            // 1) Try primary token
            if (primaryHelper != null) {
                fromJwt = primaryHelper.getClaimAsList(groupsClaimName, String.class);
                debugSensitive(
                        "Groups from primary token claim '{}': {}", groupsClaimName, fromJwt);
            }
            // 2) Fallback: access token
            if ((fromJwt == null || fromJwt.isEmpty()) && accessHelper != null) {
                fromJwt = accessHelper.getClaimAsList(groupsClaimName, String.class);
                debugSensitive(
                        "Groups from access token claim '{}' (fallback): {}",
                        groupsClaimName,
                        fromJwt);
            }
            if (fromJwt != null && !fromJwt.isEmpty()) {
                oidcGroups = fromJwt;
            } else if (userinfoMap != null) {
                // 3) Fallback: userinfo map
                List<String> fromUserinfo =
                        ClaimPathResolver.resolveAsListIgnoreCase(userinfoMap, groupsClaimName);
                debugSensitive(
                        "Groups from userinfo claim '{}': {}", groupsClaimName, fromUserinfo);
                if (fromUserinfo != null) {
                    oidcGroups = fromUserinfo;
                }
            }
            debugSensitive("Groups resolved from token/userinfo: {}", oidcGroups);
        } else {
            LOGGER.info("No groupsClaim configured -> skipping group sync.");
        }

        Map<String, String> groupMappings = configuration.getGroupMappings();
        boolean dropUnmapped = configuration.isDropUnmapped();
        if (groupMappings != null && !oidcGroups.isEmpty()) {
            List<String> mapped = new java.util.ArrayList<>();
            for (String g : oidcGroups) {
                if (g == null) continue;
                String m = groupMappings.get(g.toUpperCase(Locale.ROOT));
                if (m != null) {
                    mapped.add(m);
                    LOGGER.info("Group '{}' mapped to '{}'", g, m);
                } else if (!dropUnmapped) {
                    mapped.add(g);
                } else {
                    LOGGER.info("Group '{}' dropped (unmapped, dropUnmapped=true)", g);
                }
            }
            oidcGroups = mapped;
        }

        // Always-assigned default groups: appended to the claim-derived ones, not subject to
        // groupMappings/dropUnmapped. They flow through the normal reconciliation, so they are
        // created on the fly when missing, tagged with this provider as sourceService, and
        // assigned through the user-group service like any claim-derived group.
        List<String> defaultGroups = configuration.getDefaultGroups();
        if (defaultGroups != null && !defaultGroups.isEmpty()) {
            List<String> withDefaults = new java.util.ArrayList<>(oidcGroups);
            for (String defaultGroup : defaultGroups) {
                if (!withDefaults.contains(defaultGroup)) {
                    withDefaults.add(defaultGroup);
                }
            }
            oidcGroups = withDefaults;
            LOGGER.info(
                    "Adding configured defaultGroups {} to the groups to assign.", defaultGroups);
        }

        debugSensitive(
                "Final groups to reconcile: {} (user.role={}, user.id={})",
                oidcGroups,
                user.getRole(),
                user.getId());
        reconcileRemoteGroups(user, new LinkedHashSet<>(oidcGroups));

        // ----- Persist user after role & group sync -----
        try {
            if (userService != null) {
                debugSensitive(
                        "Persisting user '{}' (id={}, role={}, groups={})",
                        user.getName(),
                        user.getId(),
                        user.getRole(),
                        user.getGroups());
                userService.update(user);
            }
        } catch (BadRequestServiceEx | NotFoundServiceEx e) {
            LOGGER.error(
                    "Updating user with synchronized groups found in claims failed: {}",
                    e.getMessage(),
                    e);
        } catch (DataIntegrityViolationException e) {
            LOGGER.error(
                    "Updating user with synchronized groups data integrity violation: {}",
                    e.getMessage(),
                    e);
        } catch (RuntimeException e) {
            LOGGER.error(
                    "Unexpected error persisting user '{}' with groups: {}",
                    user.getName(),
                    e.getMessage(),
                    e);
        } finally {
            debugSensitive(
                    "User '{}' after sync: role={}, groups={}",
                    user.getName(),
                    user.getRole(),
                    user.getGroups());
        }
    }

    // ---------------------------------------------------------------------
    // Helpers for deterministic role and provider-scoped group reconcile
    // ---------------------------------------------------------------------

    private Role computeRole(List<String> rolesFromToken, Role defaultRole) {
        debugSensitive(
                "computeRole: rolesFromToken={}, defaultRole={}, roleMappings={}, dropUnmapped={}",
                rolesFromToken,
                defaultRole,
                configuration.getRoleMappings(),
                configuration.isDropUnmapped());
        if (rolesFromToken == null || rolesFromToken.isEmpty()) {
            Role result = (defaultRole != null) ? defaultRole : Role.USER;
            debugSensitive("computeRole: no roles in token -> returning {}", result);
            return result;
        }
        Map<String, String> roleMappings = configuration.getRoleMappings();
        boolean dropUnmapped = configuration.isDropUnmapped();
        Role resolved = (defaultRole != null) ? defaultRole : Role.USER;
        for (String r : rolesFromToken) {
            if (r == null) continue;
            String rr = r.trim();
            boolean wasMapped = false;
            if (roleMappings != null) {
                String mapped = roleMappings.get(rr.toUpperCase(Locale.ROOT));
                if (mapped != null) {
                    debugSensitive("computeRole: '{}' mapped to '{}' via roleMappings", rr, mapped);
                    rr = mapped;
                    wasMapped = true;
                } else if (dropUnmapped) {
                    debugSensitive(
                            "computeRole: '{}' not in roleMappings, dropping (dropUnmapped)", rr);
                    continue;
                } else {
                    debugSensitive(
                            "computeRole: '{}' not in roleMappings, keeping (dropUnmapped=false)",
                            rr);
                }
            }
            // Only compare against GeoStore role names if the value was explicitly mapped
            // or if there are no roleMappings configured.  Unmapped IdP role names
            // (e.g. "guest", "admin") should not accidentally match GeoStore roles.
            if (wasMapped || roleMappings == null || roleMappings.isEmpty()) {
                if (rr.equalsIgnoreCase(Role.ADMIN.name())) {
                    debugSensitive("computeRole: '{}' matches ADMIN -> returning ADMIN", rr);
                    return Role.ADMIN;
                }
                if (rr.equalsIgnoreCase(Role.USER.name())) {
                    debugSensitive("computeRole: '{}' matches USER", rr);
                    resolved = Role.USER;
                    continue;
                }
                if (rr.equalsIgnoreCase(Role.GUEST.name())) {
                    debugSensitive("computeRole: '{}' matches GUEST", rr);
                    resolved = Role.GUEST;
                }
            }
        }
        debugSensitive("computeRole: final resolved role = {}", resolved);
        return resolved;
    }

    private String normalizeGroupName(String name) {
        if (name == null) return null;
        return configuration.isGroupNamesUppercase() ? name.toUpperCase(Locale.ROOT) : name;
    }

    private Set<Long> remoteGroupIdsForCurrentProvider() {
        if (userGroupService == null || configuration == null) return Collections.emptySet();
        final String provider = configuration.getProvider();
        Set<Long> ids = new LinkedHashSet<>();
        try {
            Collection<UserGroup> groups =
                    userGroupService.findByAttribute(
                            SOURCE_SERVICE_USER_GROUP_ATTRIBUTE_NAME,
                            Collections.singletonList(provider),
                            true);
            if (groups != null) {
                for (UserGroup g : groups) {
                    if (g != null && g.getId() != null) ids.add(g.getId());
                }
            }
        } catch (Exception e) {
            LOGGER.warn(
                    "Unable to resolve remote groups for provider '{}': {}",
                    provider,
                    e.getMessage());
        }
        return ids;
    }

    private void reconcileRemoteGroups(User user, Set<String> newGroupNamesRaw) {
        final String provider = configuration.getProvider();
        if (StringUtils.isBlank(provider)) {
            LOGGER.warn("Provider name is empty; skipping remote group reconciliation.");
            return;
        }

        debugSensitive(
                "reconcileRemoteGroups: user='{}' (id={}, role={}), "
                        + "provider='{}', newGroupNames={}, "
                        + "currentGroups={} (type={})",
                user.getName(),
                user.getId(),
                user.getRole(),
                provider,
                newGroupNamesRaw,
                user.getGroups(),
                user.getGroups() != null ? user.getGroups().getClass().getSimpleName() : "null");

        if (user.getGroups() == null) {
            LOGGER.info("User groups is null, initializing empty set.");
            user.setGroups(new LinkedHashSet<>());
        }

        Set<String> newGroupNames =
                newGroupNamesRaw.stream()
                        .filter(Objects::nonNull)
                        .map(this::normalizeGroupName)
                        .collect(Collectors.toCollection(LinkedHashSet::new));

        Set<Long> providerRemoteIds = remoteGroupIdsForCurrentProvider();

        // 1) remove old remote groups for THIS provider that are not in the new set
        Set<UserGroup> toRemove =
                user.getGroups().stream()
                        .filter(
                                g ->
                                        g != null
                                                && g.getId() != null
                                                && providerRemoteIds.contains(g.getId()))
                        .filter(g -> !newGroupNames.contains(normalizeGroupName(g.getGroupName())))
                        .collect(Collectors.toCollection(LinkedHashSet::new));

        for (UserGroup g : toRemove) {
            try {
                userGroupService.deassignUserGroup(user.getId(), g.getId());
                LOGGER.info(
                        "Removed remote group '{}' for provider '{}' from user {}",
                        g.getGroupName(),
                        provider,
                        user.getId());
            } catch (NotFoundServiceEx e) {
                LOGGER.warn(
                        "Deassign failed for group '{}' from user {}: {}",
                        g.getGroupName(),
                        user.getId(),
                        e.getMessage());
            }
        }
        user.getGroups().removeAll(toRemove);

        // 2) ensure each new token group exists, is marked for this provider, and is assigned
        for (String groupName : newGroupNames) {
            UserGroup group = searchGroup(groupName);
            if (group == null) {
                group = createUserGroup(groupName); // sets sourceService=provider
                LOGGER.info("Created remote group '{}' (provider={})", groupName, provider);
            } else {
                updateGroupSourceServiceAttributes(group); // backfill provider tag
            }

            UserGroup finalGroup = group;
            boolean alreadyAssigned =
                    user.getGroups().stream()
                            .anyMatch(
                                    g -> {
                                        if (g == null) return false;
                                        if (finalGroup.getId() != null && g.getId() != null) {
                                            return Objects.equals(g.getId(), finalGroup.getId());
                                        }
                                        return Objects.equals(
                                                normalizeGroupName(g.getGroupName()),
                                                normalizeGroupName(finalGroup.getGroupName()));
                                    });
            if (!alreadyAssigned) {
                if (userGroupService != null && user.getId() != null && group.getId() != null) {
                    try {
                        userGroupService.assignUserGroup(user.getId(), group.getId());
                        LOGGER.info("Assigned user {} to group '{}'", user.getId(), groupName);
                    } catch (NotFoundServiceEx e) {
                        LOGGER.error(
                                "Assignment of user {} to group '{}' failed: {}",
                                user.getId(),
                                groupName,
                                e.getMessage());
                    } catch (DataIntegrityViolationException e) {
                        // A concurrent request for the same new user assigned the group first.
                        if (!isStoredMemberOf(user.getId(), group.getId())) {
                            throw e;
                        }
                        LOGGER.info(
                                "User {} was assigned to group '{}' by a concurrent request",
                                user.getId(),
                                groupName);
                    }
                }
                user.getGroups().add(group);
            }
        }

        Map<String, UserGroup> byName = new LinkedHashMap<>();
        for (UserGroup g : user.getGroups()) {
            byName.put(normalizeGroupName(g.getGroupName()), g);
        }
        user.setGroups(new LinkedHashSet<>(byName.values()));
    }

    private boolean isStoredMemberOf(Long userId, Long groupId) {
        if (userService == null) return false;
        User stored = userService.get(userId);
        return stored != null
                && stored.getGroups() != null
                && stored.getGroups().stream()
                        .anyMatch(g -> g != null && groupId.equals(g.getId()));
    }

    private UserGroup searchGroup(String groupName) {
        if (userGroupService == null) return null;
        if (configuration.isGroupNamesUppercase()) {
            UserGroup ug = userGroupService.get(groupName.toUpperCase());
            if (ug != null) return ug;
        }
        return userGroupService.get(groupName);
    }

    private void updateGroupSourceServiceAttributes(UserGroup group) {
        if (group == null || group.getId() == null) return;
        try {
            userGroupService.upsertAttribute(
                    group.getId(),
                    SOURCE_SERVICE_USER_GROUP_ATTRIBUTE_NAME,
                    configuration.getProvider());
        } catch (NotFoundServiceEx | BadRequestServiceEx e) {
            LOGGER.warn(
                    "Could not upsert sourceService for group '{}': {}",
                    group.getGroupName(),
                    e.getMessage());
        }
    }

    private UserGroup createUserGroup(String groupName) {
        UserGroup group = new UserGroup();
        group.setGroupName(
                configuration.isGroupNamesUppercase() ? groupName.toUpperCase() : groupName);
        group.setAttributes(
                List.of(createUserGroupSourceServiceAttribute(configuration.getProvider())));
        if (userGroupService != null) {
            try {
                long groupId = userGroupService.insert(group);
                group = userGroupService.get(groupId);
                LOGGER.info("inserted group id: {}", group.getGroupName());
            } catch (BadRequestServiceEx e) {
                LOGGER.error("Saving new group found in claims failed");
            } catch (DataIntegrityViolationException e) {
                // Another login that brings the same new group inserted it first: use that one.
                UserGroup existing = searchGroup(groupName);
                if (existing == null) {
                    throw e;
                }
                LOGGER.info(
                        "Group '{}' was created by a concurrent request; using id={}",
                        existing.getGroupName(),
                        existing.getId());
                group = existing;
            }
        }
        return group;
    }

    private UserGroupAttribute createUserGroupSourceServiceAttribute(String remoteService) {
        UserGroupAttribute userGroupAttribute = new UserGroupAttribute();
        userGroupAttribute.setName(SOURCE_SERVICE_USER_GROUP_ATTRIBUTE_NAME);
        userGroupAttribute.setValue(remoteService);
        return userGroupAttribute;
    }

    protected User retrieveUserWithAuthorities(
            String username, HttpServletRequest request, HttpServletResponse response) {
        User user = null;
        if (username != null && userService != null) {
            try {
                user = userService.get(username);
                LOGGER.info(
                        "Found existing user '{}' in DB: id={}, role={}",
                        username,
                        user.getId(),
                        user.getRole());
            } catch (NotFoundServiceEx notFoundServiceEx) {
                LOGGER.info("User '{}' not found in DB, will attempt creation.", username);
            }
        }
        if (user == null) {
            try {
                user = createUser(username, "", "");
            } catch (DataIntegrityViolationException e) {
                user = userCreatedConcurrently(username, e);
            } catch (BadRequestServiceEx | NotFoundServiceEx e) {
                LOGGER.error("Error while auto-creating the user: {}", username, e);
            }
        }
        return user;
    }

    /**
     * Another request for the same new user (a second login callback, or parallel calls with the
     * same bearer token) can insert the user between this request's lookup and its own insert,
     * which then fails on the unique user name. In that case the user is read again and used. If it
     * is still not there the insert failed for another reason, and that exception is rethrown.
     *
     * <p>This, like the same handling of groups in {@code createUserGroup} and of memberships in
     * {@code reconcileRemoteGroups}, relies on this filter running outside any transaction: each
     * database call made through the user and group services commits or rolls back on its own, so
     * the re-read runs in a new transaction. On PostgreSQL a failed insert aborts the transaction
     * it ran in, and a re-read in that same transaction would fail as well. Making this filter, or
     * a caller of it, {@code @Transactional} would break this recovery, and the unit tests, which
     * mock the services, would not notice.
     */
    private User userCreatedConcurrently(String username, DataIntegrityViolationException e) {
        try {
            User user = userService.get(username);
            LOGGER.info(
                    "User '{}' was created by a concurrent request; using id={}",
                    username,
                    user.getId());
            return user;
        } catch (NotFoundServiceEx notFound) {
            throw e;
        }
    }

    protected User createUser(String userName, String credentials, Object rawUser)
            throws BadRequestServiceEx, NotFoundServiceEx {
        User user = new User();
        user.setName(userName);
        user.setNewPassword(credentials != null ? credentials : "");
        user.setEnabled(true);
        UserAttribute userAttribute = new UserAttribute();
        userAttribute.setName(OAuth2Configuration.CONFIGURATION_NAME);
        userAttribute.setValue(configuration.getBeanName());
        user.setAttribute(Collections.singletonList(userAttribute));
        Set<UserGroup> groups = new HashSet<>();
        user.setGroups(groups);
        user.setRole(Role.USER);
        LOGGER.info(
                "createUser called for '{}': autoCreateUser={}, userService={}",
                userName,
                configuration.isAutoCreateUser(),
                userService != null ? "available" : "null");
        if (userService != null && configuration.isAutoCreateUser()) {
            long id = userService.insert(user);
            user = new User(user);
            user.setId(id);
            LOGGER.info("Persisted OIDC user '{}' with id {}", userName, id);
        } else if (userService == null) {
            LOGGER.warn("Cannot persist user '{}': userService is null", userName);
        } else {
            LOGGER.warn(
                    "User '{}' will NOT be persisted (autoCreateUser=false). "
                            + "Group assignments and role sync will not work.",
                    userName);
        }
        return user;
    }

    @Override
    public void afterPropertiesSet() {
        // Do nothing: avoid filter instantiation failing due to RestTemplate bean having session
        // scope.
    }

    @Override
    protected void successfulAuthentication(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain chain,
            Authentication authResult)
            throws IOException, ServletException {
        if (LOGGER.isDebugEnabled()) {
            LOGGER.debug(
                    "Authentication success. Updating SecurityContextHolder to contain: {}",
                    authResult);
        }
        SecurityContextHolder.getContext().setAuthentication(authResult);
        addRequestAttributes(request, authResult);
        request.setAttribute(PROVIDER_KEY, configuration.getProvider());
    }

    private void addRequestAttributes(HttpServletRequest request, Authentication authentication) {
        if (authentication != null) {
            TokenDetails tokenDetails = tokenDetails(authentication);
            if (tokenDetails != null && tokenDetails.getAccessToken() != null) {
                OAuth2AccessToken accessToken = tokenDetails.getAccessToken();
                request.setAttribute(ACCESS_TOKEN_PARAM, accessToken.getValue());
                if (tokenDetails.getIdToken() != null)
                    request.setAttribute(ID_TOKEN_PARAM, tokenDetails.getIdToken());
                if (accessToken.getRefreshToken() != null)
                    request.setAttribute(
                            REFRESH_TOKEN_PARAM, accessToken.getRefreshToken().getValue());
                request.setAttribute(PROVIDER_KEY, configuration.getProvider());
            }
        }
    }

    @Override
    protected void unsuccessfulAuthentication(
            HttpServletRequest request,
            HttpServletResponse response,
            AuthenticationException failed)
            throws IOException, ServletException {
        if (failed instanceof AccessTokenRequiredException) {
            SecurityContextHolder.clearContext();
            if (LOGGER.isDebugEnabled()) {
                LOGGER.debug("Authentication request failed:", failed);
                LOGGER.debug("Cleared SecurityContextHolder.");
            }
        }
    }

    /** Enum representing the type of OAuth2 authentication. */
    public enum OAuth2AuthenticationType {
        BEARER, // Bearer token authentication (existing access token in request headers)
        USER // Interactive OAuth2 login authentication
    }
}
