package it.geosolutions.geostore.services.rest.security.oauth2;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;

import it.geosolutions.geostore.services.rest.model.SessionToken;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Keeps the session token of a completed IdP login until the client exchanges the {@code
 * tokens_key} cookie for it. Each token is kept for {@link #TOKEN_LIFETIME_SECONDS} seconds from
 * the moment it was saved, so a token saved just before older ones expire is still there when the
 * client asks for it.
 */
public class InMemoryTokenStorage implements TokenStorage<String> {

    static final long TOKEN_LIFETIME_SECONDS = 120;

    private final Cache<String, SessionToken> sessions;

    public InMemoryTokenStorage() {
        this(Ticker.systemTicker());
    }

    InMemoryTokenStorage(Ticker ticker) {
        this.sessions =
                Caffeine.newBuilder()
                        .expireAfterWrite(TOKEN_LIFETIME_SECONDS, TimeUnit.SECONDS)
                        .ticker(ticker)
                        .build();
    }

    @Override
    public SessionToken getTokenByIdentifier(String identifier) {
        return sessions.getIfPresent(identifier);
    }

    @Override
    public void removeTokenByIdentifier(String identifier) {
        sessions.invalidate(identifier);
    }

    @Override
    public void saveToken(String identifier, SessionToken token) {
        sessions.put(identifier, token);
    }

    @Override
    public String buildTokenKey() {
        return UUID.randomUUID().toString();
    }
}
