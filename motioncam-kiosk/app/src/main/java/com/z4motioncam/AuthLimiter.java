package com.z4motioncam;

import java.util.HashMap;
import java.util.Map;

/**
 * Blocks a client address after repeated wrong passwords: {@code maxFailures} failures within
 * {@code windowMs} block it for {@code blockMs} (the right password does not help during the block).
 * Thread safe; the clock is injectable for tests.
 */
final class AuthLimiter {
    interface Clock {
        long nowMs();
    }

    static final Clock SYSTEM = new Clock() {
        @Override
        public long nowMs() {
            return System.currentTimeMillis();
        }
    };

    private final int maxFailures;
    private final long windowMs;
    private final long blockMs;
    private final Clock clock;
    /** key -> {failures, windowStart, blockedUntil} */
    private final Map<String, long[]> state = new HashMap<>();

    AuthLimiter(int maxFailures, long windowMs, long blockMs, Clock clock) {
        this.maxFailures = maxFailures;
        this.windowMs = windowMs;
        this.blockMs = blockMs;
        this.clock = clock;
    }

    /** One key per household: IPv4 as is, IPv6 reduced to its /64 prefix (a household owns a whole /64). */
    static String key(String ip) {
        if (ip == null) return "";
        int pct = ip.indexOf('%');
        if (pct >= 0) ip = ip.substring(0, pct);
        if (ip.indexOf(':') < 0) return ip;
        String[] g = ip.split(":", -1);
        if (g.length == 8) return g[0] + ":" + g[1] + ":" + g[2] + ":" + g[3] + "::/64";
        return ip; // compressed or IPv4-mapped forms: leave as is
    }

    synchronized boolean isBlocked(String key) {
        long[] f = state.get(key);
        return f != null && f[2] > clock.nowMs();
    }

    /** Milliseconds left of the block, 0 when not blocked. */
    synchronized long blockedForMs(String key) {
        long[] f = state.get(key);
        return f == null ? 0 : Math.max(0, f[2] - clock.nowMs());
    }

    synchronized void fail(String key) {
        long now = clock.nowMs();
        if (state.size() > 1000) state.clear(); // bound memory under a flood
        long[] f = state.get(key);
        if (f == null || (now - f[1] > windowMs && f[2] <= now)) {
            f = new long[] {0, now, 0};
            state.put(key, f);
        }
        if (++f[0] >= maxFailures) f[2] = now + blockMs;
    }

    synchronized void clear(String key) {
        state.remove(key);
    }
}
