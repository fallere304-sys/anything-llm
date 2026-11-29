package com.z4motioncam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class KioskPinTest {
    @Test
    public void onlyFourToEightDigitsAreValid() {
        assertFalse(KioskPin.valid(null));
        assertFalse(KioskPin.valid(""));
        assertFalse(KioskPin.valid("123"));
        assertTrue(KioskPin.valid("1234"));
        assertTrue(KioskPin.valid("12345678"));
        assertFalse(KioskPin.valid("123456789"));
        assertFalse(KioskPin.valid("12a4"));
        assertFalse(KioskPin.valid("12 4"));
        assertFalse(KioskPin.valid("１２３４")); // full-width digits are not accepted
    }

    @Test
    public void correctPinVerifiesAndWrongOneDoesNot() {
        String stored = KioskPin.hash("4821");
        assertTrue(KioskPin.verify("4821", stored));
        assertFalse(KioskPin.verify("4822", stored));
        assertFalse(KioskPin.verify("", stored));
        assertFalse(KioskPin.verify("48210", stored));
    }

    @Test
    public void storedValueHasNoPlainPinAndIsSalted() {
        String a = KioskPin.hash("4821");
        String b = KioskPin.hash("4821");
        assertNotEquals("a new random salt every time", a, b);
        assertTrue(KioskPin.verify("4821", a));
        assertTrue(KioskPin.verify("4821", b));
        String[] parts = a.split(":");
        assertEquals(4, parts.length);
        assertEquals("v1", parts[0]);
        assertFalse(a.contains("4821"));
    }

    @Test
    public void sameSaltAndIterationsGiveTheSameHash() {
        byte[] salt = {1, 2, 3, 4, 5, 6, 7, 8};
        assertEquals(KioskPin.hash("0000", salt, 1000), KioskPin.hash("0000", salt, 1000));
        assertNotEquals(KioskPin.hash("0000", salt, 1000), KioskPin.hash("0001", salt, 1000));
        assertNotEquals(KioskPin.hash("0000", salt, 1000), KioskPin.hash("0000", new byte[] {9, 9, 9, 9, 9, 9, 9, 9}, 1000));
    }

    @Test
    public void knownPbkdf2Sha1Vector() {
        // RFC 6070: P="password", S="salt", c=2, dkLen=20 -> ea6c014dc72d6f8ccd1ed92ace1d41f0d8de8957
        String h = KioskPin.hash("password", "salt".getBytes(), 2);
        assertEquals("v1:2:73616c74:ea6c014dc72d6f8ccd1ed92ace1d41f0d8de8957", h);
    }

    @Test
    public void garbageStoredValuesNeverVerify() {
        assertFalse(KioskPin.verify("4821", null));
        assertFalse(KioskPin.verify("4821", ""));
        assertFalse(KioskPin.verify("4821", "4821"));
        assertFalse(KioskPin.verify("4821", "v2:1:00:00"));
        assertFalse(KioskPin.verify("4821", "v1:x:00:00"));
        assertFalse(KioskPin.verify("4821", "v1:0:00:00"));
        assertFalse(KioskPin.verify("4821", "v1:1:0:00")); // odd-length hex
        assertFalse(KioskPin.verify("4821", "v1:1:zz:00"));
        assertFalse(KioskPin.verify(null, KioskPin.hash("4821")));
    }
}
