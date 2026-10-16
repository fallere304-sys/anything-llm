package com.z4motioncam;

import java.security.MessageDigest;
import java.security.SecureRandom;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * The kiosk PIN (4-8 digits). Only a salted PBKDF2 hash is stored, as "v1:iterations:salt:hash"
 * (hex). PBKDF2WithHmacSHA1 is available from API 10, so it also works on Android 5.0.
 */
final class KioskPin {
    static final int MIN_DIGITS = 4;
    static final int MAX_DIGITS = 8;
    private static final int ITERATIONS = 20_000;
    private static final int SALT_BYTES = 16;
    private static final int KEY_BITS = 160;
    private static final SecureRandom RANDOM = new SecureRandom();

    private KioskPin() {}

    static boolean valid(String pin) {
        if (pin == null || pin.length() < MIN_DIGITS || pin.length() > MAX_DIGITS) return false;
        for (int i = 0; i < pin.length(); i++) {
            char c = pin.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    /** A new random salt every time, so the same PIN never gives the same stored value. */
    static String hash(String pin) {
        byte[] salt = new byte[SALT_BYTES];
        RANDOM.nextBytes(salt);
        return hash(pin, salt, ITERATIONS);
    }

    static String hash(String pin, byte[] salt, int iterations) {
        return "v1:" + iterations + ":" + hex(salt) + ":" + hex(derive(pin, salt, iterations));
    }

    /** False for a wrong PIN and for anything that is not a stored value of this format. */
    static boolean verify(String pin, String stored) {
        if (pin == null || stored == null) return false;
        String[] p = stored.split(":");
        if (p.length != 4 || !"v1".equals(p[0])) return false;
        try {
            int iterations = Integer.parseInt(p[1]);
            byte[] salt = unhex(p[2]);
            byte[] want = unhex(p[3]);
            if (iterations < 1 || salt == null || want == null) return false;
            return MessageDigest.isEqual(want, derive(pin, salt, iterations));
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static byte[] derive(String pin, byte[] salt, int iterations) {
        try {
            PBEKeySpec spec = new PBEKeySpec(pin.toCharArray(), salt, iterations, KEY_BITS);
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1").generateSecret(spec).getEncoded();
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(Character.forDigit((x >> 4) & 0xf, 16)).append(Character.forDigit(x & 0xf, 16));
        return sb.toString();
    }

    private static byte[] unhex(String s) {
        if (s.length() == 0 || s.length() % 2 != 0) return null;
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(s.charAt(2 * i), 16);
            int lo = Character.digit(s.charAt(2 * i + 1), 16);
            if (hi < 0 || lo < 0) return null;
            out[i] = (byte) (hi * 16 + lo);
        }
        return out;
    }
}
