package it.geosolutions.geostore.services.rest.security.oauth2;

import static it.geosolutions.geostore.services.rest.security.oauth2.InMemoryTokenStorage.TOKEN_LIFETIME_SECONDS;

import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import it.geosolutions.geostore.services.rest.model.SessionToken;

import org.junit.Test;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

public class InMemoryTokenStorageTest {

    private final AtomicLong now = new AtomicLong();
    private final InMemoryTokenStorage storage = new InMemoryTokenStorage(now::get);

    private void advanceSeconds(long seconds) {
        now.addAndGet(TimeUnit.SECONDS.toNanos(seconds));
    }

    private static SessionToken token(String accessToken) {
        SessionToken token = new SessionToken();
        token.setAccessToken(accessToken);
        return token;
    }

    @Test
    public void testTokenAvailableUntilItsLifetimeEnds() {
        SessionToken token = token("a");
        storage.saveToken("key", token);

        advanceSeconds(TOKEN_LIFETIME_SECONDS - 1);
        assertSame(token, storage.getTokenByIdentifier("key"));

        advanceSeconds(1);
        assertNull(storage.getTokenByIdentifier("key"));
    }

    @Test
    public void testTokenSavedShortlyBeforeAnOlderOneExpiresIsKept() {
        SessionToken older = token("older");
        storage.saveToken("older", older);
        advanceSeconds(TOKEN_LIFETIME_SECONDS - 5);

        SessionToken newer = token("newer");
        storage.saveToken("newer", newer);
        advanceSeconds(10);

        assertNull(storage.getTokenByIdentifier("older"));
        assertSame(newer, storage.getTokenByIdentifier("newer"));
    }

    @Test
    public void testRemovedTokenIsGone() {
        storage.saveToken("key", token("a"));
        storage.removeTokenByIdentifier("key");
        assertNull(storage.getTokenByIdentifier("key"));
    }

    @Test
    public void testTokenKeysAreUnique() {
        assertNotEquals(storage.buildTokenKey(), storage.buildTokenKey());
    }
}
