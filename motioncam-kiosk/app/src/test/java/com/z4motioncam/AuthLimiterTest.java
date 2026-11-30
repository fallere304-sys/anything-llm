package com.z4motioncam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class AuthLimiterTest {
    private long now = 1_000_000L;
    private final AuthLimiter limiter = new AuthLimiter(5, 10 * 60_000L, 15 * 60_000L, new AuthLimiter.Clock() {
        @Override public long nowMs() { return now; }
    });

    @Test
    public void fiveWrongPasswordsBlockForFifteenMinutes() {
        for (int i = 0; i < 4; i++) {
            limiter.fail("1.2.3.4");
            assertFalse("after " + (i + 1), limiter.isBlocked("1.2.3.4"));
        }
        limiter.fail("1.2.3.4");
        assertTrue(limiter.isBlocked("1.2.3.4"));
        assertEquals(15 * 60_000L, limiter.blockedForMs("1.2.3.4"));
        now += 14 * 60_000L;
        assertTrue(limiter.isBlocked("1.2.3.4"));
        now += 61_000L;
        assertFalse(limiter.isBlocked("1.2.3.4"));
    }

    @Test
    public void otherAddressesAreNotAffected() {
        for (int i = 0; i < 5; i++) limiter.fail("1.2.3.4");
        assertFalse(limiter.isBlocked("5.6.7.8"));
    }

    @Test
    public void successClearsTheCount() {
        for (int i = 0; i < 4; i++) limiter.fail("a");
        limiter.clear("a");
        limiter.fail("a");
        assertFalse(limiter.isBlocked("a"));
    }

    @Test
    public void oldFailuresExpireAfterTheWindow() {
        for (int i = 0; i < 4; i++) limiter.fail("a");
        now += 11 * 60_000L;
        limiter.fail("a"); // a new window: 1 failure, not 5
        assertFalse(limiter.isBlocked("a"));
    }

    @Test
    public void ipv6IsGroupedBySixtyFourBitPrefix() {
        assertEquals(AuthLimiter.key("2001:db8:1:2:0:0:0:1"), AuthLimiter.key("2001:db8:1:2:aaaa:bbbb:cccc:dddd%wlan0"));
        assertFalse(AuthLimiter.key("2001:db8:1:2:0:0:0:1").equals(AuthLimiter.key("2001:db8:1:3:0:0:0:1")));
        assertEquals("192.168.0.5", AuthLimiter.key("192.168.0.5"));
    }
}
