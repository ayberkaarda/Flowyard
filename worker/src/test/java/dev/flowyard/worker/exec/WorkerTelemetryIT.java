package dev.flowyard.worker.exec;

import static org.assertj.core.api.Assertions.assertThat;

import dev.flowyard.common.execution.AttemptFailures;
import dev.flowyard.common.telemetry.RetryMetrics;
import dev.flowyard.worker.handler.HandlerRegistry;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import io.opentelemetry.api.trace.SpanId;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Worker metrics (names as Prometheus exposes them) and trace continuation: the task span is a child of the
 * {@code trace_parent} stored with the task, and the claim and completion statements are child spans of it.
 */
class WorkerTelemetryIT extends ExecutionIT {

    private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String PARENT_SPAN_ID = "00f067aa0ba902b7";

    private final PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
    private final InMemorySpanExporter spans = InMemorySpanExporter.create();
    private final OpenTelemetrySdk openTelemetry = OpenTelemetrySdk.builder()
            .setTracerProvider(SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(spans)).build())
            .build();
    private final TaskStore measuredStore = new TaskStore(JdbcClient.create(DATA_SOURCE),
            new TransactionTemplate(new DataSourceTransactionManager(DATA_SOURCE)),
            new AttemptFailures(JdbcClient.create(DATA_SOURCE), new Random(1), RetryMetrics.bind(registry)));

    @AfterEach
    void closeTelemetry() {
        openTelemetry.close();
    }

    private ClaimLoop startMeasuredWorker(String workerId, HandlerRegistry handlers) {
        return startWorker(workerId, settings(2, Duration.ofSeconds(5), Duration.ofSeconds(3)),
                Duration.ofMillis(200), handlers, measuredStore,
                new WorkerTelemetry(registry, openTelemetry, workerId));
    }

    private HandlerRegistry handlers() {
        return HandlerRegistry.of(Map.of(
                "echo", context -> context.input(),
                "nap", context -> {
                    Thread.sleep(700);
                    return null;
                },
                "boom", context -> {
                    throw new IllegalStateException("boom");
                }));
    }

    private double timerCount(String name, String handler, String outcome) {
        var search = registry.find(name).tag("handler", handler);
        if (outcome != null) {
            search = search.tag("outcome", outcome);
        }
        var timer = search.timer();
        return timer == null ? 0 : timer.count();
    }

    @Test
    @Timeout(60)
    void aRunIsCountedTimedAndExposedUnderTheContractNames() throws Exception {
        UUID runId = createRun(List.of(
                Spec.of("ok", "echo", "{\"x\": 1}"),
                Spec.of("slow", "nap", "{}"),
                Spec.of("bad", "boom", "{}")), new Retry(2, 0, 0, 60_000));
        startMeasuredWorker("measured", handlers());

        assertThat(awaitRunFinished(runId, Duration.ofSeconds(30))).isEqualTo("FAILED");
        // The run is FAILED as soon as "bad" is dead; wait for the slow task to finish too.
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (timerCount("flowyard.task.duration", "nap", "succeeded") < 1 && System.nanoTime() < deadline) {
            Thread.sleep(25);
        }

        // ok, slow, bad twice (one retry, then dead).
        assertThat(registry.get("flowyard.claimed.tasks").counter().count()).isEqualTo(4);
        assertThat(registry.get("flowyard.claim.duration").timer().count()).isGreaterThanOrEqualTo(1);
        assertThat(timerCount("flowyard.task.duration", "echo", "succeeded")).isEqualTo(1);
        assertThat(timerCount("flowyard.task.duration", "nap", "succeeded")).isEqualTo(1);
        assertThat(timerCount("flowyard.task.duration", "boom", "failed")).isEqualTo(2);
        assertThat(timerCount("flowyard.task.queue.wait", "echo", null)).isEqualTo(1);
        assertThat(registry.get("flowyard.retries.scheduled").tag("kind", "HANDLER_ERROR").counter().count())
                .isEqualTo(1);
        assertThat(registry.get("flowyard.heartbeats").tag("result", "ok").counter().count())
                .isGreaterThanOrEqualTo(2);
        assertThat(registry.get("flowyard.worker.slots.busy").gauge().value()).isZero();

        String scrape = registry.scrape();
        assertThat(scrape)
                .contains("flowyard_claimed_tasks_total 4.0")
                .contains("flowyard_claim_duration_seconds_bucket{le=")
                .contains("flowyard_task_duration_seconds_bucket{handler=\"echo\",outcome=\"succeeded\",le=")
                .contains("flowyard_task_duration_seconds_count{handler=\"boom\",outcome=\"failed\"} 2")
                .contains("flowyard_task_queue_wait_seconds_bucket{handler=\"nap\",le=")
                .contains("flowyard_heartbeats_total{result=\"ok\"}")
                .contains("flowyard_heartbeats_total{result=\"lost\"} 0.0")
                .contains("flowyard_worker_slots_busy 0.0")
                .contains("flowyard_retries_scheduled_total{kind=\"HANDLER_ERROR\"} 1.0")
                .contains("flowyard_retries_scheduled_total{kind=\"LEASE_EXPIRED\"} 0.0");
    }

    @Test
    @Timeout(60)
    void theTaskSpanContinuesTheStoredTraceContext() throws Exception {
        UUID runId = createRun(List.of(Spec.of("traced", "echo", "{}")));
        jdbc.update("UPDATE task_instance SET trace_parent = ? WHERE run_id = ?",
                "00-" + TRACE_ID + "-" + PARENT_SPAN_ID + "-01", runId);
        startMeasuredWorker("tracer", handlers());

        assertThat(awaitRunFinished(runId, Duration.ofSeconds(20))).isEqualTo("SUCCEEDED");
        SpanData task = awaitSpan("task traced");

        assertThat(task.getTraceId()).isEqualTo(TRACE_ID);
        assertThat(task.getParentSpanId()).isEqualTo(PARENT_SPAN_ID);
        assertThat(task.getParentSpanContext().isRemote()).isTrue();
        assertThat(task.getKind()).isEqualTo(SpanKind.CONSUMER);
        assertThat(task.getAttributes().asMap().entrySet()).extracting(e -> e.getKey().getKey() + "=" + e.getValue())
                .contains("flowyard.run.id=" + runId, "flowyard.task.id=" + taskId(runId, "traced"),
                        "flowyard.task.attempt=1", "flowyard.task.handler=echo", "flowyard.worker.id=tracer",
                        "flowyard.task.outcome=succeeded");

        SpanData claim = awaitSpan("db claim");
        SpanData complete = awaitSpan("db complete");
        for (SpanData db : List.of(claim, complete)) {
            assertThat(db.getTraceId()).isEqualTo(TRACE_ID);
            assertThat(db.getParentSpanId()).isEqualTo(task.getSpanId());
            assertThat(db.getKind()).isEqualTo(SpanKind.CLIENT);
        }
        assertThat(claim.getStartEpochNanos()).isEqualTo(task.getStartEpochNanos());
        assertThat(complete.getEndEpochNanos()).isLessThanOrEqualTo(task.getEndEpochNanos());
    }

    @Test
    @Timeout(60)
    void aTaskWithoutTraceContextStartsItsOwnTrace() throws Exception {
        UUID runId = createRun(List.of(Spec.of("untraced", "echo", "{}")));
        startMeasuredWorker("rooted", handlers());

        assertThat(awaitRunFinished(runId, Duration.ofSeconds(20))).isEqualTo("SUCCEEDED");
        SpanData task = awaitSpan("task untraced");
        assertThat(task.getParentSpanId()).isEqualTo(SpanId.getInvalid());
    }

    private SpanData awaitSpan(String name) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            for (SpanData span : spans.getFinishedSpanItems()) {
                if (span.getName().equals(name)) {
                    return span;
                }
            }
            Thread.sleep(25);
        }
        throw new AssertionError("no span '" + name + "' among " + spans.getFinishedSpanItems().stream()
                .map(SpanData::getName).toList());
    }
}
