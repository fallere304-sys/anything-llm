package com.z4motioncam;

import java.nio.charset.Charset;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Locale;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * Stores the outside-viewing password as a salted PBKDF2 hash ({@code pbkdf2$iterations$salt$hash}, hex),
 * so the settings file does not hold it in clear. A value that is not in this format is a password
 * saved by an older version (or typed on the phone's settings screen): it still works, and
 * {@link AppSettings} turns it into a hash the next time the settings are read.
 */
final class PasswordHash {
    private static final Charset UTF8 = Charset.forName("UTF-8");
    static final String PREFIX = "pbkdf2$";
    /** Kept moderate: old tablets verify it once per login, results of good logins are cached by the server. */
    static final int ITERATIONS = 12_000;

    private PasswordHash() {}

    static boolean isHashed(String stored) {
        return stored != null && stored.startsWith(PREFIX);
    }

    static String hash(String password) {
        byte[] salt = new byte[16];
        new SecureRandom().nextBytes(salt);
        return PREFIX + ITERATIONS + "$" + hex(salt) + "$" + hex(derive(password, salt, ITERATIONS));
    }

    /** True when {@code given} is the password behind {@code stored} (a hash, or a legacy clear-text value). */
    static boolean verify(String stored, String given) {
        if (stored == null || stored.isEmpty() || given == null) return false;
        if (!isHashed(stored)) return MessageDigest.isEqual(sha(stored), sha(given)); // legacy value
        String[] p = stored.split("\\$");
        if (p.length != 4) return false;
        try {
            int iter = Integer.parseInt(p[1]);
            if (iter < 1000 || iter > 1_000_000) return false;
            byte[] salt = unhex(p[2]);
            byte[] want = unhex(p[3]);
            if (salt == null || want == null) return false;
            return MessageDigest.isEqual(want, derive(given, salt, iter));
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static byte[] derive(String password, byte[] salt, int iterations) {
        try {
            SecretKeyFactory f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1");
            return f.generateSecret(new PBEKeySpec(password.toCharArray(), salt, iterations, 160)).getEncoded();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("PBKDF2 is not available", e);
        }
    }

    /** SHA-256, so the clear-text comparison does not leak the length through timing. */
    private static byte[] sha(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(UTF8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format(Locale.US, "%02x", x & 0xFF));
        return sb.toString();
    }

    static byte[] unhex(String s) {
        if (s.length() % 2 != 0) return null;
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
