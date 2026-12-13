package com.z4motioncam;

import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Short-lived addresses for the video live picture, one per press of the button on the page.
 *
 * <p>They do two things. A player that was forgotten (picture-in-picture left open) stops when its
 * ticket runs out. And the iPhone's media loader, which does not reliably repeat the page's password,
 * can still fetch the video: an unknown 128-bit ticket, only for the video, only from the address that
 * asked for it with the password, and only until it runs out. Pure Java; thread-safe.
 */
final class LiveTickets {
    static final long LIFETIME_MS = 30 * 60_000L;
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

        Ticket(String client, String password, long expiresMs) {
            this.client = client;
            this.password = password;
            this.expiresMs = expiresMs;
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
        tickets.put(id, new Ticket(client, password, clock.nowMs() + LIFETIME_MS));
        return id;
    }

    /** The ticket exists, has not run out and was made under this password. */
    synchronized boolean valid(String id, String password) {
        Ticket t = tickets.get(id);
        if (t == null) return false;
        if (clock.nowMs() >= t.expiresMs || (password == null ? t.password != null : !password.equals(t.password))) {
            tickets.remove(id);
            return false;
        }
        return true;
    }

    /** As {@link #valid}, and asked from where it was made: enough to watch without the password. */
    synchronized boolean admits(String id, String password, String client) {
        return valid(id, password) && tickets.get(id).client.equals(client);
    }
}
