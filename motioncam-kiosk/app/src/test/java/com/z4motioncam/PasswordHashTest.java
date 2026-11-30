package com.z4motioncam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class PasswordHashTest {
    @Test
    public void hashVerifiesOnlyTheRightPassword() {
        String h = PasswordHash.hash("correct horse");
        assertTrue(PasswordHash.isHashed(h));
        assertFalse(h.contains("correct horse"));
        assertTrue(PasswordHash.verify(h, "correct horse"));
        assertFalse(PasswordHash.verify(h, "correct horsf"));
        assertFalse(PasswordHash.verify(h, ""));
    }

    @Test
    public void everyHashHasItsOwnSalt() {
        assertNotEquals(PasswordHash.hash("same-password"), PasswordHash.hash("same-password"));
    }

    @Test
    public void legacyClearTextValueStillWorksUntilMigrated() {
        assertFalse(PasswordHash.isHashed("secret-pass"));
        assertTrue(PasswordHash.verify("secret-pass", "secret-pass"));
        assertFalse(PasswordHash.verify("secret-pass", "secret-pasx"));
        assertFalse(PasswordHash.verify("", ""));
        assertFalse(PasswordHash.verify(null, "x"));
    }

    @Test
    public void malformedHashesNeverVerify() {
        assertFalse(PasswordHash.verify("pbkdf2$12000$zz$zz", "x"));
        assertFalse(PasswordHash.verify("pbkdf2$12000$00", "x"));
        assertFalse(PasswordHash.verify("pbkdf2$5$00ff$00ff", "x")); // too few iterations to trust
        assertFalse(PasswordHash.verify("pbkdf2$abc$00ff$00ff", "x"));
    }

    @Test
    public void hexRoundTrip() {
        byte[] b = {0, 1, (byte) 0xAB, (byte) 0xFF};
        assertEquals("0001abff", PasswordHash.hex(b));
        assertEquals(4, PasswordHash.unhex("0001abff").length);
        assertEquals(null, PasswordHash.unhex("0g"));
    }

    @Test
    public void basicAuthChecksAgainstHashAndLegacy() {
        String stored = PasswordHash.hash("longenough1");
        String ok = "Basic " + java.util.Base64.getEncoder().encodeToString("any:longenough1".getBytes());
        String bad = "Basic " + java.util.Base64.getEncoder().encodeToString("any:longenough2".getBytes());
        assertTrue(HttpServer.checkBasicAuth(ok, stored));
        assertFalse(HttpServer.checkBasicAuth(bad, stored));
        assertTrue(HttpServer.checkBasicAuth(ok, "longenough1"));
        assertFalse(HttpServer.checkBasicAuth(null, stored));
    }
}
