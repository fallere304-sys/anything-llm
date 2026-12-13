package com.z4motioncam;

import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Short-lived addresses for the video live picture, one per press of the button on the page.
 *
 * <p>An address dies when it has not been used for a while, and in any case after half a day, so a
 * forgotten picture-in-picture does not run for ever. It is needed because the iPhone's media loader, which does not reliably repeat the page's password,
 * can still fetch the video: an unknown 128-bit ticket, only for the video, only from the address that
 * asked for it with the password, and only until it runs out. Pure Java; thread-safe.
 */
final class LiveTickets {
    static final long LIFETIME_MS = 12 * 3600_000L;
    static final long IDLE_MS = 10 * 60_000L;
    static final int MAX = 8;
    /** Not the wall clock, which may be set back or forward while a ticket is out. */
    static final AuthLimiter.Clock MONOTONIC = new AuthLimiter.Clock() {
        @Override
        public long nowMs() {
            return System.nanoTime() / 1_000_000L;
        }
    };

    private static final class Ticket {
        final String client;
        final String password;
        final long expiresMs;
        long usedMs;

        Ticket(String client, String password, long nowMs) {
            this.client = client;
            this.password = password;
            this.usedMs = nowMs;
            this.expiresMs = nowMs + LIFETIME_MS;
        }
    }

    private final AuthLimiter.Clock clock;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Ticket> tickets = new LinkedHashMap<>();

    LiveTickets(AuthLimiter.Clock clock) {
        this.clock = clock;
    }

    /**
     * @param client   the address key of the asker ({@link AuthLimiter#key})
     * @param password the stored password in force; changing it ends the ticket
     * @return 32 hex characters
     */
    synchronized String issue(String client, String password) {
        byte[] b = new byte[16];
        random.nextBytes(b);
        String id = PasswordHash.hex(b);
        while (tickets.size() >= MAX) tickets.remove(tickets.keySet().iterator().next()); // the oldest
        tickets.put(id, new Ticket(client, password, clock.nowMs()));
        return id;
    }

    /** The ticket exists, has not run out and was made under this password. */
    synchronized boolean valid(String id, String password) {
        Ticket t = tickets.get(id);
        if (t == null) return false;
        long now = clock.nowMs();
        if (now >= t.expiresMs || now - t.usedMs >= IDLE_MS || (password == null ? t.password != null : !password.equals(t.password))) {
            tickets.remove(id);
            return false;
        }
        t.usedMs = now;
        return true;
    }

    /** As {@link #valid}, and asked from where it was made: enough to watch without the password. */
    synchronized boolean admits(String id, String password, String client) {
        Ticket t = tickets.get(id);
        return t != null && t.client.equals(client) && valid(id, password);
    }
}
