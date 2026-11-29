package com.z4motioncam;

/**
 * Counts wrong PIN entries: after {@link #MAX_FAILURES} in a row the PIN is refused for
 * {@link #LOCK_MS}. Pure logic; the caller persists {@link #failures()} and {@link #lockedUntil()}
 * (wall-clock time, so it also survives a restart).
 */
final class PinLockout {
    static final int MAX_FAILURES = 5;
    static final long LOCK_MS = 15 * 60_000L;

    enum Result { OK, WRONG, LOCKED }

    private int failures;
    private long lockedUntil;

    PinLockout(int failures, long lockedUntil) {
        this.failures = Math.max(0, failures);
        this.lockedUntil = lockedUntil;
    }

    int failures() {
        return failures;
    }

    long lockedUntil() {
        return lockedUntil;
    }

    /**
     * Time left of the lock, 0 when not locked. A lock end further away than a whole lock period
     * means the clock was set back, so it never counts for more than {@link #LOCK_MS}.
     */
    long remainingMs(long now) {
        if (lockedUntil <= now) return 0;
        return Math.min(lockedUntil - now, LOCK_MS);
    }

    boolean isLocked(long now) {
        return remainingMs(now) > 0;
    }

    int attemptsLeft() {
        return MAX_FAILURES - failures;
    }

    /**
     * Records one entry. While locked nothing is counted and the PIN is not even looked at
     * ({@link Result#LOCKED}); the entry that causes the lock also returns LOCKED.
     */
    Result attempt(boolean correct, long now) {
        if (isLocked(now)) return Result.LOCKED;
        if (correct) {
            failures = 0;
            lockedUntil = 0;
            return Result.OK;
        }
        failures++;
        if (failures >= MAX_FAILURES) {
            failures = 0;
            lockedUntil = now + LOCK_MS;
            return Result.LOCKED;
        }
        return Result.WRONG;
    }
}
