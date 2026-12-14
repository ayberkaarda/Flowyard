package dev.flowyard.conformance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * ADR 0012 conformance scenarios of the fault group (lease 3 s, heartbeat 1 s, reaper 500 ms): C2, C3, C9, C10,
 * C12 and C15. Attempt counts are asserted as the fault dictates; bounds are checked on database timestamps.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class FaultScenariosTest {

    private Stack stack;

    @BeforeAll
    void startStack() throws Exception {
        stack = new Stack(Stack.Timings.FAULT);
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

    static Stream<Fleet.Kind> fleets() {
        return Fleet.selected().stream();
    }

    private UUID sleepRun(String name, long millis, String extra) throws Exception {
        return stack.startRun(Stack.MAPPER.readTree("{\"name\":\"" + name + "\",\"tasks\":[{\"key\":\"s\","
                + "\"handler\":\"sleep\",\"input\":{\"millis\":" + millis + "}" + (extra == null ? "" : "," + extra)
                + "}]}"));
    }

    private String awaitHolder(UUID run) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (System.nanoTime() < deadline) {
            Map<String, Object> row = stack.tasks(run).get("s");
            if (row != null && "RUNNING".equals(row.get("state"))) {
                return (String) row.get("worker_id");
            }
            Thread.sleep(50);
        }
        throw new AssertionError("the task never ran");
    }

    /** C2: SIGKILL the holder of a 10 s sleep: a peer reclaims it after lease plus reaper, attempt 2, SUCCEEDED. */
    @ParameterizedTest
    @MethodSource("fleets")
    void c2CrashMidTask(Fleet.Kind kind) throws Exception {
        try (Fleet fleet = Fleet.start(kind, stack, Duration.ofSeconds(1))) {
            UUID run = sleepRun("c2", 10_000, "\"backoffMillis\":0");
            String holder = awaitHolder(run);
            Timestamp killedAt = stack.scalar("SELECT clock_timestamp()::timestamp");
            fleet.byId(holder).kill();
            assertThat(stack.awaitRun(run, Duration.ofSeconds(60))).as(fleet.logs()).isEqualTo("SUCCEEDED");
            Map<String, Object> row = stack.tasks(run).get("s");
            assertThat(row.get("attempt")).isEqualTo(2);
            assertThat(row.get("worker_id")).isNotEqualTo(holder);
            if (kind == Fleet.Kind.MIXED) {
                assertThat(((String) row.get("worker_id")).contains(":")).isNotEqualTo(holder.contains(":"));
            }
            Timestamp started = stack.scalar("SELECT started_at::timestamp FROM task_instance WHERE id = ?",
                    row.get("id"));
            long bound = stack.timings.lease().toMillis() + 2 * stack.timings.reaper().toMillis() + 2000;
            assertThat(started.getTime() - killedAt.getTime()).isLessThanOrEqualTo(bound);
        }
    }

    /** C3: pause the holder past its lease: the reaper reclaims, attempt 2 succeeds, attempt 1 writes nothing more. */
    @ParameterizedTest
    @MethodSource("fleets")
    void c3PausePastTheLease(Fleet.Kind kind) throws Exception {
        assumeTrue(WorkerProcess.signalsSupported(), "SIGSTOP needs a Unix host");
        try (Fleet fleet = Fleet.start(kind, stack, Duration.ofSeconds(1))) {
            UUID run = sleepRun("c3", 4_000, "\"backoffMillis\":0");
            String holder = awaitHolder(run);
            WorkerProcess paused = fleet.byId(holder);
            paused.pause();
            Thread.sleep(6_000);
            paused.resume();
            assertThat(stack.awaitRun(run, Duration.ofSeconds(60))).as(fleet.logs()).isEqualTo("SUCCEEDED");
            Map<String, Object> row = stack.tasks(run).get("s");
            assertThat(row.get("attempt")).isEqualTo(2);
            assertThat(json(row.get("output")).path("sleptMillis").asLong()).isEqualTo(4000);
            Thread.sleep(2 * stack.timings.heartbeat().toMillis());
            assertThat((Long) stack.scalar("SELECT count(*) FROM task_log l JOIN task_instance t ON t.id = "
                    + "l.task_instance_id WHERE t.id = ? AND l.attempt = 1 AND l.ts > (SELECT started_at FROM "
                    + "task_instance WHERE id = ?)", row.get("id"), row.get("id"))).isZero();
        }
    }

    /** C9: an attempt timeout fails twice then dead-letters; a raw worker that only heartbeats is timed out too. */
    @ParameterizedTest
    @MethodSource("fleets")
    void c9AttemptTimeout(Fleet.Kind kind) throws Exception {
        try (Fleet fleet = Fleet.start(kind, stack, Duration.ofSeconds(1))) {
            UUID run = sleepRun("c9", 5_000, "\"timeoutMillis\":500,\"maxAttempts\":2,\"backoffMillis\":0");
            assertThat(stack.awaitRun(run, Duration.ofSeconds(60))).as(fleet.logs()).isEqualTo("FAILED");
            Map<String, Object> row = stack.tasks(run).get("s");
            assertThat(row.get("state")).isEqualTo("DEAD");
            assertThat(row.get("attempt")).isEqualTo(2);
            assertThat((String) row.get("error")).contains("timed out after");
        }
    }

    @Test
    void c9RawWorkerThatOnlyHeartbeatsIsTimedOutByTheServer() throws Exception {
        UUID run = sleepRun("c9raw", 5_000, "\"timeoutMillis\":800,\"maxAttempts\":1");
        RawClient raw = new RawClient(stack.workerPort).register("raw-c9");
        JsonNode task = raw.claimOf(run, Duration.ofSeconds(20));
        String result = "renewed";
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while ("renewed".equals(result) && System.nanoTime() < deadline) {
            Thread.sleep(stack.timings.heartbeat().toMillis() / 2);
            result = raw.heartbeat(task).body().path("leases").get(0).path("result").asText();
        }
        assertThat(result).isEqualTo("timeout");
        assertThat(stack.tasks(run).get("s").get("state")).isEqualTo("DEAD");
    }

    /** C10: SIGTERM during a long sleep with a 1 s grace: handed back with the attempt taken back, then completed. */
    @ParameterizedTest
    @MethodSource("fleets")
    void c10GracefulShutdownHandsTheTaskBack(Fleet.Kind kind) throws Exception {
        // Process.destroy() is SIGTERM only on Unix; on Windows it terminates the process at once.
        assumeTrue(WorkerProcess.signalsSupported(), "SIGTERM needs a Unix host");
        try (Fleet fleet = Fleet.start(kind, stack, Duration.ofSeconds(1))) {
            UUID run = sleepRun("c10", 5_000, null);
            String holder = awaitHolder(run);
            WorkerProcess stopping = fleet.byId(holder);
            stopping.stop();
            assertThat(stopping.awaitExit(Duration.ofSeconds(20))).isTrue();
            assertThat(stack.awaitRun(run, Duration.ofSeconds(60))).as(fleet.logs()).isEqualTo("SUCCEEDED");
            Map<String, Object> row = stack.tasks(run).get("s");
            assertThat(row.get("attempt")).as("the release took the attempt back").isEqualTo(1);
            // A remote release counts in release_count (RELEASE_UNRECORDED); the Java worker's does not.
            assertThat(row.get("release_count")).isEqualTo(holder.contains(":") ? 1 : 0);
        }
    }

    /** C12: claim replies of the Go workers are lost once: the next claim reconciles, nothing stays RUNNING. */
    @ParameterizedTest
    @MethodSource("fleets")
    void c12LostClaimReply(Fleet.Kind kind) throws Exception {
        try (DropReplyProxy proxy = new DropReplyProxy(stack.workerPort)
                .dropping("claims", 2, answer -> answer.contains("\"taskId\""));
                Fleet fleet = Fleet.start(kind, stack, Duration.ofSeconds(1), i -> proxy.url())) {
            UUID run = stack.startRun(Stack.MAPPER.readTree("{\"name\":\"c12\",\"tasks\":["
                    + "{\"key\":\"a\",\"handler\":\"echo\",\"input\":1},{\"key\":\"b\",\"handler\":\"echo\",\"input\":2},"
                    + "{\"key\":\"c\",\"handler\":\"sleep\",\"input\":{\"millis\":200}}]}"));
            assertThat(stack.awaitRun(run, Duration.ofSeconds(60))).as(fleet.logs()).isEqualTo("SUCCEEDED");
            for (Map<String, Object> row : stack.tasks(run).values()) {
                assertThat(row.get("attempt")).as("a lost reply spends no attempt").isEqualTo(1);
            }
            if (kind == Fleet.Kind.GO) {
                // With only Go workers every claim goes through the proxy (a Java worker may take every task first).
                assertThat(proxy.dropped("claims")).as("the proxy dropped a claim reply").isPositive();
            }
        }
    }

    /**
     * C15: replies of log batches and successes of the Go workers are lost: each call is repeated, and every line and
     * every success is there once. Eight sleeps of 3 s fill both workers, so a Go worker runs some in every fleet.
     */
    @ParameterizedTest
    @MethodSource("fleets")
    void c15LostRepliesOfLogsAndSuccesses(Fleet.Kind kind) throws Exception {
        try (DropReplyProxy proxy = new DropReplyProxy(stack.workerPort).dropping("logs", 2, answer -> true)
                .dropping("complete", 2, answer -> true);
                Fleet fleet = Fleet.start(kind, stack, Duration.ofSeconds(1), i -> proxy.url())) {
            StringBuilder tasks = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                tasks.append(i == 0 ? "" : ",").append("{\"key\":\"s").append(i)
                        .append("\",\"handler\":\"sleep\",\"input\":{\"millis\":3000}}");
            }
            UUID run = stack.startRun(Stack.MAPPER.readTree("{\"name\":\"c15\",\"tasks\":[" + tasks + "]}"));
            assertThat(stack.awaitRun(run, Duration.ofSeconds(60))).as(fleet.logs()).isEqualTo("SUCCEEDED");
            for (Map<String, Object> row : stack.tasks(run).values()) {
                assertThat(row.get("attempt")).as("a lost reply spends no attempt").isEqualTo(1);
                assertThat(lines(row, "sleeping 3000 ms")).as(fleet.logs()).isEqualTo(1);
                assertThat(lines(row, "attempt 1 succeeded")).isEqualTo(1);
            }
            if (kind != Fleet.Kind.JAVA) {
                assertThat(proxy.dropped("logs")).isEqualTo(2);
                assertThat(replays(proxy, "logs")).as("every lost batch was repeated").isEqualTo(2);
                assertThat(proxy.dropped("complete")).isEqualTo(2);
                assertThat(replays(proxy, "complete")).as("every lost success was repeated").isEqualTo(2);
            }
        }
    }

    /** C15: the replies of both failed attempts are lost: one failure line per attempt, one dead letter. */
    @ParameterizedTest
    @MethodSource("fleets")
    void c15LostRepliesOfFailures(Fleet.Kind kind) throws Exception {
        try (DropReplyProxy proxy = new DropReplyProxy(stack.workerPort).dropping("fail", 2, answer -> true);
                Fleet fleet = Fleet.start(kind, stack, Duration.ofSeconds(1), i -> proxy.url())) {
            // Without a backoff the second attempt may start before the first failure is repeated.
            UUID run = stack.startRun(Stack.MAPPER.readTree("{\"name\":\"c15fail\",\"tasks\":[{\"key\":\"s\","
                    + "\"handler\":\"fail.randomly\",\"input\":{\"p\":1},\"maxAttempts\":2,"
                    + "\"backoffMillis\":0}]}"));
            assertThat(stack.awaitRun(run, Duration.ofSeconds(60))).as(fleet.logs()).isEqualTo("FAILED");
            Map<String, Object> row = stack.tasks(run).get("s");
            assertThat(row.get("state")).isEqualTo("DEAD");
            assertThat(row.get("attempt")).isEqualTo(2);
            if (kind == Fleet.Kind.GO) {
                assertThat(proxy.dropped("fail")).isEqualTo(2);
                assertThat(replays(proxy, "fail")).as("every lost failure was repeated").isEqualTo(2);
            }
            assertThat(lines(row, "attempt 1 of 2 failed%")).isEqualTo(1);
            assertThat(lines(row, "attempt 2 of 2 failed%")).isEqualTo(1);
            assertThat((Long) stack.scalar("SELECT count(*) FROM dead_letter WHERE task_instance_id = ?",
                    row.get("id"))).isEqualTo(1);
        }
    }

    /** C15 with the raw client: a batch is stored once, a later number is stored, a repeated failure is replayed. */
    @Test
    void c15RawWorkerRepeatsItsCalls() throws Exception {
        UUID run = sleepRun("c15raw", 5_000, "\"maxAttempts\":1");
        RawClient raw = new RawClient(stack.workerPort).register("raw-c15");
        JsonNode task = raw.claimOf(run, Duration.ofSeconds(20));
        assertThat(raw.logs(task, 3, "first").body().path("written").asInt()).isEqualTo(1);
        JsonNode repeated = raw.logs(task, 3, "first").body();
        assertThat(repeated.path("result").asText()).isEqualTo("written");
        assertThat(repeated.path("replayed").asBoolean()).isTrue();
        assertThat(raw.logs(task, 5, "second").body().path("written").asInt()).isEqualTo(1);
        assertThat(raw.fail(task, "broken").body().path("result").asText()).isEqualTo("dead");
        JsonNode failed = raw.fail(task, "broken").body();
        assertThat(failed.path("result").asText()).isEqualTo("dead");
        assertThat(failed.path("replayed").asBoolean()).isTrue();
        Map<String, Object> row = stack.tasks(run).get("s");
        assertThat(lines(row, "first")).isEqualTo(1);
        assertThat(lines(row, "second")).isEqualTo(1);
        assertThat(lines(row, "attempt 1 of 1 failed%")).isEqualTo(1);
    }

    /** The replays of a call; the run may end before the repeat of the call that ended it. */
    private static int replays(DropReplyProxy proxy, String call) throws Exception {
        for (int i = 0; i < 100 && proxy.replays(call) < 2; i++) {
            Thread.sleep(50);
        }
        return proxy.replays(call);
    }

    /** How many log lines of a task are like {@code pattern}. */
    private long lines(Map<String, Object> task, String pattern) throws Exception {
        return stack.<Long>scalar("SELECT count(*) FROM task_log WHERE task_instance_id = ? AND message LIKE ?",
                task.get("id"), pattern);
    }

    private static JsonNode json(Object text) throws Exception {
        return Stack.MAPPER.readTree(text.toString());
    }
}
