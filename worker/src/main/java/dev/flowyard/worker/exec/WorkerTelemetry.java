package dev.flowyard.worker.exec;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.context.propagation.TextMapGetter;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Metrics and trace spans of one worker. Metric names are the Micrometer names; Prometheus exposes them as
 * documented in docs/observability.md ({@code flowyard.claim.duration} becomes
 * {@code flowyard_claim_duration_seconds}, a counter gains {@code _total}). Every meter carries the
 * {@code worker_id} tag, added as a common tag by the application.
 *
 * <p>Each attempt is a span {@code task <taskKey>}, a child of the trace context stored with the task at run
 * creation ({@code trace_parent}), so a trace reaches from the API request that created the run to every task it
 * caused. The claim and the completion statements are child spans of it. With tracing off every span is a no-op.
 */
public final class WorkerTelemetry implements ClaimStrategy.Listener, OutcomeRecorder.Listener {

    /** Values of the {@code outcome} tag of {@code flowyard.task.duration}. */
    public static final String SUCCEEDED = "succeeded";
    public static final String FAILED = "failed";
    public static final String TIMEOUT = "timeout";
    public static final String LOST_LEASE = "lost_lease";
    public static final String CANCELLED = "cancelled";
    /** Handed back without a failure (shutdown, database outage, a claim too old to start). */
    public static final String RELEASED = "released";

    private static final String INSTRUMENTATION = "dev.flowyard.worker";
    private static final TextMapGetter<Map<String, String>> MAP_GETTER = new TextMapGetter<>() {
        @Override
        public Iterable<String> keys(Map<String, String> carrier) {
            return carrier.keySet();
        }

        @Override
        public String get(Map<String, String> carrier, String key) {
            return carrier == null ? null : carrier.get(key);
        }
    };

    private final MeterRegistry registry;
    private final Tracer tracer;
    private final String workerId;
    private final Timer claimDuration;
    private final Timer completionDuration;
    private final Counter claimedTasks;
    private final Counter claimFallbacks;
    private final Counter claimTailRows;
    private final Map<String, Counter> heartbeats;

    public WorkerTelemetry(MeterRegistry registry, OpenTelemetry openTelemetry, String workerId) {
        this.registry = registry;
        this.tracer = openTelemetry.getTracer(INSTRUMENTATION);
        this.workerId = workerId;
        this.claimDuration = Timer.builder("flowyard.claim.duration")
                .description("Latency of the claim statement (one statement claims up to the free slots)")
                .publishPercentileHistogram()
                .minimumExpectedValue(Duration.ofMillis(1))
                .maximumExpectedValue(Duration.ofSeconds(10))
                .register(registry);
        this.completionDuration = Timer.builder("flowyard.task.completion")
                .description("Latency of recording a successful attempt: the completion transaction (with its retries)"
                        + " and the run finish check after it")
                .publishPercentileHistogram()
                .minimumExpectedValue(Duration.ofMillis(1))
                .maximumExpectedValue(Duration.ofSeconds(10))
                .register(registry);
        this.claimedTasks = Counter.builder("flowyard.claimed.tasks")
                .description("Tasks claimed by this worker")
                .register(registry);
        this.claimFallbacks = Counter.builder("flowyard.claim.fallbacks")
                .description("Fair claims that returned fewer tasks than asked for and were followed by a plain "
                        + "claim (ADR 0010)")
                .register(registry);
        this.claimTailRows = Counter.builder("flowyard.claim.tail.rows")
                .description("Tasks a fair claim took from its first-in, first-out tail rather than by fair share "
                        + "(ADR 0010)")
                .register(registry);
        this.heartbeats = Map.of(
                "ok", heartbeatCounter("ok"),
                "lost", heartbeatCounter("lost"),
                "error", heartbeatCounter("error"));
    }

    /** Telemetry that records nothing (tests and tools that build a claim loop by hand). */
    public static WorkerTelemetry noop() {
        return new WorkerTelemetry(new CompositeMeterRegistry(), OpenTelemetry.noop(), "none");
    }

    private Counter heartbeatCounter(String result) {
        return Counter.builder("flowyard.heartbeats")
                .description("Lease renewals by result: ok, lost (another party owns the task), error")
                .tag("result", result)
                .register(registry);
    }

    /** Publishes the number of busy task slots, read from {@code busy} on every scrape (an in-memory count). */
    void bindBusySlots(Supplier<Number> busy) {
        Gauge.builder("flowyard.worker.slots.busy", busy)
                .description("Task slots of this worker running a task")
                .strongReference(true)
                .register(registry);
    }

    /** One claim statement that took {@code nanos} and returned {@code count} tasks. */
    @Override
    public void claimed(long nanos, int count) {
        claimDuration.record(nanos, TimeUnit.NANOSECONDS);
        claimedTasks.increment(count);
    }

    /** A fair claim came back short and is followed by a plain claim. */
    @Override
    public void claimFallback() {
        claimFallbacks.increment();
    }

    /** A fair claim took {@code count} rows from its first-in, first-out tail. */
    @Override
    public void claimTailRows(int count) {
        if (count > 0) {
            claimTailRows.increment(count);
        }
    }

    /** Runs the store call that records a successful attempt and times it, whatever its result. */
    @Override
    public <T> T completion(Supplier<T> call) {
        return completionDuration.record(call);
    }

