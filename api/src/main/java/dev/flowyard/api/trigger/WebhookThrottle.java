package dev.flowyard.api.trigger;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.LongSupplier;

/**
 * The pre-body throttle of the webhook ingress (ADR 0008, step 2): per replica and in memory, a token bucket per
 * trigger id ({@code preauth-per-second}, burst 2x) and one global bucket ({@code preauth-global-per-second}, burst
 * 2x). At most 10,000 ids are tracked (least recently used evicted). A coarse guard against floods before any byte of
 * the body is read or any statement is sent; the binding rate limit is decided in the database.
 */
public class WebhookThrottle {

    static final int MAX_IDS = 10_000;

    private static final class Bucket {
        double tokens;
        long lastNanos;

        Bucket(double tokens, long now) {
            this.tokens = tokens;
            this.lastNanos = now;
        }

        boolean take(double rate, double burst, long now) {
            tokens = Math.min(burst, tokens + (now - lastNanos) / 1e9 * rate);
            lastNanos = now;
            if (tokens >= 1) {
                tokens -= 1;
                return true;
            }
            return false;
        }
    }

    private final double perTrigger;
    private final double global;
    private final LongSupplier clock;
    private final Bucket globalBucket;
    private final Map<UUID, Bucket> buckets = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<UUID, Bucket> eldest) {
            return size() > MAX_IDS;
        }
    };

    public WebhookThrottle(int perTriggerPerSecond, int globalPerSecond) {
        this(perTriggerPerSecond, globalPerSecond, System::nanoTime);
    }

    WebhookThrottle(int perTriggerPerSecond, int globalPerSecond, LongSupplier clock) {
        this.perTrigger = perTriggerPerSecond;
        this.global = globalPerSecond;
        this.clock = clock;
        this.globalBucket = new Bucket(2.0 * globalPerSecond, clock.getAsLong());
    }

    /** True when the request may proceed (one token taken from both buckets). */
    public synchronized boolean tryAcquire(UUID triggerId) {
        long now = clock.getAsLong();
        Bucket bucket = buckets.computeIfAbsent(triggerId, id -> new Bucket(2.0 * perTrigger, now));
        if (!bucket.take(perTrigger, 2.0 * perTrigger, now)) {
            return false;
        }
        if (!globalBucket.take(global, 2.0 * global, now)) {
            // The global bucket refused: give the per-trigger token back.
            bucket.tokens = Math.min(2.0 * perTrigger, bucket.tokens + 1);
            return false;
        }
        return true;
    }
}
