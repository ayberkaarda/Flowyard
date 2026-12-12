package dev.flowyard.api.workerapi;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;

/**
 * Metrics of the worker API (ADR 0012): {@code flowyard_worker_api_requests_seconds{call, result}} and
 * {@code flowyard_worker_api_rejected_total{reason}}. No credential names as labels.
 */
public class WorkerApiMetrics {

    private final MeterRegistry registry;

    public WorkerApiMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    /** One call of the worker API: {@code result} is the task result or the HTTP status class. */
    public void request(String call, String result, long nanos) {
        Timer.builder("flowyard.worker.api.requests")
                .description("Worker API calls by call and result")
                .tag("call", call)
                .tag("result", result)
                .publishPercentileHistogram()
                .minimumExpectedValue(Duration.ofMillis(1))
                .maximumExpectedValue(Duration.ofSeconds(10))
                .register(registry)
                .record(Duration.ofNanos(nanos));
    }

    /**
     * A refused request: {@code unauthorized}, {@code auth_throttled}, {@code rate_limited}, {@code too_large},
     * {@code invalid} or {@code log_budget}.
     */
    public void rejected(String reason) {
        Counter.builder("flowyard.worker.api.rejected")
                .description("Worker API requests refused before they reached a task, by reason")
                .tag("reason", reason)
                .register(registry)
                .increment();
    }
}
