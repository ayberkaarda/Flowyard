package dev.flowyard.api.trigger;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Trigger metrics (ADR 0008, "Observability"). Counters are per replica; the gauges of the leader's loops
 * ({@code flowyard_trigger_overdue_seconds}, {@code flowyard_triggers}, {@code flowyard_trigger_secrets_stale}) are
 * registered when a term begins and removed when it ends, like the database gauges of ADR 0007.
 */
public class TriggerMetrics {

    /** Results of {@code flowyard_webhook_requests_total}. */
    public enum WebhookResult {
        ACCEPTED, FAILED, DUPLICATE, UNAUTHORIZED, KEY_MISMATCH, STALE, TOO_LARGE, BAD_REQUEST,
        UNSUPPORTED_MEDIA_TYPE, PAUSED, RATE_LIMITED, THROTTLED, BUSY;

        String label() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    private final MeterRegistry registry;
    private final Map<String, Counter> firings = new ConcurrentHashMap<>();
    private final Map<String, Counter> missed = new ConcurrentHashMap<>();
    private final Map<WebhookResult, Counter> webhook = new ConcurrentHashMap<>();
    private final Timer fireDelay;
    private final AtomicReference<Double> overdue = new AtomicReference<>(0.0);
    private final AtomicReference<Double> secretsStale = new AtomicReference<>(Double.NaN);
    private final Map<String, AtomicLong> triggers = new ConcurrentHashMap<>();
    private final List<Meter> loopMeters = new ArrayList<>();
    private final List<Meter> historyMeters = new ArrayList<>();

    public TriggerMetrics(MeterRegistry registry) {
        this.registry = registry;
        this.fireDelay = Timer.builder("flowyard.trigger.fire.delay")
                .description("fired_at - scheduled_for of SCHEDULE firings committed by this replica")
                .serviceLevelObjectives(Duration.ofMillis(50), Duration.ofMillis(100), Duration.ofMillis(250),
                        Duration.ofMillis(500), Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(5),
                        Duration.ofSeconds(10), Duration.ofSeconds(30), Duration.ofSeconds(60))
                .register(registry);
        for (String kind : List.of("CRON", "WEBHOOK")) {
            for (String state : List.of("enabled", "paused")) {
                triggers.put(kind + "/" + state, new AtomicLong());
            }
        }
        for (WebhookResult result : WebhookResult.values()) {
            webhook.put(result, Counter.builder("flowyard.webhook.requests")
                    .description("Webhook requests by result")
                    .tag("result", result.label())
                    .register(registry));
        }
    }

    public void firing(String kind, String source, String outcome) {
        firings.computeIfAbsent(kind + "/" + source + "/" + outcome, k -> Counter.builder("flowyard.trigger.firings")
                .description("Firing rows committed by this replica")
                .tag("kind", kind).tag("source", source).tag("outcome", outcome)
                .register(registry)).increment();
    }

    public void missedSlots(String policy, int count) {
        missed.computeIfAbsent(policy, p -> Counter.builder("flowyard.trigger.missed.slots")
                .description("Cron slots found missed (sum of missed_count)")
                .tag("policy", p)
                .register(registry)).increment(count);
    }

    public void fireDelay(Duration delay) {
        fireDelay.record(delay.isNegative() ? Duration.ZERO : delay);
    }

    public void webhook(WebhookResult result) {
        webhook.get(result).increment();
    }

    public double webhookCount(WebhookResult result) {
        return webhook.get(result).count();
    }

    // ---- Leader-only gauges ----

    public synchronized void registerLoopGauges() {
        if (!loopMeters.isEmpty()) {
            return;
        }
        loopMeters.add(Gauge.builder("flowyard.trigger.overdue", overdue, AtomicReference::get)
                .description("max(now - next_fire_at) over enabled cron triggers, 0 when none is due (leader only)")
                .baseUnit("seconds")
                .register(registry));
        triggers.forEach((key, value) -> {
            String[] parts = key.split("/");
            loopMeters.add(Gauge.builder("flowyard.triggers", value, AtomicLong::get)
                    .description("Triggers by kind and state (leader only)")
                    .tag("kind", parts[0]).tag("state", parts[1])
                    .register(registry));
        });
    }

    public synchronized void removeLoopGauges() {
        loopMeters.forEach(registry::remove);
        loopMeters.clear();
    }

    public synchronized void registerHistoryGauges() {
        // Unknown (NaN) until this term has counted: a value from an earlier term, or the initial 0, must never be
        // read as "no secret needs the previous key any more".
        secretsStale.set(Double.NaN);
        if (!historyMeters.isEmpty()) {
            return;
        }
        historyMeters.add(Gauge.builder("flowyard.trigger.secrets.stale", secretsStale, AtomicReference::get)
                .description("Webhook ciphertexts under a key id other than the current key's (leader only); NaN "
                        + "until the term's first count")
                .register(registry));
    }

    public synchronized void removeHistoryGauges() {
        historyMeters.forEach(registry::remove);
        historyMeters.clear();
    }

    public void overdue(double seconds) {
        overdue.set(seconds);
    }

    public void triggers(String kind, boolean enabled, long count) {
        AtomicLong value = triggers.get(kind + "/" + (enabled ? "enabled" : "paused"));
        if (value != null) {
            value.set(count);
        }
    }

    public void resetTriggerCounts() {
        triggers.values().forEach(v -> v.set(0));
    }

    public void secretsStale(long count) {
        secretsStale.set((double) count);
    }

    /** The exported value: NaN until counted in this term. */
    public double secretsStale() {
        return secretsStale.get();
    }
}
