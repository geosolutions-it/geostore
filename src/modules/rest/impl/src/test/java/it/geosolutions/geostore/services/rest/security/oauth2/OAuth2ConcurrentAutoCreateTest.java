/* ====================================================================
 *
 * Copyright (C) 2026 GeoSolutions S.A.S.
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

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import it.geosolutions.geostore.core.model.User;
import it.geosolutions.geostore.core.model.UserGroup;
import it.geosolutions.geostore.services.UserGroupService;
import it.geosolutions.geostore.services.UserService;
import it.geosolutions.geostore.services.exception.NotFoundServiceEx;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;

/**
 * Two requests for the same new user, or two new users with the same new group, can both miss the
 * lookup and both insert. The insert that loses fails on the unique name and must not end the
 * authentication.
 */
class OAuth2ConcurrentAutoCreateTest {

    private final UserService userService = mock(UserService.class);
    private final UserGroupService userGroupService = mock(UserGroupService.class);
    private OAuth2GeoStoreAuthenticationService service;

    @BeforeEach
    void setUp() {
        OAuth2Configuration configuration = new OAuth2Configuration();
        configuration.setBeanName("oidc" + OAuth2Configuration.CONFIG_NAME_SUFFIX);
        configuration.setAutoCreateUser(true);
        service =
                new OAuth2GeoStoreAuthenticationService(
                        null, userService, userGroupService, configuration);
    }

    private static User user(long id, String name) {
        User user = new User();
        user.setId(id);
        user.setName(name);
        user.setGroups(new HashSet<>());
        return user;
    }

    private static UserGroup group(long id, String name) {
        UserGroup group = new UserGroup();
        group.setId(id);
        group.setGroupName(name);
        return group;
    }

    @Test
    void userInsertedByAConcurrentRequestIsUsed() throws Exception {
        User createdByTheOtherRequest = user(7, "alice");
        when(userService.get("alice"))
                .thenThrow(new NotFoundServiceEx("not found"))
                .thenReturn(createdByTheOtherRequest);
        when(userService.insert(any(User.class)))
                .thenThrow(new DataIntegrityViolationException("unique name"));

        assertSame(createdByTheOtherRequest, service.retrieveUserWithAuthorities("alice"));
    }

    @Test
    void userInsertFailingForAnotherReasonIsRethrown() throws Exception {
        when(userService.get("alice")).thenThrow(new NotFoundServiceEx("not found"));
        when(userService.insert(any(User.class)))
                .thenThrow(new DataIntegrityViolationException("value too long"));

        assertThrows(
                DataIntegrityViolationException.class,
                () -> service.retrieveUserWithAuthorities("alice"));
    }

    @Test
    void groupInsertedByAConcurrentRequestIsUsedAndAssigned() throws Exception {
        UserGroup createdByTheOtherRequest = group(3, "analysts");
        when(userGroupService.findByAttribute(anyString(), anyList(), anyBoolean()))
                .thenReturn(Collections.emptyList());
        when(userGroupService.get("analysts")).thenReturn(null, createdByTheOtherRequest);
        when(userGroupService.insert(any(UserGroup.class)))
                .thenThrow(new DataIntegrityViolationException("unique group name"));
        User alice = user(7, "alice");

        service.finalizeGroupSync(alice, List.of("analysts"));

        verify(userGroupService).assignUserGroup(7L, 3L);
        assertTrue(alice.getGroups().contains(createdByTheOtherRequest));
    }

    @Test
    void groupAssignedByAConcurrentRequestIsKept() throws Exception {
        UserGroup analysts = group(3, "analysts");
        when(userGroupService.get("analysts")).thenReturn(analysts);
        doThrow(new DataIntegrityViolationException("duplicate membership"))
                .when(userGroupService)
                .assignUserGroup(7L, 3L);
        User stored = user(7, "alice");
        stored.getGroups().add(analysts);
        when(userService.get(7L)).thenReturn(stored);
        User alice = user(7, "alice");

        service.finalizeGroupSync(alice, List.of("analysts"));

        assertTrue(alice.getGroups().contains(analysts));
    }

    @Test
    void groupAssignmentFailingForAnotherReasonIsRethrown() throws Exception {
        when(userGroupService.get("analysts")).thenReturn(group(3, "analysts"));
        doThrow(new DataIntegrityViolationException("other constraint"))
                .when(userGroupService)
                .assignUserGroup(7L, 3L);
        when(userService.get(7L)).thenReturn(user(7, "alice"));

        assertThrows(
                DataIntegrityViolationException.class,
                () -> service.finalizeGroupSync(user(7, "alice"), List.of("analysts")));
    }

    @Test
    void groupInsertFailingForAnotherReasonIsRethrown() throws Exception {
        when(userGroupService.findByAttribute(anyString(), anyList(), anyBoolean()))
                .thenReturn(Collections.emptyList());
        when(userGroupService.get("analysts")).thenReturn(null);
        when(userGroupService.insert(any(UserGroup.class)))
                .thenThrow(new DataIntegrityViolationException("value too long"));

        assertThrows(
                DataIntegrityViolationException.class,
                () -> service.finalizeGroupSync(user(7, "alice"), List.of("analysts")));
    }
}
