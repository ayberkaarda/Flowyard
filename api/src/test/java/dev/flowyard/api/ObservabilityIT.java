package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import dev.flowyard.api.observability.StateGauges;
import dev.flowyard.common.TaskState;
import dev.flowyard.common.telemetry.ManagementPort;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SpanProcessor;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

/**
 * Metrics on the management port (and only there) and the trace context the API stores with each task. Tracing is
 * switched on as {@code OTEL_EXPORTER_OTLP_ENDPOINT} would, with an in-memory exporter instead of OTLP.
 */
@AutoConfigureObservability
@TestPropertySource(properties = {
        "management.tracing.enabled=true",
        "management.tracing.sampling.probability=1.0"})
@Import(ObservabilityIT.InMemorySpans.class)
class ObservabilityIT extends PostgresIT {

    static final InMemorySpanExporter SPANS = InMemorySpanExporter.create();

    @TestConfiguration(proxyBeanMethods = false)
    static class InMemorySpans {

        @Bean
        SpanProcessor inMemorySpanProcessor() {
            return SimpleSpanProcessor.create(SPANS);
        }
    }

    private static final Pattern TRACE_PARENT = Pattern.compile("00-([0-9a-f]{32})-([0-9a-f]{16})-01");

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @LocalServerPort
    private int port;

    @Autowired
    private ManagementPort managementPort;

    @Autowired
    private StateGauges gauges;

    @Autowired
    private JdbcTemplate jdbc;