    /** A heartbeat result: {@code ok}, {@code lost} or {@code error}. */
    void heartbeat(String result) {
        Counter counter = heartbeats.get(result);
        if (counter != null) {
            counter.increment();
        }
    }

    /**
     * Starts the span and clocks of one attempt. {@code claimedAt} is the {@link System#nanoTime()} taken just before
     * the claim was sent and {@code claimNanos} how long the claim took (0: unknown, no claim span).
     */
    Attempt start(ClaimedTask task, long claimedAt, long claimNanos) {
        Timer.builder("flowyard.task.queue.wait")
                .description("Time a task was claimable before a worker claimed it (claim time - available_at)")
                .tag("handler", task.handler())
                .publishPercentileHistogram()
                .minimumExpectedValue(Duration.ofMillis(1))
                .maximumExpectedValue(Duration.ofMinutes(10))
                .register(registry)
                .record(Math.max(0, task.queueWaitMillis()), TimeUnit.MILLISECONDS);
        long startEpochNanos = epochNanos() - (System.nanoTime() - claimedAt);
        Context parent = parentOf(task.traceParent());
        Span span = tracer.spanBuilder("task " + task.taskKey())
                .setParent(parent)
                .setSpanKind(SpanKind.CONSUMER)
                .setStartTimestamp(startEpochNanos, TimeUnit.NANOSECONDS)
                .setAttribute("flowyard.run.id", task.runId().toString())
                .setAttribute("flowyard.task.id", task.id().toString())
                .setAttribute("flowyard.task.key", task.taskKey())
                .setAttribute("flowyard.task.attempt", task.attempt())
                .setAttribute("flowyard.task.handler", task.handler())
                .setAttribute("flowyard.worker.id", workerId)
                .startSpan();
        if (task.tenant() != null) {
            span.setAttribute("flowyard.tenant", task.tenant());
        }
        if (task.priority() != null) {
            span.setAttribute("flowyard.priority", task.priority().longValue());
        }
        if (claimNanos > 0) {
            dbSpan("claim", parent.with(span))
                    .setStartTimestamp(startEpochNanos, TimeUnit.NANOSECONDS)
                    .startSpan()
                    .end(startEpochNanos + claimNanos, TimeUnit.NANOSECONDS);
        }
        return new Attempt(task.handler(), claimedAt, span, span.makeCurrent());
    }

    /** The context a stored {@code traceparent} names; the root context when there is none or it is invalid. */
    static Context parentOf(String traceParent) {
        if (traceParent == null || traceParent.isBlank()) {
            return Context.root();
        }
        return W3CTraceContextPropagator.getInstance().extract(Context.root(), Map.of("traceparent", traceParent),
                MAP_GETTER);
    }

    /**
     * Runs a database call of the current attempt as a child span named {@code operation} (for example
     * {@code complete}); without a current attempt the span has no parent.
     */
    @Override
    public <T> T db(String operation, Supplier<T> call) {
        Span span = dbSpan(operation, Context.current()).startSpan();
        try (Scope ignored = span.makeCurrent()) {
            return call.get();
        } catch (RuntimeException | Error e) {
            span.recordException(e);
            span.setStatus(StatusCode.ERROR);
            throw e;
        } finally {
            span.end();
        }
    }

    private io.opentelemetry.api.trace.SpanBuilder dbSpan(String operation, Context parent) {
        return tracer.spanBuilder("db " + operation)
                .setParent(parent)
                .setSpanKind(SpanKind.CLIENT)
                .setAttribute("db.system", "postgresql")
                .setAttribute("db.operation", operation);
    }

    private static long epochNanos() {
        Instant now = Instant.now();
        return TimeUnit.SECONDS.toNanos(now.getEpochSecond()) + now.getNano();
    }

    /** One attempt: ends its span and records its duration under the outcome. Not thread-safe; end it once. */
    final class Attempt {

        private static final AttributeKey<String> OUTCOME = AttributeKey.stringKey("flowyard.task.outcome");
        private static final List<String> ERRORS = List.of(FAILED, TIMEOUT, LOST_LEASE);

        private final String handler;
        private final long claimedAt;
        private final Span span;
        private final Scope scope;

        private Attempt(String handler, long claimedAt, Span span, Scope scope) {
            this.handler = handler;
            this.claimedAt = claimedAt;
            this.span = span;
            this.scope = scope;
        }

        /** Ends the attempt: duration from the claim to now under {@code outcome}, span closed. */
        void end(String outcome) {
            Timer.builder("flowyard.task.duration")
                    .description("Duration of a task attempt from its claim to its recorded outcome")
                    .tag("handler", handler)
                    .tag("outcome", outcome)
                    .publishPercentileHistogram()
                    .minimumExpectedValue(Duration.ofMillis(1))
                    .maximumExpectedValue(Duration.ofMinutes(10))
                    .register(registry)
                    .record(System.nanoTime() - claimedAt, TimeUnit.NANOSECONDS);
            span.setAttribute(OUTCOME, outcome);
            if (ERRORS.contains(outcome)) {
                span.setStatus(StatusCode.ERROR, outcome);
            }
            scope.close();
            span.end();
        }
    }
}
