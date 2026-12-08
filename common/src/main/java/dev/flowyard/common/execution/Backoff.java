package dev.flowyard.common.execution;

import java.util.random.RandomGenerator;

/**
 * Exponential backoff with full jitter: the delay before the next attempt is drawn uniformly from
 * {@code [0, min(cap, base * 2^attempt)]}, where {@code attempt} is the number of the attempt that just failed
 * (1 for the first execution). Full jitter spreads retries of tasks that failed together over the whole window
 * instead of letting them retry in lockstep.
 */
public final class Backoff {

    private Backoff() {
    }

    /**
     * Upper bound of the delay after {@code attempt}: {@code min(cap, base * 2^attempt)}, without overflow. Negative
     * inputs count as zero.
     */
    public static long ceilingMillis(int attempt, long baseMillis, long capMillis) {
        long base = Math.max(0, baseMillis);
        long cap = Math.max(0, capMillis);
        int exponent = Math.max(0, attempt);
        if (base == 0 || cap == 0) {
            return 0;
        }
        // base * 2^exponent > cap  <=>  exponent > log2(cap / base); checked without overflowing.
        if (exponent >= Long.SIZE - 1 || base > (cap >> exponent)) {
            return cap;
        }
        return Math.min(cap, base << exponent);
    }

    /** A delay drawn uniformly from {@code [0, ceilingMillis(attempt, base, cap)]}. */
    public static long fullJitterMillis(int attempt, long baseMillis, long capMillis, RandomGenerator random) {
        long ceiling = ceilingMillis(attempt, baseMillis, capMillis);
        return ceiling == 0 ? 0 : random.nextLong(ceiling + 1);
    }
}