    private String registerWorkflow() {
        String name = uniqueName("observed");
        assertThat(postJson("/workflows", """
                {"name": "%s", "tasks": [
                  {"key": "a", "handler": "echo"},
                  {"key": "b", "handler": "echo", "dependsOn": ["a"]}
                ]}""".formatted(name)).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return name;
    }

    private HttpResponse<String> getRaw(int targetPort, String path, String authorization) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + targetPort + path))
                .timeout(Duration.ofSeconds(10)).GET();
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void theRunCreationTraceIsStoredWithEveryTaskForTheWorkers() throws Exception {
        String name = registerWorkflow();
        String callerTrace = "0af7651916cd43dd8448eb211c80319c";
        String callerSpan = "b7ad6b7169203331";
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("traceparent", "00-" + callerTrace + "-" + callerSpan + "-01");
        ResponseEntity<String> created = http.postForEntity("/workflows/" + name + "/runs",
                new HttpEntity<>("{}", headers), String.class);
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID runId = UUID.fromString(json(created).path("id").asText());

        List<String> stored = jdbc.queryForList("SELECT trace_parent FROM task_instance WHERE run_id = ?",
                String.class, runId);
        assertThat(stored).hasSize(2).containsOnly(stored.get(0));
        Matcher parent = TRACE_PARENT.matcher(stored.get(0));
        assertThat(parent.matches()).as("stored traceparent %s", stored.get(0)).isTrue();
        assertThat(parent.group(1)).isEqualTo(callerTrace);

        // The stored span is "run create", a child of the HTTP server span, itself a child of the caller's span.
        SpanData runCreate = awaitSpan("run create", callerTrace);
        assertThat(runCreate.getSpanId()).isEqualTo(parent.group(2));
        SpanData server = awaitSpan(span -> span.getSpanId().equals(runCreate.getParentSpanId()),
                "parent of 'run create'");
        assertThat(server.getParentSpanId()).isEqualTo(callerSpan);
        assertThat(server.getName()).containsIgnoringCase("post");
    }

    @Test
    void metricsAreServedOnTheManagementPortWithoutTheToken() throws Exception {
        String name = registerWorkflow();
        JsonNode run = json(postJson("/workflows/" + name + "/runs", "{}"));
        assertThat(run.path("id").asText()).isNotBlank();
        gauges.refresh();
        long ready = jdbc.queryForObject("SELECT count(*) FROM task_instance WHERE state = 'READY'", Long.class);
        long deadLetters = jdbc.queryForObject("SELECT count(*) FROM dead_letter", Long.class);

        assertThat(managementPort.port()).isPositive().isNotEqualTo(port);
        HttpResponse<String> scrape = getRaw(managementPort.port(), "/actuator/prometheus", null);

        assertThat(scrape.statusCode()).isEqualTo(200);
        assertThat(scrape.headers().firstValue("Content-Type")).hasValueSatisfying(
                type -> assertThat(type).startsWith("text/plain"));
        assertThat(scrape.body())
                .contains("flowyard_tasks{state=\"READY\"} " + ready + ".0")
                .contains("flowyard_tasks{state=\"UPSTREAM_FAILED\"}")
                .contains("flowyard_runs{state=\"RUNNING\"}")
                .contains("flowyard_dead_letters " + deadLetters + ".0")
                .contains("flowyard_reaper_reclaimed_total")
                .contains("flowyard_retries_scheduled_total{kind=\"LEASE_EXPIRED\"}")
                .contains("flowyard_sse_subscribers")
                .contains("flowyard_events_published_total")
                .contains("flowyard_events_poll_seconds_bucket")
                .contains("flowyard_events_batch_size_bucket")
                .contains("flowyard_events_resync_total")
                .contains("flowyard_events_outbox_oldest_seconds")
                .contains("http_server_requests_seconds_bucket")
                .contains("jvm_memory_used_bytes");
        assertThat(getRaw(managementPort.port(), "/actuator/health", null).statusCode()).isEqualTo(404);
    }

    @Test
    void activeTaskCountsUseAPartialIndexAndTerminalCountsFollowOnTheirOwnRefresh() {
        for (TaskState state : TaskState.values()) {
            assertThat(StateGauges.ACTIVE_TASK_COUNTS.contains("'" + state.name() + "'")).as(state.name())
                    .isEqualTo(!state.isTerminal());
        }
        UUID defId = UUID.randomUUID();
        UUID runId = UUID.randomUUID();
        jdbc.update("INSERT INTO workflow_def (id, name, version, definition) VALUES (?, ?, 1, '{}'::jsonb)",
                defId, uniqueName("history"));
        jdbc.update("INSERT INTO run (id, workflow_def_id, state) VALUES (?, ?, 'RUNNING')", runId, defId);
        try {
            // A long history of finished tasks and a handful of open ones. Finished includes cancelled tasks, which
            // ix_task_instance_open (state <> 'SUCCEEDED') also holds: without them both partial indexes hold the
            // same few rows and the planner's choice between them is a tie.
            jdbc.update("""
                    INSERT INTO task_instance (run_id, task_key, handler, state)
                    SELECT ?, 'done-' || g, 'echo', 'SUCCEEDED' FROM generate_series(1, 20000) g""", runId);
            jdbc.update("""
                    INSERT INTO task_instance (run_id, task_key, handler, state)
                    SELECT ?, 'cancelled-' || g, 'echo', 'CANCELLED' FROM generate_series(1, 2000) g""", runId);
            jdbc.update("""
                    INSERT INTO task_instance (run_id, task_key, handler, state)
                    SELECT ?, 'open-' || g, 'echo', 'READY' FROM generate_series(1, 3) g""", runId);
            jdbc.execute("ANALYZE task_instance");

            String plan = String.join(System.lineSeparator(),
                    jdbc.queryForList("EXPLAIN " + StateGauges.ACTIVE_TASK_COUNTS, String.class));
            System.out.println("active task counts plan:" + System.lineSeparator() + plan);
            assertThat(plan).doesNotContain("Seq Scan").contains("ix_task_instance_active_state");

            long ready = jdbc.queryForObject("SELECT count(*) FROM task_instance WHERE state = 'READY'", Long.class);
            long succeeded = jdbc.queryForObject("SELECT count(*) FROM task_instance WHERE state = 'SUCCEEDED'",
                    Long.class);
            gauges.refreshActive();
            assertThat(gauges.taskCount(TaskState.READY)).isEqualTo(ready);
            gauges.refreshTerminal();
            assertThat(gauges.taskCount(TaskState.SUCCEEDED)).isEqualTo(succeeded);
        } finally {
            jdbc.update("DELETE FROM run WHERE id = ?", runId);
            jdbc.update("DELETE FROM workflow_def WHERE id = ?", defId);
        }
    }

    @Test
    void metricsAreNotReachableOnTheApplicationPort() throws Exception {
        assertThat(getRaw(port, "/actuator/prometheus", null).statusCode()).isEqualTo(401);
        assertThat(getRaw(port, "/actuator/prometheus", "Bearer " + TestAuth.TOKEN).statusCode()).isEqualTo(404);
        assertThat(getRaw(port, "/actuator/metrics", "Bearer " + TestAuth.TOKEN).statusCode()).isEqualTo(404);
        // The open probe is unchanged.
        assertThat(getRaw(port, "/actuator/health", null).statusCode()).isEqualTo(200);
    }

    private static SpanData awaitSpan(String name, String traceId) throws InterruptedException {
        return awaitSpan(span -> span.getName().equals(name) && span.getTraceId().equals(traceId),
                "'" + name + "' in trace " + traceId);
    }

    private static SpanData awaitSpan(Predicate<SpanData> match, String what) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (System.nanoTime() < deadline) {
            for (SpanData span : SPANS.getFinishedSpanItems()) {
                if (match.test(span)) {
                    return span;
                }
            }
            Thread.sleep(25);
        }
        throw new AssertionError("no span " + what + " among "
                + SPANS.getFinishedSpanItems().stream().map(SpanData::getName).toList());
    }
}
