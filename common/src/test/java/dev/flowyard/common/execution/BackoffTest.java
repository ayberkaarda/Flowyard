package dev.flowyard.common.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Random;
import org.junit.jupiter.api.Test;

class BackoffTest {

    @Test
    void ceilingDoublesPerAttemptUntilTheCap() {
        assertEquals(2_000, Backoff.ceilingMillis(1, 1_000, 60_000));
        assertEquals(4_000, Backoff.ceilingMillis(2, 1_000, 60_000));
        assertEquals(32_000, Backoff.ceilingMillis(5, 1_000, 60_000));
        assertEquals(60_000, Backoff.ceilingMillis(6, 1_000, 60_000));
        assertEquals(60_000, Backoff.ceilingMillis(100, 1_000, 60_000));
        assertEquals(1_000, Backoff.ceilingMillis(0, 1_000, 60_000));
    }

    @Test
    void ceilingNeverOverflows() {
        assertEquals(Long.MAX_VALUE, Backoff.ceilingMillis(Integer.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE));
        assertEquals(Long.MAX_VALUE / 2, Backoff.ceilingMillis(62, 3, Long.MAX_VALUE / 2));
        assertEquals(3_600_000, Backoff.ceilingMillis(63, 3_600_000, 3_600_000));
        assertEquals(3L << 40, Backoff.ceilingMillis(40, 3, Long.MAX_VALUE));
    }

    @Test
    void zeroOrNegativeSettingsMeanNoDelay() {
        assertEquals(0, Backoff.ceilingMillis(3, 0, 60_000));
        assertEquals(0, Backoff.ceilingMillis(3, 1_000, 0));
        assertEquals(0, Backoff.ceilingMillis(3, -5, -5));
        assertEquals(0, Backoff.fullJitterMillis(3, 0, 60_000, new Random(1)));
    }

    @Test
    void capBelowBaseWins() {
        assertEquals(500, Backoff.ceilingMillis(1, 1_000, 500));
    }

    @Test
    void jitterStaysWithinBoundsAndCoversTheWholeWindow() {
        Random random = new Random(42);
        for (int attempt = 1; attempt <= 12; attempt++) {
            long ceiling = Backoff.ceilingMillis(attempt, 100, 30_000);
            long min = Long.MAX_VALUE;
            long max = Long.MIN_VALUE;
            for (int i = 0; i < 5_000; i++) {
                long delay = Backoff.fullJitterMillis(attempt, 100, 30_000, random);
                assertTrue(delay >= 0 && delay <= ceiling, "delay " + delay + " outside [0, " + ceiling + "]");
                min = Math.min(min, delay);
                max = Math.max(max, delay);
            }
            // Full jitter: both ends of the window are reached, not just values near the ceiling.
            assertTrue(min <= ceiling * 0.02, "attempt " + attempt + " min " + min);
            assertTrue(max >= ceiling * 0.98, "attempt " + attempt + " max " + max);
        }
    }

    @Test
    void jitterIsUniformOnAverage() {
        Random random = new Random(7);
        int samples = 20_000;
        long ceiling = Backoff.ceilingMillis(3, 250, 60_000);
        double sum = 0;
        int[] quarters = new int[4];
        for (int i = 0; i < samples; i++) {
            long delay = Backoff.fullJitterMillis(3, 250, 60_000, random);
            sum += delay;
            quarters[(int) Math.min(3, delay * 4 / (ceiling + 1))]++;
        }
        double mean = sum / samples;
        assertEquals(ceiling / 2.0, mean, ceiling * 0.02, "mean of a uniform [0, ceiling] draw");
        for (int count : quarters) {
            assertEquals(samples / 4.0, count, samples * 0.02, "each quarter of the window gets a quarter");
        }
    }

    @Test
    void sameSeedGivesTheSameDelays() {
        Random a = new Random(99);
        Random b = new Random(99);
        for (int attempt = 1; attempt < 10; attempt++) {
            assertEquals(Backoff.fullJitterMillis(attempt, 1_000, 60_000, a),
                    Backoff.fullJitterMillis(attempt, 1_000, 60_000, b));
        }
    }
}
