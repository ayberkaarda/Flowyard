package dev.flowyard.conformance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/**
 * ADR 0012 conformance scenario C16: {@code GET /workers} over a mixed fleet. The Java worker (reporting every second)
 * and the Go worker must be told apart and must go through the same states at the same events. The stack has the normal
 * timings, so a session counts as lost after 6 s and the Java worker after 3 s.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RegistryScenariosTest {

    private static final String JAVA = "java-1";
    private static final String GO = "conformance:go-1";

    private Stack stack;

    @BeforeAll
    void startStack() throws Exception {
        assumeTrue(Fleet.selected().contains(Fleet.Kind.MIXED), "C16 needs the mixed fleet");
        stack = new Stack(Stack.Timings.NORMAL);
    }

    @AfterAll
    void stopStack() {
        if (stack != null) {
            stack.close();
        }
    }

    @AfterEach
    void cancelRuns() {
        stack.cancelAll();
    }

    /**
     * The entries of {@code GET /workers} by worker id: the latest process of each. An earlier one of the same id (the
     * scenarios share the stack) may be listed beside it while none is live, but not once the latest is.
     */
    private Map<String, JsonNode> workers() throws Exception {
        Map<String, JsonNode> latest = new HashMap<>();
        JsonNode all = stack.operator("GET", "/workers", null).path("workers");
        for (JsonNode worker : all) {
            latest.merge(worker.path("workerId").asText(), worker,
                    (one, two) -> time(one, "startedAt").isAfter(time(two, "startedAt")) ? one : two);
        }
        if (latest.values().stream().allMatch(worker -> worker.path("state").asText().equals("live"))) {
            assertThat(all.size()).as("one entry per live worker: %s", all).isEqualTo(latest.size());
        }
        return latest;
    }

    private Map<String, JsonNode> awaitBoth(Fleet fleet, String state, Duration timeout,
            Predicate<JsonNode> condition) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        Map<String, JsonNode> workers = workers();
        while (!both(workers, worker -> worker.path("state").asText().equals(state) && condition.test(worker))) {
            assertThat(System.nanoTime()).as("both workers %s, last answer %s%n%s", state, workers, fleet.logs())
                    .isLessThan(deadline);
            Thread.sleep(100);
            workers = workers();
        }
        return workers;
    }

    private static boolean both(Map<String, JsonNode> workers, Predicate<JsonNode> condition) {
        return workers.keySet().equals(Set.of(JAVA, GO)) && workers.values().stream().allMatch(condition);
    }

    private static OffsetDateTime time(JsonNode worker, String field) {
        return OffsetDateTime.parse(worker.path(field).asText());
    }

    private static List<String> handlers(JsonNode worker) {
        return Arrays.asList(Stack.MAPPER.convertValue(worker.path("handlers"), String[].class));
    }

    /** C16, SIGKILL: both kinds are listed live with what they are, then lost; a restart replaces the lost entries. */
    @Test
    void c16KilledWorkersAreLostUntilTheyComeBack() throws Exception {
        Map<String, JsonNode> first;
        try (Fleet fleet = Fleet.start(Fleet.Kind.MIXED, stack, Duration.ofSeconds(1))) {
            first = awaitBoth(fleet, "live", Duration.ofSeconds(10), worker -> true);
            JsonNode java = first.get(JAVA);
            JsonNode go = first.get(GO);
            assertThat(java.path("connection").asText()).isEqualTo("database");
            assertThat(java.path("kind").asText()).isEqualTo("java");
            // The boot jar's manifest has a version and the running worker finds it there.
            assertThat(java.path("version").asText(null)).isNotBlank();
            assertThat(java.path("expiresAfterMillis").asLong()).isEqualTo(3_000);
            assertThat(handlers(java)).contains("echo", "sleep", "fail.randomly", "collect", "http.call");
            assertThat(go.path("connection").asText()).isEqualTo("worker-api");
            assertThat(go.path("kind").asText()).isEqualTo("go");
            assertThat(go.path("credential").asText()).isEqualTo("conformance");
            for (JsonNode worker : first.values()) {
                assertThat(worker.path("concurrency").asInt()).isEqualTo(4);
                assertThat(worker.path("runningTasks").asInt(-1)).isZero();
                assertThat(worker.path("duplicateId").asBoolean()).isFalse();
            }
            for (WorkerProcess worker : fleet.workers) {
                worker.kill();
            }
            Map<String, JsonNode> lost = awaitBoth(fleet, "lost", Duration.ofSeconds(15), worker -> true);
            assertThat(lost.values()).allMatch(worker -> worker.path("endedAt").isNull());
        }
        try (Fleet fleet = Fleet.start(Fleet.Kind.MIXED, stack, Duration.ofSeconds(1))) {
            awaitBoth(fleet, "live", Duration.ofSeconds(10), worker -> time(worker, "startedAt")
                    .isAfter(time(first.get(worker.path("workerId").asText()), "startedAt")));
        }
    }

    /** C16, SIGTERM: both kinds stay live while they finish their tasks, for longer than their expiry, then end. */
    @Test
    void c16StoppedWorkersStayLiveUntilTheyHaveDrainedAndThenEnd() throws Exception {
        assumeTrue(WorkerProcess.signalsSupported(), "SIGTERM needs a Unix host");
        try (Fleet fleet = Fleet.start(Fleet.Kind.MIXED, stack, Duration.ofSeconds(30))) {
            List<String> tasks = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                tasks.add("{\"key\":\"s" + i + "\",\"handler\":\"sleep\",\"input\":{\"millis\":16000}}");
            }
            UUID run = stack.startRun(Stack.MAPPER.readTree("{\"name\":\"c16\",\"tasks\":["
                    + String.join(",", tasks) + "]}"));
            Map<String, JsonNode> busy = awaitBoth(fleet, "live", Duration.ofSeconds(10),
                    worker -> worker.path("runningTasks").asInt() == 4);
            OffsetDateTime stoppedAt = time(busy.get(JAVA), "lastSeenAt");
            fleet.workers.forEach(WorkerProcess::stop);

            // A Go session is heard from every 2 s, so this can take 11 s; the tasks run for 16 s.
            awaitBoth(fleet, "live", Duration.ofSeconds(14), worker -> worker.path("runningTasks").asInt() == 4
                    && time(worker, "lastSeenAt").isAfter(stoppedAt.plusSeconds(7)));
            Map<String, JsonNode> ended = awaitBoth(fleet, "ended", Duration.ofSeconds(25), worker -> true);
            for (JsonNode worker : ended.values()) {
                assertThat(worker.path("runningTasks").asInt(-1)).isZero();
                assertThat(worker.path("endedAt").isNull()).isFalse();
            }
            assertThat(stack.awaitRun(run, Duration.ofSeconds(5))).as(fleet.logs()).isEqualTo("SUCCEEDED");
            for (WorkerProcess worker : fleet.workers) {
                assertThat(worker.awaitExit(Duration.ofSeconds(10))).as(worker.id + " exits").isTrue();
            }
        }
    }
}
