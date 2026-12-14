package dev.flowyard.conformance;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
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
 * ADR 0012 conformance scenarios of the normal group (lease 10 s, heartbeat 2 s, reaper 1 s): C1, C4, C6, C7, C8
 * and C15. Each fleet's run is checked against the scenario's declared end state, not against another fleet's run.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class NormalScenariosTest {

    private Stack stack;

    @BeforeAll
    void startStack() throws Exception {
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

    static Stream<Fleet.Kind> fleets() {
        return Fleet.selected().stream();
    }

    static JsonNode example(String name) throws Exception {
        return Stack.MAPPER.readTree(Files.readString(Path.of(System.getProperty("flowyard.repo"), "examples",
                name)));
    }

    /** C1: the 15-task DAG with every fail.randomly at p 0: all tasks succeed at attempt 1 with declared outputs. */
    @ParameterizedTest
    @MethodSource("fleets")
    void c1HappyDag(Fleet.Kind kind) throws Exception {
        JsonNode definition = example("etl-15.json");
        for (JsonNode task : definition.path("tasks")) {
            if ("fail.randomly".equals(task.path("handler").asText())) {
                ((ObjectNode) task).set("input", Stack.MAPPER.readTree("{\"p\":0}"));
            }
        }
        try (Fleet fleet = Fleet.start(kind, stack, Duration.ofSeconds(5))) {
            UUID run = stack.startRun(definition);
            assertThat(stack.awaitRun(run, Duration.ofSeconds(120))).as(fleet.logs()).isEqualTo("SUCCEEDED");
            Map<String, Map<String, Object>> tasks = stack.tasks(run);
            assertThat(tasks).hasSize(definition.path("tasks").size());
            for (JsonNode task : definition.path("tasks")) {
                Map<String, Object> row = tasks.get(task.path("key").asText());
                assertThat(row.get("state")).isEqualTo("SUCCEEDED");
                assertThat(row.get("attempt")).isEqualTo(1);
                assertThat(json(row.get("output"))).as(task.path("key").asText()).isEqualTo(expectedOutput(task));
            }
        }
    }

    /** The declared output of a built-in handler for its input (numbers compared as doubles). */
    static JsonNode expectedOutput(JsonNode task) throws Exception {
        return switch (task.path("handler").asText()) {
            case "echo" -> task.path("input").isMissingNode() || task.path("input").isNull() ? null
                    : Stack.MAPPER.readTree(task.path("input").toString());
            case "sleep" -> Stack.MAPPER.readTree("{\"sleptMillis\":" + task.path("input").path("millis").asLong()
                    + "}");
            case "fail.randomly" -> Stack.MAPPER.readTree("{\"failed\":false}");
            default -> throw new AssertionError("no declared output for " + task.path("handler").asText());
        };
    }

    static JsonNode json(Object text) throws Exception {
        return text == null ? null : Stack.MAPPER.readTree(text.toString());
    }

    /** C4: a duplicate complete with the same output is a replay; another output is a conflict; one success. */
    @Test
    void c4DuplicateComplete() throws Exception {
        UUID run = stack.startRun(Stack.MAPPER.readTree(
                "{\"name\":\"c4\",\"tasks\":[{\"key\":\"t\",\"handler\":\"echo\",\"input\":{\"v\":1}}]}"));
        RawClient raw = new RawClient(stack.workerPort).register("raw-c4");
        JsonNode task = raw.claimOf(run, Duration.ofSeconds(20));
        assertThat(raw.complete(task, "{\"v\":1}").body().path("result").asText()).isEqualTo("succeeded");
        RawClient.Response replay = raw.complete(task, "{\"v\":1}");
        assertThat(replay.body().path("replayed").asBoolean()).isTrue();
        RawClient.Response conflict = raw.complete(task, "{\"v\":2}");
        assertThat(conflict.status()).isEqualTo(409);
        assertThat(conflict.body().path("code").asText()).isEqualTo("OUTCOME_CONFLICT");
        assertThat((Long) stack.scalar("SELECT count(*) FROM task_log WHERE task_instance_id = ?::uuid AND message "
                + "= 'attempt 1 succeeded'", task.path("taskId").asText())).isEqualTo(1L);
        assertThat(stack.awaitRun(run, Duration.ofSeconds(20))).isEqualTo("SUCCEEDED");
    }

    /** C6: cancelling a run during a 30 s sleep: the task ends CANCELLED without output and the worker stops it. */
    @ParameterizedTest
    @MethodSource("fleets")
    void c6CancelDuringSleep(Fleet.Kind kind) throws Exception {
        try (Fleet fleet = Fleet.start(kind, stack, Duration.ofSeconds(5))) {
            UUID run = stack.startRun(Stack.MAPPER.readTree("{\"name\":\"c6\",\"tasks\":[{\"key\":\"s\","
                    + "\"handler\":\"sleep\",\"input\":{\"millis\":30000}}]}"));
            String worker = awaitRunningWorker(run, "s", Duration.ofSeconds(30));
            stack.cancel(run);
            Map<String, Object> row = stack.tasks(run).get("s");
            assertThat(row.get("state")).isEqualTo("CANCELLED");
            assertThat(row.get("output")).isNull();
            WorkerProcess holder = fleet.byId(worker);
            long bound = 2 * stack.timings.heartbeat().toMillis() + 2000;
            long deadline = System.currentTimeMillis() + bound;
            while (System.currentTimeMillis() < deadline && !holder.output().toLowerCase(java.util.Locale.ROOT).contains("cancel")) {
                Thread.sleep(100);
            }
            assertThat(holder.output().toLowerCase(java.util.Locale.ROOT)).as("the holder noticed the cancellation").contains("cancel");
        }
    }

    /** C7: fail.randomly at p 1 with three attempts: DEAD at attempt 3, a dead letter, descendants and run failed. */
    @ParameterizedTest
    @MethodSource("fleets")
    void c7RetriesToDeadLetter(Fleet.Kind kind) throws Exception {
        try (Fleet fleet = Fleet.start(kind, stack, Duration.ofSeconds(5))) {
            UUID run = stack.startRun(Stack.MAPPER.readTree("{\"name\":\"c7\",\"tasks\":["
                    + "{\"key\":\"f\",\"handler\":\"fail.randomly\",\"input\":{\"p\":1},\"maxAttempts\":3,"
                    + "\"backoffMillis\":100},"
                    + "{\"key\":\"after\",\"handler\":\"echo\",\"dependsOn\":[\"f\"],\"input\":1}]}"));
            assertThat(stack.awaitRun(run, Duration.ofSeconds(60))).as(fleet.logs()).isEqualTo("FAILED");
            Map<String, Map<String, Object>> tasks = stack.tasks(run);
            assertThat(tasks.get("f").get("state")).isEqualTo("DEAD");
            assertThat(tasks.get("f").get("attempt")).isEqualTo(3);
            assertThat((String) tasks.get("f").get("error")).contains("random failure (p=1.0");
            assertThat(tasks.get("after").get("state")).isEqualTo("UPSTREAM_FAILED");
            assertThat((Long) stack.scalar("SELECT count(*) FROM dead_letter WHERE task_instance_id = ?",
                    tasks.get("f").get("id"))).isEqualTo(1L);
        }
    }

    /** C8: fan-out and join: children materialised once, collect's output as declared; mixed fleets share children. */
    @ParameterizedTest
    @MethodSource("fleets")
    void c8FanOutAndJoin(Fleet.Kind kind) throws Exception {
        try (Fleet fleet = Fleet.start(kind, stack, Duration.ofSeconds(5))) {
            for (String example : List.of("fanout-thumbnails.json", "fanout-wide-200.json")) {
                JsonNode definition = example(example);
                UUID run = stack.startRun(definition);
                assertThat(stack.awaitRun(run, Duration.ofSeconds(180))).as(example + "\n" + fleet.logs())
                        .isEqualTo("SUCCEEDED");
                JsonNode fanOutTask = null;
                for (JsonNode task : definition.path("tasks")) {
                    if (task.has("fanOut")) {
                        fanOutTask = task;
                    }
                }
                String key = fanOutTask.path("key").asText();
                JsonNode source = null;
                for (JsonNode task : definition.path("tasks")) {
                    if (task.path("key").asText().equals(fanOutTask.path("fanOut").path("from").asText())) {
                        source = task;
                    }
                }
                int items = source.path("input").path("items").size();
                assertThat((Long) stack.scalar("SELECT count(*) FROM task_instance WHERE run_id = ? AND "
                        + "fan_out_key = ?", run, key)).isEqualTo((long) items);
                Map<String, Object> join = null;
                for (Map<String, Object> row : stack.tasks(run).values()) {
                    if ("collect".equals(stack.scalar("SELECT handler FROM task_instance WHERE id = ?", row.get("id")))) {
                        join = row;
                    }
                }
                JsonNode collected = json(join.get("output"));
                assertThat(collected.path(key).path("count").asInt()).isEqualTo(items);
                assertThat(collected.path(key).path("outputs").size()).isEqualTo(items);
                if (kind == Fleet.Kind.MIXED && example.contains("wide")) {
                    List<Map<String, Object>> by = stack.rows("SELECT DISTINCT position(':' in worker_id) > 0 AS "
                            + "remote FROM task_instance WHERE run_id = ? AND fan_out_key = ?", run, key);
                    assertThat(by).as("both kinds ran children").hasSize(2);
                }
            }
        }
    }

    /** The worker id holding a task once it is RUNNING. */
    private String awaitRunningWorker(UUID run, String key, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            Map<String, Object> row = stack.tasks(run).get(key);
            if (row != null && "RUNNING".equals(row.get("state"))) {
                return (String) row.get("worker_id");
            }
            Thread.sleep(100);
        }
        throw new AssertionError("task " + key + " never ran");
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
            if (kind != Fleet.Kind.JAVA) {
                assertThat(proxy.dropped("logs")).isEqualTo(2);
                assertThat(replays(proxy, "logs")).as("every lost batch was repeated").isEqualTo(2);
                assertThat(proxy.dropped("complete")).isEqualTo(2);
                assertThat(replays(proxy, "complete")).as("every lost success was repeated").isEqualTo(2);
            }
            // Counted after the last repeat, which could still have written a line twice.
            for (Map<String, Object> row : stack.tasks(run).values()) {
                assertThat(row.get("attempt")).as("a lost reply spends no attempt").isEqualTo(1);
                assertThat(lines(row, "sleeping 3000 ms")).as(fleet.logs()).isEqualTo(1);
                assertThat(lines(row, "attempt 1 succeeded")).isEqualTo(1);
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
        UUID run = stack.startRun(Stack.MAPPER.readTree("{\"name\":\"c15raw\",\"tasks\":[{\"key\":\"s\","
                + "\"handler\":\"sleep\",\"input\":{\"millis\":5000},\"maxAttempts\":1}]}"));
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
}
