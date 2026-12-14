package dev.flowyard.worker.exec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import dev.flowyard.common.execution.AttemptFailures;
import dev.flowyard.common.execution.DeadLetters;
import dev.flowyard.common.execution.ExecutionSql;
import dev.flowyard.common.execution.FailureKind;
import dev.flowyard.common.execution.LeaseReaper;
import dev.flowyard.common.execution.RunCancellation;
import dev.flowyard.common.execution.RunSweep;
import dev.flowyard.common.workflow.FanOutSpec;
import dev.flowyard.worker.exec.CompletionLockingIT.Gate;
import dev.flowyard.worker.exec.CompletionLockingIT.GatedTx;
import dev.flowyard.worker.handler.HandlerRegistry;
import dev.flowyard.worker.handler.builtin.CollectHandler;
import dev.flowyard.worker.handler.builtin.EchoHandler;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Dynamic fan-out / fan-in (ADR 0006) against a real PostgreSQL: materialisation inside the source's success
 * transaction, the run lock it takes (the ADR 0004 amendment), join promotion, fan-in, and every writer that meets a
 * fan-out (retry, dead letter, requeue, cancel, reaper, sweep). Deterministic interleavings hold a transaction open
 * before its commit ({@link GatedTx}); the safety sweep only runs where a test calls it.
 */
class FanOutIT extends ExecutionIT {

    private static final Duration WAIT = Duration.ofSeconds(15);
    private static final String TRACE_PARENT = "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01";

    private final JdbcClient client = JdbcClient.create(DATA_SOURCE);
    private final PlatformTransactionManager txManager = new DataSourceTransactionManager(DATA_SOURCE);
    private final TransactionTemplate plainTx = new TransactionTemplate(txManager);
    private final GatedTx gatedTx = new GatedTx(txManager);
    private final TaskStore gatedStore = new TaskStore(client, gatedTx);
    private final RunCancellation cancellation = new RunCancellation(client);
    private final DeadLetters deadLetters = new DeadLetters(client);
    private final RunSweep runSweep = new RunSweep(client);
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();

    @AfterEach
    void stopThreads() {
        gatedTx.openAll();
        threads.shutdownNow();
    }

    // ---- 1. Three items. ----

    @Test
    void threeItemsBecomeThreeReadyChildrenAndTheJoinRunsOnceWithTheFanInInIndexOrder() throws Exception {
        UUID runId = createFanOutRun(List.of(Spec.of("list", "echo", "{}"), Spec.of("collect", "collect", "{}")),
                List.of(FanOutDef.of("resize", "list", "double", "collect").withInput("{\"n\": \"${item.n}\", "
                        + "\"label\": \"img-${index}-${item.name}\"}")), Retry.NONE);
        ClaimedTask list = claimOwn(runId, 1).getFirst();
        assertThat(mapper.readTree(list.fanOut()).get(0).path("key").asText()).isEqualTo("resize");
        UUID listId = list.id();

        try (OutboxEvents events = new OutboxEvents()) {
            assertThat(store.succeed(list, """
                    {"items": [{"n": 5, "name": "a"}, {"n": 1, "name": "b"}, {"n": 3, "name": "c"}]}""")).isTrue();

            List<Map<String, Object>> children = jdbc.queryForList("""
                    SELECT task_key, state, attempt, handler, input::text AS input, idempotency_key, trace_parent,
                           fan_out_key, fan_out_index, max_attempts, available_at = created_at AS born_once,
                           created_at = updated_at AS unchanged
                    FROM task_instance WHERE run_id = ? AND fan_out_key IS NOT NULL ORDER BY fan_out_index""", runId);
            assertThat(children).extracting(c -> c.get("task_key")).containsExactly("resize[0]", "resize[1]",
                    "resize[2]");
            for (int i = 0; i < 3; i++) {
                Map<String, Object> child = children.get(i);
                assertThat(child.get("state")).isEqualTo("READY");
                assertThat(child.get("attempt")).isEqualTo(0);
                assertThat(child.get("handler")).isEqualTo("double");
                assertThat(child.get("fan_out_key")).isEqualTo("resize");
                assertThat(child.get("fan_out_index")).isEqualTo(i);
                assertThat(child.get("idempotency_key")).isEqualTo(runId + ":resize[" + i + "]");
                assertThat(child.get("trace_parent")).isEqualTo(TRACE_PARENT);
                assertThat(child.get("max_attempts")).isEqualTo(1);
                assertThat(child.get("born_once")).isEqualTo(true);
                assertThat(child.get("unchanged")).isEqualTo(true);
            }
            assertThat(mapper.readTree((String) children.get(1).get("input")))
                    .isEqualTo(mapper.readTree("{\"n\": 1, \"label\": \"img-1-b\"}"));
            assertThat(edges(runId)).containsExactlyInAnyOrder("list->collect", "list->resize[0]",
                    "list->resize[1]", "list->resize[2]", "resize[0]->collect", "resize[1]->collect",
                    "resize[2]->collect");
            assertThat(taskStates(runId)).containsEntry("list", "SUCCEEDED").containsEntry("collect", "PENDING");
            assertThat(jdbc.queryForObject("SELECT fan_out_expanded_at IS NOT NULL FROM task_instance WHERE id = ?",
                    Boolean.class, listId)).isTrue();
            assertThat(jdbc.queryForList("SELECT message FROM task_log WHERE task_instance_id = ?", String.class,
                    listId)).contains("fan-out 'resize': 3 tasks created");

            // Event order of the source's transaction: its success, then the graph extension.
            List<JsonNode> mine = events.forRun(runId);
            assertThat(mine).extracting(e -> e.path("type").asText() + ":" + e.path("taskKey").asText(""))
                    .containsExactly("task.state_changed:list", "run.graph_extended:", "task.log:list");
            JsonNode extended = mine.get(1);
            assertThat(fields(extended)).containsExactly("type", "runId", "fanOut", "source", "joins", "count",
                    "handler", "maxAttempts", "tasks", "ts");
            assertThat(extended.path("count").asInt()).isEqualTo(3);
            assertThat(extended.path("joins")).isEqualTo(mapper.readTree("[\"collect\"]"));
            assertThat(extended.path("tasks").get(2).path("key").asText()).isEqualTo("resize[2]");
            assertThat(extended.path("tasks").get(2).path("idempotencyKey").asText())
                    .isEqualTo(runId + ":resize[2]");

            // Children run on workers; the join sees their outputs in index order.
            AtomicReference<JsonNode> fanIn = new AtomicReference<>();
            CollectHandler collect = new CollectHandler();
            startWorkers(2, 4, HandlerRegistry.of(Map.of(
                    "double", context -> mapper.createObjectNode().put("v", context.input().path("n").asInt() * 2),
                    "collect", context -> {
                        fanIn.set(context.fanIn());
                        return collect.handle(context);
                    })));
            assertThat(awaitRunFinished(runId, WAIT)).isEqualTo("SUCCEEDED");
            assertThat(fanIn.get().path("resize").path("count").asInt()).isEqualTo(3);
            assertThat(fanIn.get().path("resize").path("truncated").asBoolean()).isFalse();
            List<String> order = new ArrayList<>();
            fanIn.get().path("resize").path("items").forEach(item -> order.add(item.path("index").asInt() + "="
                    + item.path("output").path("v").asInt()));
            assertThat(order).containsExactly("0=10", "1=2", "2=6");
            JsonNode output = mapper.readTree(jdbc.queryForObject(
                    "SELECT output::text FROM task_instance WHERE run_id = ? AND task_key = 'collect'", String.class,
                    runId));
            assertThat(output).isEqualTo(mapper.readTree(
                    "{\"resize\": {\"count\": 3, \"outputs\": [{\"v\": 10}, {\"v\": 2}, {\"v\": 6}]}}"));
            assertThat(events.taskTransitions(runId, "collect", "READY")).isEqualTo(1);
            assertThat(events.runTransitions(runId, "SUCCEEDED")).isEqualTo(1);
        }
    }

    // ---- 2. Empty list. ----

    @Test
    void anEmptyListPromotesTheJoinInTheSourcesTransaction() throws Exception {
        UUID runId = createFanOutRun(List.of(Spec.of("list", "echo", "{}"), Spec.of("join", "collect", "{}")),
                List.of(FanOutDef.of("resize", "list", "echo", "join")), Retry.NONE);
        ClaimedTask list = claimOwn(runId, 1).getFirst();
        try (OutboxEvents events = new OutboxEvents()) {
            assertThat(store.succeed(list, "{\"items\": []}")).isTrue();
            assertThat(taskStates(runId)).containsEntry("list", "SUCCEEDED").containsEntry("join", "READY")
                    .hasSize(2);
            List<JsonNode> mine = events.forRun(runId);
            assertThat(mine).extracting(e -> e.path("type").asText() + ":" + e.path("taskKey").asText("")
                    + ":" + e.path("state").asText("")).containsExactly("task.state_changed:list:SUCCEEDED",
                    "run.graph_extended::", "task.log:list:", "task.state_changed:join:READY");
            assertThat(mine.get(1).path("count").asInt()).isZero();
            assertThat(mine.get(1).path("tasks")).isEmpty();
        }
        ClaimedTask join = claimOwn(runId, 1).getFirst();
        assertThat(join.fanIn()).contains("resize");
        assertThat(store.loadFanIn(join)).isEqualTo(mapper.readTree(
                "{\"resize\": {\"count\": 0, \"truncated\": false, \"items\": []}}"));
        assertThat(store.succeed(join, null)).isTrue();
        assertThat(runState(runId)).isEqualTo("SUCCEEDED");
    }

    @Test
    void theCompletionHookCountsTheChildrenAndAJoinThatIsReadyAtOnce() {
        List<Integer> readied = new ArrayList<>();
        TaskStore hooked = new TaskStore(client, plainTx) {
            @Override
            protected void completing(ClaimedTask task, int count) {
                readied.add(count);
            }
        };
        for (String items : List.of("[1, 2, 3]", "[]")) {
            UUID runId = createFanOutRun(List.of(Spec.of("list", "echo", "{}"), Spec.of("join", "collect", "{}")),
                    List.of(FanOutDef.of("resize", "list", "echo", "join")), Retry.NONE);
            assertThat(hooked.succeed(claimOwn(runId, 1).getFirst(), "{\"items\": " + items + "}")).isTrue();
        }
        assertThat(readied).containsExactly(3, 1);
    }

    @Test
    void anEmptyListOfTheLastTaskWithoutAJoinFinishesTheRunInThePostCommitCheck() {
        UUID runId = createFanOutRun(List.of(Spec.of("list", "echo", "{}")),
                List.of(FanOutDef.of("resize", "list", "echo")), Retry.NONE);
        assertThat(store.succeed(claimOwn(runId, 1).getFirst(), "{\"items\": []}")).isTrue();
        assertThat(runState(runId)).isEqualTo("SUCCEEDED");
    }

    // ---- Run completion: an unexpanded fan-out keeps the run open. ----

    @Test
    void theRunIsNotFinishedWhileAFanOutIsUnexpandedOrItsChildrenAreOpen() {
        UUID runId = createFanOutRun(List.of(Spec.of("list", "echo", "{}"), Spec.of("other", "echo", "{}")),
                List.of(FanOutDef.of("resize", "list", "echo")), Retry.NONE);
        List<ClaimedTask> roots = claimOwn(runId, 2); // list, other
        // Another task finishing while the source has not succeeded: the post-commit check must not finish the run.
        assertThat(store.succeed(roots.get(1), null)).isTrue();
        assertThat(runState(runId)).isEqualTo("RUNNING");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM task_instance WHERE run_id = ? AND state = 'SUCCEEDED'",
                Integer.class, runId)).isEqualTo(1);
        assertThat(runSweep.candidates(1000)).doesNotContain(runId);

        // The source is the last ordinary task and has no join: its children keep the run open.
        assertThat(store.succeed(roots.get(0), "{\"items\": [1, 2]}")).isTrue();
        assertThat(runState(runId)).isEqualTo("RUNNING");
        List<ClaimedTask> children = claimOwn(runId, 2);
        assertThat(store.succeed(children.get(0), null)).isTrue();
        assertThat(runState(runId)).isEqualTo("RUNNING");
        assertThat(store.succeed(children.get(1), null)).isTrue();
        assertThat(runState(runId)).isEqualTo("SUCCEEDED");
    }

    // ---- Fan-in size limit. ----

    @Test
    void aFanInOverItsLimitIsTruncatedWithoutFetchingAnyOutput() throws Exception {
        UUID runId = createFanOutRun(List.of(Spec.of("list", "echo", "{}"), Spec.of("join", "collect", "{}")),
                List.of(FanOutDef.of("big", "list", "echo", "join").withMaxItems(40)), Retry.NONE);
        StringBuilder items = new StringBuilder("{\"items\": [0");
        for (int i = 1; i < 40; i++) {
            items.append(", ").append(i);
        }
        assertThat(store.succeed(claimOwn(runId, 1).getFirst(), items.append("]}").toString())).isTrue();
        String output = "{\"blob\": \"" + "x".repeat(990) + "\"}";
        for (ClaimedTask child : claimOwn(runId, 40)) {
            assertThat(store.succeed(child, output)).isTrue();
        }
        int total = count("SELECT sum(octet_length(output::text))::int FROM task_instance WHERE run_id = '" + runId
                + "' AND fan_out_key = 'big'");
        ClaimedTask join = claimOwn(runId, 1).getFirst();

        // Over the limit: only references are read.
        setFanInLimit(runId, total - 1);
        RecordingStore recording = new RecordingStore();
        JsonNode truncated = recording.loadFanIn(withFanIn(join, runId)).path("big");
        assertThat(recording.outputsFetched).isZero();
        assertThat(recording.referencesFetched).isEqualTo(1);
        assertThat(truncated.path("truncated").asBoolean()).isTrue();
        assertThat(truncated.path("count").asInt()).isEqualTo(40);
        assertThat(truncated.path("items")).hasSize(40).allSatisfy(item -> assertThat(item.has("output")).isFalse());
        assertThat(truncated.path("items").get(39).path("index").asInt()).isEqualTo(39);

        // At the limit: the outputs are handed over.
        setFanInLimit(runId, total);
        RecordingStore within = new RecordingStore();
        JsonNode full = within.loadFanIn(withFanIn(join, runId)).path("big");
        assertThat(within.outputsFetched).isEqualTo(1);
        assertThat(within.referencesFetched).isZero();
        assertThat(full.path("truncated").asBoolean()).isFalse();
        assertThat(full.path("items").get(7).path("output").path("blob").asText()).hasSize(990);
    }

    private void setFanInLimit(UUID runId, int maxBytes) {
        jdbc.update("UPDATE task_instance SET fan_in = jsonb_set(fan_in, '{maxBytes}', to_jsonb(?)) "
                + "WHERE run_id = ? AND task_key = 'join'", maxBytes, runId);
    }

    private ClaimedTask withFanIn(ClaimedTask task, UUID runId) {
        String fanIn = jdbc.queryForObject("SELECT fan_in::text FROM task_instance WHERE run_id = ? "
                + "AND task_key = 'join'", String.class, runId);
        return new ClaimedTask(task.id(), task.runId(), task.taskKey(), task.handler(), task.attempt(),
                task.maxAttempts(), task.leaseToken(), task.idempotencyKey(), task.input(), task.params(),
                task.timeoutMillis(), task.releases(), task.queueWaitMillis(), task.traceParent(), task.fanOut(), fanIn);
    }

    /** Records which fan-in query the store used. */
    private final class RecordingStore extends TaskStore {
        int outputsFetched;
        int referencesFetched;

        RecordingStore() {
            super(client, plainTx);
        }

        @Override
        List<FanIn.ChildOutput> fanInOutputs(UUID runId, List<String> keys) {
            outputsFetched++;
            return super.fanInOutputs(runId, keys);
        }

        @Override
        List<FanIn.ChildOutput> fanInReferences(UUID runId, List<String> keys) {
            referencesFetched++;
            return super.fanInReferences(runId, keys);
        }
    }

    // ---- 3. Atomicity. ----

    @Test
    void aFailureAfterTheSuccessUpdateRollsEverythingBackAndALaterAttemptMaterialisesOnce() throws Exception {
        UUID runId = createFanOutRun(List.of(Spec.of("list", "echo", "{}"), Spec.of("join", "echo", "{}")),
                List.of(FanOutDef.of("resize", "list", "echo", "join")), new Retry(2, 0, 0, 3_600_000));
        // A row that conflicts with the second child's key: the insert fails after the fenced success.
        jdbc.update("INSERT INTO task_instance (run_id, task_key, handler, state, idempotency_key) "
                + "VALUES (?, 'resize[1]', 'echo', 'SUCCEEDED', 'conflict')", runId);
        ClaimedTask first = claimOwn(runId, 1).getFirst();
        String output = "{\"items\": [\"a\", \"b\", \"c\"]}";
        try (OutboxEvents events = new OutboxEvents()) {
            assertThatThrownBy(() -> store.succeed(first, output)).isInstanceOf(DataIntegrityViolationException.class);
            assertThat(taskStates(runId)).containsEntry("list", "RUNNING").containsEntry("join", "PENDING");
            assertThat(count("SELECT count(*) FROM task_instance WHERE run_id = '" + runId
                    + "' AND fan_out_key IS NOT NULL")).isZero();
            assertThat(edges(runId)).containsExactly("list->join");
            assertThat(jdbc.queryForObject("SELECT fan_out_expanded_at IS NULL AND output IS NULL FROM task_instance "
                    + "WHERE id = ?", Boolean.class, first.id())).isTrue();
            assertThat(events.forRun(runId)).isEmpty();
            assertThat(count("SELECT count(*) FROM task_log WHERE task_instance_id = '" + first.id()
                    + "' AND message LIKE 'fan-out%'")).isZero();
        }
        jdbc.update("DELETE FROM task_instance WHERE run_id = ? AND task_key = 'resize[1]'", runId);
        assertThat(store.fail(first, FailureKind.HANDLER_ERROR, "could not store").result())
                .isEqualTo(AttemptFailures.Result.RETRY_SCHEDULED);
        ClaimedTask second = claimOwn(runId, 1).getFirst();
        try (OutboxEvents events = new OutboxEvents()) {
            assertThat(store.succeed(second, output)).isTrue();
            assertThat(events.graphExtended(runId)).hasSize(1);
        }
        assertThat(count("SELECT count(*) FROM task_instance WHERE run_id = '" + runId
                + "' AND fan_out_key = 'resize'")).isEqualTo(3);
    }

    // ---- 4. Exactly once. ----

    @Test
    void aStaleAndTheCurrentCompletionOfTheSourceCreateOneChildSet() throws Exception {
        for (int round = 0; round < 10; round++) {
            UUID runId = createFanOutRun(List.of(Spec.of("list", "echo", "{}"), Spec.of("join", "echo", "{}")),
                    List.of(FanOutDef.of("resize", "list", "echo", "join").withInput("\"${item}\"")),
                    new Retry(2, 0, 0, 3_600_000));
            ClaimedTask stale = claimOwn(runId, 1, Duration.ofMillis(1)).getFirst();
            Thread.sleep(5);
            assertThat(reaper().reap().retried()).isPositive();
            ClaimedTask current = claimOwn(runId, 1).getFirst();
            assertThat(current.leaseToken()).isNotEqualTo(stale.leaseToken());
            try (OutboxEvents events = new OutboxEvents()) {
                CountDownLatch start = new CountDownLatch(1);
                Future<Boolean> a = async(() -> {
                    start.await();
                    return store.succeed(stale, "{\"items\": [1, 2, 3]}");
                });
                Future<Boolean> b = async(() -> {
                    start.await();
                    return store.succeed(current, "{\"items\": [4, 5, 6]}");
                });
                start.countDown();
                assertThat(a.get(WAIT.toSeconds(), TimeUnit.SECONDS)).isFalse();
                assertThat(b.get(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
                assertThat(events.graphExtended(runId)).as("round %d", round).hasSize(1);
            }
            assertThat(jdbc.queryForList("SELECT input::text FROM task_instance WHERE run_id = ? AND fan_out_key "
                    + "IS NOT NULL ORDER BY fan_out_index", String.class, runId)).as("round %d", round)
                    .containsExactly("4", "5", "6");
        }
    }

    @Test
    void theReaperAndALateCompletionOfAnExpiredSourceHaveExactlyOneOutcome() throws Exception {
        LeaseReaper reaper = reaper();
        for (int round = 0; round < 20; round++) {
            UUID runId = createFanOutRun(List.of(Spec.of("list", "echo", "{}"), Spec.of("join", "echo", "{}")),
                    List.of(FanOutDef.of("resize", "list", "echo", "join")), Retry.NONE);
            ClaimedTask list = claimOwn(runId, 1, Duration.ofMillis(1)).getFirst();
            Thread.sleep(5);
            CountDownLatch start = new CountDownLatch(1);
            Future<Boolean> completion = async(() -> {
                start.await();
                return store.succeed(list, "{\"items\": [1, 2]}");
            });
            Future<LeaseReaper.Reaped> reaped = async(() -> {
                start.await();
                return reaper.reap();
            });
            start.countDown();
            boolean succeeded = completion.get(WAIT.toSeconds(), TimeUnit.SECONDS);
            LeaseReaper.Reaped result = reaped.get(WAIT.toSeconds(), TimeUnit.SECONDS);
            assertThat(result.failed()).isZero();
            Map<String, String> states = taskStates(runId);
            if (succeeded) {
                assertThat(result.dead()).as("round %d", round).isZero();
                assertThat(states).containsEntry("list", "SUCCEEDED").containsEntry("resize[0]", "READY")
                        .containsEntry("resize[1]", "READY").containsEntry("join", "PENDING");
            } else {
                assertThat(result.dead()).as("round %d", round).isEqualTo(1);
                assertThat(states).containsOnlyKeys("list", "join").containsEntry("list", "DEAD")
                        .containsEntry("join", "UPSTREAM_FAILED");
                assertThat(runState(runId)).isEqualTo("FAILED");
            }
            jdbc.update("UPDATE task_instance SET state = 'CANCELLED' WHERE run_id = ? AND state IN "
                    + "('PENDING', 'READY', 'RUNNING')", runId);
        }
    }

    // ---- 5. Invalid output. ----

    @Test
    void anInvalidListFailsTheAttemptThenDeadLettersTheSourceAndARequeueMaterialises() throws Exception {
        UUID runId = createFanOutRun(List.of(Spec.of("list", "items", "{}"), Spec.of("join", "echo", "{}")),
                List.of(FanOutDef.of("resize", "list", "echo", "join").withMaxItems(3).withMaxInputBytes(40)
                        .withInput("{\"name\": \"${item.name}\"}")), new Retry(4, 0, 0, 3_600_000));
        List<String> outputs = new CopyOnWriteArrayList<>(List.of(
                "{\"items\": [{\"name\": \"a\"}, {\"name\": \"b\"}, {\"name\": \"c\"}, {\"name\": \"d\"}]}",
                "{\"items\": [{\"name\": \"a\"}, {\"label\": \"b\"}]}",
                "{\"items\": [{\"name\": \"" + "x".repeat(60) + "\"}]}",
                "{\"items\": {\"name\": \"a\"}}",
                "{\"items\": [{\"name\": \"a\"}, {\"name\": \"b\"}]}"));
        HandlerRegistry registry = HandlerRegistry.of(Map.of(
                "items", context -> mapper.readTree(outputs.removeFirst()), "echo", new EchoHandler()));
        startWorker("fan-out-worker", settings(1, Duration.ofSeconds(5)), registry);

        assertThat(awaitRunFinished(runId, WAIT)).isEqualTo("FAILED");
        UUID listId = taskId(runId, "list");
        assertThat(taskStates(runId)).containsOnlyKeys("list", "join").containsEntry("list", "DEAD")
                .containsEntry("join", "UPSTREAM_FAILED");
        List<String> failures = jdbc.queryForList("SELECT message FROM task_log WHERE task_instance_id = ? "
                + "AND message LIKE 'attempt % failed%' ORDER BY id", String.class, listId);
        assertThat(failures).hasSize(4);
        assertThat(failures.get(0)).contains("fan-out 'resize': $.items holds 4 items; the limit is 3");
        assertThat(failures.get(1)).contains("fan-out 'resize': item 1 has no member 'name' (${item.name})");
        assertThat(failures.get(2)).contains("fan-out 'resize': the input of resize[0] is 71 bytes; the limit is 40");
        assertThat(failures.get(3)).contains("fan-out 'resize': $.items holds an object, not an array");
        assertThat(jdbc.queryForObject("SELECT error FROM task_instance WHERE id = ?", String.class, listId))
                .isEqualTo("fan-out 'resize': $.items holds an object, not an array");
        assertThat(edges(runId)).containsExactly("list->join");

        assertThat(plainTx.execute(s -> deadLetters.requeue(listId)).status()).isEqualTo(DeadLetters.Status.REQUEUED);
        assertThat(awaitRunFinished(runId, WAIT)).isEqualTo("SUCCEEDED");
        assertThat(taskStates(runId)).containsOnlyKeys("list", "join", "resize[0]", "resize[1]")
                .allSatisfy((key, state) -> assertThat(state).isEqualTo("SUCCEEDED"));
    }

    // ---- 6. Cancel vs materialising completion. ----

    @Test
    void aCancelWaitsOnTheRunRowHeldByTheMaterialisingCompletionAndThenCancelsEveryChild() throws Exception {
        UUID runId = createFanOutRun(List.of(Spec.of("list", "echo", "{}"), Spec.of("join", "echo", "{}")),
                List.of(FanOutDef.of("resize", "list", "echo", "join")), Retry.NONE);
        ClaimedTask list = claimOwn(runId, 1).getFirst();
        Gate gate = gatedTx.arm();
        Future<Boolean> completion = async(() -> gatedStore.succeed(list, "{\"items\": [1, 2, 3, 4]}"));
        gate.awaitReached();
        assertThat(runRowLockedElsewhere(runId)).as("the materialising completion holds the run row").isTrue();

        Future<RunCancellation.Result> cancel = async(() -> plainTx.execute(s -> cancellation.cancel(runId)));
        awaitLockWaiters(1);
        assertThat(waitingQueries()).as("the cancel waits on the run row, not on a task row")
                .anyMatch(q -> q.contains("FROM run WHERE id"));
        gate.open();

        assertThat(completion.get(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
        assertThat(cancel.get(WAIT.toSeconds(), TimeUnit.SECONDS).status()).isEqualTo(RunCancellation.Status.CANCELLED);
        Map<String, String> states = taskStates(runId);
        assertThat(states).hasSize(6).containsEntry("list", "SUCCEEDED").containsEntry("join", "CANCELLED");
        for (int i = 0; i < 4; i++) {
            assertThat(states).containsEntry("resize[" + i + "]", "CANCELLED");
        }
        assertThat(runState(runId)).isEqualTo("CANCELLED");
        assertCancelledRunsHoldInvariants(List.of(runId));
    }

    @Test
    void aMaterialisingCompletionWaitingForAnUncommittedCancelWritesNothing() throws Exception {
        UUID runId = createFanOutRun(List.of(Spec.of("list", "echo", "{}"), Spec.of("join", "echo", "{}")),
                List.of(FanOutDef.of("resize", "list", "echo", "join")), Retry.NONE);
        ClaimedTask list = claimOwn(runId, 1).getFirst();
        Gate gate = gatedTx.arm();
        Future<RunCancellation.Result> cancel = async(() -> gatedTx.execute(s -> cancellation.cancel(runId)));
        gate.awaitReached();
        try (OutboxEvents events = new OutboxEvents()) {
            Future<Boolean> completion = async(() -> store.succeed(list, "{\"items\": [1, 2]}"));
            awaitLockWaiters(1);
            gate.open();
            assertThat(cancel.get(WAIT.toSeconds(), TimeUnit.SECONDS).status())
                    .isEqualTo(RunCancellation.Status.CANCELLED);
            assertThat(completion.get(WAIT.toSeconds(), TimeUnit.SECONDS)).isFalse();
            assertThat(events.graphExtended(runId)).isEmpty();
        }
        assertThat(taskStates(runId)).containsOnlyKeys("list", "join").containsEntry("list", "CANCELLED")
                .containsEntry("join", "CANCELLED");
        assertThat(edges(runId)).containsExactly("list->join");
    }

    @Test
    void cancelsRacingMaterialisationsAndChildCompletionsNeverDeadlock() throws Exception {
        long deadlocksBefore = deadlocks();
        List<String> errors = Collections.synchronizedList(new ArrayList<>());
        List<UUID> runIds = new ArrayList<>();
        Random random = new Random(11);
        for (int round = 0; round < 20; round++) {
            // Two sources feeding one join: s1 has materialised, its children finish while s2 materialises and the
            // run is cancelled.
            UUID runId = createFanOutRun(List.of(Spec.of("s1", "echo", "{}"), Spec.of("s2", "echo", "{}"),
                            Spec.of("join", "echo", "{}")),
                    List.of(FanOutDef.of("f1", "s1", "echo", "join"), FanOutDef.of("f2", "s2", "echo", "join")),
                    Retry.NONE);
            runIds.add(runId);
            List<ClaimedTask> sources = claimOwn(runId, 2); // s1, s2
            assertThat(store.succeed(sources.get(0), "{\"items\": [1, 2, 3, 4, 5, 6]}")).isTrue();
            List<ClaimedTask> children = claimOwn(runId, 6);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> done = new ArrayList<>();
            for (ClaimedTask child : children) {
                done.add(async(() -> {
                    start.await();
                    return guarded(errors, () -> store.succeed(child, null));
                }));
            }
            done.add(async(() -> {
                start.await();
                return guarded(errors, () -> store.succeed(sources.get(1), "{\"items\": [1, 2, 3, 4, 5]}"));
            }));
            int delay = random.nextInt(4);
            done.add(async(() -> {
                start.await();
                Thread.sleep(delay);
                return guarded(errors, () -> plainTx.execute(s -> cancellation.cancel(runId)));
            }));
            start.countDown();
            for (Future<?> f : done) {
                f.get(WAIT.toSeconds(), TimeUnit.SECONDS);
            }
            assertThat(runState(runId)).as("round %d", round).isEqualTo("CANCELLED");
            assertThat(taskStates(runId).values()).as("round %d", round)
                    .doesNotContain("PENDING", "READY", "RUNNING");
        }
        assertThat(errors).as("errors (40P01 = deadlock)").isEmpty();
        assertThat(deadlocks() - deadlocksBefore).as("deadlocks detected by PostgreSQL").isZero();
        assertCancelledRunsHoldInvariants(runIds);
    }

    /**
     * The deadlock of ADR 0006 ("Why the run lock"), made deterministic: a cancel that locked the run's open rows
     * while the source's completion was uncommitted is held between its locking statement and its update, a worker
     * claims what it can and completes it, then the cancel updates. The join gets the highest id, so a child's
     * completion holds the child and waits for the join. With the run lock the cancel's locking statement runs after
     * the children are committed and locks them, so nothing is claimable and nothing waits in a cycle.
     */
    @Test
    void aCancelHeldBetweenItsLockAndItsUpdateCannotDeadlockWithAChildCompletion() throws Exception {
        UUID runId = createFanOutRun(List.of(Spec.of("list", "echo", "{}"), Spec.of("join", "echo", "{}")),
                List.of(FanOutDef.of("resize", "list", "echo", "join")), Retry.NONE);
        jdbc.update("UPDATE task_instance SET id = ? WHERE run_id = ? AND task_key = 'join'",
                UUID.fromString("ffffffff-ffff-4fff-bfff-" + UUID.randomUUID().toString().substring(24)), runId);
        long deadlocksBefore = deadlocks();
        ClaimedTask list = claimOwn(runId, 1).getFirst();
        Gate gate = gatedTx.arm();
        Future<Boolean> completion = async(() -> gatedStore.succeed(list, "{\"items\": [1, 2, 3, 4]}"));
        gate.awaitReached();
        List<String> errors = Collections.synchronizedList(new ArrayList<>());
        try (Connection cancel = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword())) {
            cancel.setAutoCommit(false);
            // The cancel's statements (RunCancellation), issued one by one.
            Future<Void> locked = async(() -> {
                execute(cancel, ExecutionSql.LOCK_RUN, runId);
                execute(cancel, RunCancellation.LOCK_UNFINISHED_TASKS, runId);
                return null;
            });
            awaitLockWaiters(1);
            gate.open();
            assertThat(completion.get(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
            locked.get(WAIT.toSeconds(), TimeUnit.SECONDS);

            List<ClaimedTask> claimed = store.claim("racer", 100, LEASE).stream()
                    .filter(t -> t.runId().equals(runId)).toList();
            List<Future<Object>> completions = new ArrayList<>();
            for (ClaimedTask child : claimed) {
                completions.add(async(() -> guarded(errors, () -> store.succeed(child, null))));
            }
            if (!claimed.isEmpty()) {
                awaitLockWaiters(claimed.size());
            }
            try {
                execute(cancel, RunCancellation.CANCEL_TASKS, runId);
                execute(cancel, RunCancellation.CANCEL_RUN, runId);
                cancel.commit();
            } catch (SQLException e) {
                errors.add("cancel: " + e.getSQLState() + " " + e.getMessage());
                cancel.rollback();
            }
            for (Future<Object> f : completions) {
                f.get(WAIT.toSeconds(), TimeUnit.SECONDS);
            }
            // A completion chosen as the deadlock victim retries (40P01 is transient) and hides it: count them.
            assertThat(deadlocks() - deadlocksBefore).as("deadlocks detected by PostgreSQL").isZero();
            assertThat(errors).as("errors (40P01 = deadlock)").isEmpty();
            assertThat(claimed).as("children were locked by the cancel, so none was claimable").isEmpty();
        }
        Map<String, String> states = taskStates(runId);
        assertThat(states).hasSize(6).containsEntry("list", "SUCCEEDED").containsEntry("join", "CANCELLED");
        assertThat(runState(runId)).isEqualTo("CANCELLED");
        assertCancelledRunsHoldInvariants(List.of(runId));
    }

    private static void execute(Connection connection, String namedSql, UUID runId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(namedSql.replace(":runId", "?"))) {
            statement.setObject(1, runId);
            statement.execute();
        }
    }

    // ---- 7. Co-parent of the join. ----

    @Test
    void aCoParentOfTheJoinCompletingDuringMaterialisationLeavesThePromotionToTheLastChild() throws Exception {
        for (boolean sourceFirst : new boolean[] {true, false}) {
            UUID runId = createFanOutRun(List.of(Spec.of("list", "echo", "{}"), Spec.of("p", "echo", "{}"),
                    Spec.of("join", "echo", "{}", "p")), List.of(FanOutDef.of("resize", "list", "echo", "join")),
                    Retry.NONE);
            List<ClaimedTask> roots = claimOwn(runId, 2); // list, p
            try (OutboxEvents events = new OutboxEvents()) {
                Gate gate = gatedTx.arm();
                Future<Boolean> first = sourceFirst
                        ? async(() -> gatedStore.succeed(roots.get(0), "{\"items\": [1, 2]}"))
                        : async(() -> gatedStore.succeed(roots.get(1), null));
                gate.awaitReached();
                Future<Boolean> second = sourceFirst
                        ? async(() -> store.succeed(roots.get(1), null))
                        : async(() -> store.succeed(roots.get(0), "{\"items\": [1, 2]}"));
                awaitLockWaiters(1);
                assertThat(second.isDone()).isFalse();
                gate.open();
                assertThat(first.get(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
                assertThat(second.get(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
                assertThat(taskStates(runId)).as("source first: %s", sourceFirst).containsEntry("join", "PENDING");

                List<ClaimedTask> children = claimOwn(runId, 2);
                assertThat(store.succeed(children.get(0), null)).isTrue();
                assertThat(taskStates(runId)).containsEntry("join", "PENDING");
                assertThat(store.succeed(children.get(1), null)).isTrue();
                assertThat(taskStates(runId)).containsEntry("join", "READY");
                assertThat(events.taskTransitions(runId, "join", "READY")).isEqualTo(1);
            }
        }
    }

    // ---- 8. Wide fan-in. ----

    @Test
    void twoHundredChildrenCompletingConcurrentlyPromoteTheJoinOnce() throws Exception {
        for (int round = 0; round < 3; round++) {
            UUID runId = createFanOutRun(List.of(Spec.of("list", "echo", "{}"), Spec.of("join", "echo", "{}")),
                    List.of(FanOutDef.of("wide", "list", "echo", "join").withMaxItems(200)), Retry.NONE);
            StringBuilder items = new StringBuilder("{\"items\": [0");
            for (int i = 1; i < 200; i++) {
                items.append(", ").append(i);
            }
            assertThat(store.succeed(claimOwn(runId, 1).getFirst(), items.append("]}").toString())).isTrue();
            List<ClaimedTask> children = claimOwn(runId, 200);
            try (OutboxEvents events = new OutboxEvents()) {
                CountDownLatch start = new CountDownLatch(1);
                List<Future<Boolean>> done = new ArrayList<>();
                for (ClaimedTask child : children) {
                    done.add(async(() -> {
                        start.await();
                        return store.succeed(child, null);
                    }));
                }
                start.countDown();
                for (Future<Boolean> f : done) {
                    assertThat(f.get(60, TimeUnit.SECONDS)).isTrue();
                }
                assertThat(taskStates(runId)).as("round %d", round).containsEntry("join", "READY");
                assertThat(events.taskTransitions(runId, "join", "READY")).as("round %d", round).isEqualTo(1);
            }
            assertThat(store.succeed(claimOwn(runId, 1).getFirst(), null)).isTrue();
            assertThat(runState(runId)).isEqualTo("SUCCEEDED");
        }
    }

    // ---- 9. Dead child. ----

    @Test
    void aDeadChildBlocksTheJoinAndItsRequeueReopensTheRun() {
        UUID runId = createFanOutRun(List.of(Spec.of("list", "echo", "{}"), Spec.of("join", "echo", "{}")),
                List.of(FanOutDef.of("resize", "list", "echo", "join")), Retry.NONE);
        assertThat(store.succeed(claimOwn(runId, 1).getFirst(), "{\"items\": [1, 2, 3]}")).isTrue();
        List<ClaimedTask> children = claimOwn(runId, 3);
        assertThat(store.fail(children.get(1), FailureKind.HANDLER_ERROR, "boom").result())
                .isEqualTo(AttemptFailures.Result.DEAD);
        assertThat(taskStates(runId)).containsEntry("resize[1]", "DEAD").containsEntry("join", "UPSTREAM_FAILED");
        assertThat(runState(runId)).isEqualTo("FAILED");
        // Siblings finish like any independent branch.
        assertThat(store.succeed(children.get(0), null)).isTrue();
        assertThat(store.succeed(children.get(2), null)).isTrue();
        assertThat(taskStates(runId)).containsEntry("resize[0]", "SUCCEEDED").containsEntry("resize[2]", "SUCCEEDED");

        assertThat(plainTx.execute(s -> deadLetters.requeue(children.get(1).id())).status())
                .isEqualTo(DeadLetters.Status.REQUEUED);
        assertThat(taskStates(runId)).containsEntry("resize[1]", "READY").containsEntry("join", "PENDING");
        assertThat(runState(runId)).isEqualTo("RUNNING");
        assertThat(store.succeed(claimOwn(runId, 1).getFirst(), null)).isTrue();
        assertThat(taskStates(runId)).containsEntry("join", "READY");
        assertThat(store.succeed(claimOwn(runId, 1).getFirst(), null)).isTrue();
        assertThat(runState(runId)).isEqualTo("SUCCEEDED");
    }

    // ---- 10. Last-attempt failure of another parent of the join. ----

    @Test
    void aLastAttemptFailureOfAnotherParentOfTheJoinAndMaterialisationSerializeInBothOrders() throws Exception {
        for (boolean failureFirst : new boolean[] {true, false}) {
            UUID runId = createFanOutRun(List.of(Spec.of("bad", "echo", "{}"), Spec.of("list", "echo", "{}"),
                    Spec.of("join", "echo", "{}", "bad")), List.of(FanOutDef.of("resize", "list", "echo", "join")),
                    Retry.NONE);
            List<ClaimedTask> roots = claimOwn(runId, 2); // bad, list
            Gate gate = gatedTx.arm();
            Future<?> first = failureFirst
                    ? async(() -> gatedStore.fail(roots.get(0), FailureKind.HANDLER_ERROR, "boom"))
                    : async(() -> gatedStore.succeed(roots.get(1), "{\"items\": [1, 2]}"));
            gate.awaitReached();
            Future<?> second = failureFirst
                    ? async(() -> store.succeed(roots.get(1), "{\"items\": [1, 2]}"))
                    : async(() -> store.fail(roots.get(0), FailureKind.HANDLER_ERROR, "boom"));
            awaitLockWaiters(1);
            assertThat(waitingQueries()).as("both take the run row first").anyMatch(q -> q.contains("FROM run WHERE id"));
            gate.open();
            first.get(WAIT.toSeconds(), TimeUnit.SECONDS);
            second.get(WAIT.toSeconds(), TimeUnit.SECONDS);

            assertThat(taskStates(runId)).as("failure first: %s", failureFirst).containsEntry("bad", "DEAD")
                    .containsEntry("list", "SUCCEEDED").containsEntry("join", "UPSTREAM_FAILED")
                    .containsEntry("resize[0]", "READY").containsEntry("resize[1]", "READY");
            assertThat(edges(runId)).contains("resize[0]->join", "resize[1]->join");
            assertThat(runState(runId)).isEqualTo("FAILED");

            // The graph is complete, so a requeue of the failed parent leads to a successful run.
            assertThat(plainTx.execute(s -> deadLetters.requeue(roots.get(0).id())).status())
                    .isEqualTo(DeadLetters.Status.REQUEUED);
            assertThat(taskStates(runId)).containsEntry("join", "PENDING");
            for (ClaimedTask task : claimOwn(runId, 3)) {
                assertThat(store.succeed(task, null)).isTrue();
            }
            assertThat(taskStates(runId)).containsEntry("join", "READY");
            assertThat(store.succeed(claimOwn(runId, 1).getFirst(), null)).isTrue();
            assertThat(runState(runId)).isEqualTo("SUCCEEDED");
        }
    }

    // ---- 11. Sweep. ----

    @Test
    void aSweepDuringAFanOutChangesNothingAndRepairsASkippedFinishCheckInOnePass() {
        UUID runId = createFanOutRun(List.of(Spec.of("list", "echo", "{}"), Spec.of("join", "echo", "{}")),
                List.of(FanOutDef.of("resize", "list", "echo", "join")), Retry.NONE);
        TaskStore crashing = crashingStore();
        assertThat(crashing.succeed(claimOwn(runId, 1).getFirst(), "{\"items\": [1, 2]}")).isTrue();
        List<ClaimedTask> children = claimOwn(runId, 2);
        Map<String, String> before = taskStates(runId);
        assertThat(runSweep.candidates(1000)).doesNotContain(runId);
        RunSweep.Repairs repairs = plainTx.execute(s -> runSweep.sweep(runId));
        assertThat(repairs).isEqualTo(new RunSweep.Repairs(0, 0, 0));
        assertThat(taskStates(runId)).isEqualTo(before);

        assertThat(crashing.succeed(children.get(0), null)).isTrue();
        assertThat(crashing.succeed(children.get(1), null)).isTrue();
        assertThat(crashing.succeed(claimOwn(runId, 1).getFirst(), null)).isTrue(); // join
        assertThat(taskStates(runId).values()).containsOnly("SUCCEEDED");
        assertThat(runState(runId)).isEqualTo("RUNNING");
        assertThat(runSweep.candidates(1000)).contains(runId);
        assertThat(plainTx.execute(s -> runSweep.sweep(runId)).finished()).isEqualTo(1);
        assertThat(runState(runId)).isEqualTo("SUCCEEDED");
    }

    // ---- 12. Independence. ----

    @Test
    void withTheRunRowLockedAChildCompletionReturnsAndTheSourceCompletionWaits() throws Exception {
        UUID runId = createFanOutRun(List.of(Spec.of("s1", "echo", "{}"), Spec.of("s2", "echo", "{}"),
                Spec.of("join", "echo", "{}")), List.of(FanOutDef.of("f1", "s1", "echo", "join"),
                FanOutDef.of("f2", "s2", "echo")), Retry.NONE);
        List<ClaimedTask> sources = claimOwn(runId, 2);
        assertThat(store.succeed(sources.get(0), "{\"items\": [1, 2]}")).isTrue();
        List<ClaimedTask> children = claimOwn(runId, 2);
        try (Connection holder = lockRunRow(runId)) {
            assertThat(async(() -> store.succeed(children.get(0), null)).get(5, TimeUnit.SECONDS)).isTrue();
            Future<Boolean> source = async(() -> store.succeed(sources.get(1), "{\"items\": [1]}"));
            awaitLockWaiters(1);
            Thread.sleep(200);
            assertThat(source.isDone()).as("the materialising completion waits for the run row").isFalse();
            holder.rollback();
            assertThat(source.get(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
        }
        assertThat(taskStates(runId)).containsEntry("f1[0]", "SUCCEEDED").containsEntry("f2[0]", "READY");
    }

    // ---- 13. The check constraint. ----

    @Test
    void theCheckConstraintRejectsAPlainSuccessOfASource() {
        UUID runId = createFanOutRun(List.of(Spec.of("list", "echo", "{}")),
                List.of(FanOutDef.of("resize", "list", "echo")), Retry.NONE);
        ClaimedTask list = claimOwn(runId, 1).getFirst();
        assertThatThrownBy(() -> client.sql(ExecutionSql.COMPLETE_SUCCEEDED)
                .param("id", list.id())
                .param("leaseToken", list.leaseToken())
                .param("output", "{\"items\": [1]}")
                .update())
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_task_instance_fan_out_expanded");
        assertThat(taskStates(runId)).containsEntry("list", "RUNNING");
    }

    // ---- 14. Randomized mix with fan-outs. ----

    @Test
    void randomizedMixWithFanOutsNeverDeadlocksAndKeepsTheInvariants() throws Exception {
        long deadlocksBefore = deadlocks();
        Long fixedSeed = Long.getLong(CompletionLockingIT.MIX_SEED_PROPERTY);
        long seed = fixedSeed != null ? fixedSeed : new Random().nextLong();
        System.out.printf("fan-out mix seed %d (%s; replay with -D%s=%d)%n", seed,
                fixedSeed != null ? "fixed" : "random", CompletionLockingIT.MIX_SEED_PROPERTY, seed);
        Random random = new Random(seed);
        List<UUID> runs = new CopyOnWriteArrayList<>();
        for (int r = 0; r < 16; r++) {
            runs.add(randomRun(random));
        }
        LeaseReaper reaper = reaper();
        List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());
        long end = System.nanoTime() + Duration.ofSeconds(8).toNanos();
        List<Future<?>> workers = new ArrayList<>();
        for (int w = 0; w < 10; w++) {
            long workerSeed = random.nextLong();
            workers.add(threads.submit(() -> {
                Random own = new Random(workerSeed);
                while (System.nanoTime() < end) {
                    try {
                        mixStep(own, runs, reaper);
                    } catch (Throwable e) {
                        errors.add(e);
                    }
                }
                return null;
            }));
        }
        for (Future<?> worker : workers) {
            worker.get(60, TimeUnit.SECONDS);
        }
        Thread.sleep(50);
        while (count("SELECT count(*) FROM task_instance WHERE state = 'RUNNING'") > 0) {
            reaper.reap();
            Thread.sleep(20);
        }

        assertThat(errors).as("seed %d: %s", seed, errors.stream().map(FanOutIT::sqlState).toList()).isEmpty();
        assertThat(deadlocks() - deadlocksBefore).as("deadlocks detected by PostgreSQL, seed %d", seed).isZero();
        assertInvariants(runs, seed);
        String in = in(runs);
        assertThat(count("SELECT count(*) FROM task_instance WHERE run_id IN " + in + " AND fan_out_key IS NOT NULL"))
                .as("children were created").isPositive();
        assertThat(count("SELECT count(*) FROM run WHERE id IN " + in + " AND state = 'SUCCEEDED'")).isPositive();
        System.out.printf("fan-out mix seed %d: %d runs, %s, %d children%n", seed, runs.size(), jdbc.queryForList(
                "SELECT state || ' ' || count(*) FROM run WHERE id IN " + in + " GROUP BY state", String.class),
                count("SELECT count(*) FROM task_instance WHERE run_id IN " + in + " AND fan_out_key IS NOT NULL"));
    }

    private void mixStep(Random random, List<UUID> runs, LeaseReaper reaper) throws Exception {
        int op = random.nextInt(100);
        if (op < 55) {
            for (ClaimedTask task : store.claim("mix", 1 + random.nextInt(3), LEASE)) {
                if (random.nextInt(100) < 75) {
                    try {
                        store.succeed(task, mixOutput(random, task));
                    } catch (FanOutPlanner.FanOutException e) {
                        store.fail(task, FailureKind.HANDLER_ERROR, e.getMessage());
                    }
                } else {
                    store.fail(task, FailureKind.HANDLER_ERROR, "boom");
                }
            }
        } else if (op < 65) {
            for (ClaimedTask task : store.claim("mix-zombie", 1, Duration.ofMillis(1))) {
                if (random.nextBoolean()) {
                    Thread.sleep(random.nextInt(5));
                    try {
                        store.succeed(task, mixOutput(random, task));
                    } catch (FanOutPlanner.FanOutException e) {
                        // an invalid list on a zombie: the reaper takes over
                    }
                }
            }
        } else if (op < 75) {
            reaper.reap();
        } else if (op < 85) {
            for (UUID runId : runSweep.candidates(50)) {
                plainTx.execute(s -> runSweep.sweep(runId));
            }
        } else if (op < 95) {
            // Only dead letters of this mix's own runs: other test classes share the database.
            List<UUID> dead = jdbc.queryForList("SELECT d.task_instance_id FROM dead_letter d "
                    + "JOIN task_instance t ON t.id = d.task_instance_id WHERE t.run_id IN " + in(runs)
                    + " ORDER BY random() LIMIT 1", UUID.class);
            for (UUID taskId : dead) {
                plainTx.execute(s -> deadLetters.requeue(taskId));
            }
        } else if (op < 97) {
            UUID runId = runs.get(random.nextInt(runs.size()));
            plainTx.execute(s -> cancellation.cancel(runId));
        } else {
            long runSeed = random.nextLong();
            runs.add(plainTx.execute(s -> randomRun(new Random(runSeed))));
        }
    }

    /** Output of a mix success: for a source a list of 0 to 4 items, sometimes too long (a failed attempt). */
    private static String mixOutput(Random random, ClaimedTask task) {
        if (task.fanOut() == null) {
            return null;
        }
        int items = random.nextInt(10) == 0 ? 9 : random.nextInt(5);
        StringBuilder out = new StringBuilder("{\"items\": [");
        for (int i = 0; i < items; i++) {
            out.append(i == 0 ? "" : ", ").append(i);
        }
        return out.append("]}").toString();
    }

    /** A random DAG of 6 to 16 ordinary tasks with 1 or 2 fan-outs, each joined by 0 to 2 later tasks. */
    private UUID randomRun(Random random) {
        int size = 6 + random.nextInt(11);
        List<Spec> specs = new ArrayList<>();
        for (int i = 0; i < size; i++) {
            List<String> parents = new ArrayList<>();
            int count = i == 0 ? 0 : random.nextInt(Math.min(i, 3) + 1);
            while (parents.size() < count) {
                String parent = "t" + random.nextInt(i);
                if (!parents.contains(parent)) {
                    parents.add(parent);
                }
            }
            specs.add(new Spec("t" + i, "echo", "{}", parents));
        }
        List<FanOutDef> fanOuts = new ArrayList<>();
        int fanOutCount = 1 + random.nextInt(2);
        for (int f = 0; f < fanOutCount; f++) {
            int source = random.nextInt(size - 1);
            List<String> joins = new ArrayList<>();
            int joinCount = random.nextInt(3);
            for (int j = 0; j < joinCount; j++) {
                String join = "t" + (source + 1 + random.nextInt(size - source - 1));
                if (!joins.contains(join)) {
                    joins.add(join);
                }
            }
            fanOuts.add(FanOutDef.of("f" + f, "t" + source, "echo", joins.toArray(String[]::new)).withMaxItems(5));
        }
        return createFanOutRun(specs, fanOuts, new Retry(1 + random.nextInt(2), 0, 0, 3_600_000));
    }

    private void assertInvariants(List<UUID> runs, long seed) {
        String in = in(runs);
        assertThat(count("""
                SELECT count(*) FROM task_instance c
                JOIN task_edge e ON e.run_id = c.run_id AND e.child_key = c.task_key
                JOIN task_instance p ON p.run_id = e.run_id AND p.task_key = e.parent_key
                WHERE c.run_id IN %s AND c.state IN ('READY', 'RUNNING', 'SUCCEEDED', 'DEAD')
                  AND p.state <> 'SUCCEEDED'""".formatted(in))).as("I1, seed %d", seed).isZero();
        assertThat(count("""
                SELECT count(*) FROM task_instance c
                WHERE c.run_id IN %s AND c.state = 'PENDING'
                  AND NOT EXISTS (SELECT 1 FROM task_edge e
                                  JOIN task_instance p ON p.run_id = e.run_id AND p.task_key = e.parent_key
                                  WHERE e.run_id = c.run_id AND e.child_key = c.task_key
                                    AND p.state <> 'SUCCEEDED')""".formatted(in))).as("I2, seed %d", seed).isZero();
        assertThat(count("""
                SELECT count(*) FROM task_instance c
                JOIN task_edge e ON e.run_id = c.run_id AND e.child_key = c.task_key
                JOIN task_instance p ON p.run_id = e.run_id AND p.task_key = e.parent_key
                WHERE c.run_id IN %s AND c.state IN ('PENDING', 'READY')
                  AND p.state IN ('DEAD', 'UPSTREAM_FAILED')""".formatted(in))).as("I3, seed %d", seed).isZero();
        assertThat(count("""
                SELECT count(*) FROM run r JOIN task_instance t ON t.run_id = r.id
                WHERE r.id IN %s AND r.state = 'SUCCEEDED' AND t.state <> 'SUCCEEDED'""".formatted(in)))
                .as("I4, seed %d", seed).isZero();
        assertThat(count("""
                SELECT count(*) FROM run r
                WHERE r.id IN %s AND r.state NOT IN ('FAILED', 'CANCELLED')
                  AND EXISTS (SELECT 1 FROM task_instance t WHERE t.run_id = r.id AND t.state = 'DEAD')"""
                .formatted(in))).as("I5, seed %d", seed).isZero();
        assertCancelledRunsHoldInvariants(runs);
        assertThat(count("""
                SELECT count(*) FROM run r
                WHERE r.id IN %s AND r.state = 'RUNNING'
                  AND NOT EXISTS (SELECT 1 FROM task_instance t WHERE t.run_id = r.id AND t.state <> 'SUCCEEDED')"""
                .formatted(in))).as("finished run left RUNNING, seed %d", seed).isZero();
        // I8: a source is SUCCEEDED exactly when it is expanded; children exist only below a SUCCEEDED source.
        assertThat(count("""
                SELECT count(*) FROM task_instance s
                WHERE s.run_id IN %s AND s.fan_out IS NOT NULL
                  AND (s.state = 'SUCCEEDED') <> (s.fan_out_expanded_at IS NOT NULL)""".formatted(in)))
                .as("I8 expanded, seed %d", seed).isZero();
        assertThat(count("""
                SELECT count(*) FROM task_instance c
                WHERE c.run_id IN %s AND c.fan_out_key IS NOT NULL
                  AND NOT EXISTS (SELECT 1 FROM task_instance s, jsonb_array_elements(s.fan_out) f
                                  WHERE s.run_id = c.run_id AND s.state = 'SUCCEEDED'
                                    AND f ->> 'key' = c.fan_out_key)""".formatted(in)))
                .as("I8 children below a succeeded source, seed %d", seed).isZero();
        // I9: keys f[0] .. f[n-1], indexes without gaps.
        assertThat(count("""
                SELECT count(*) FROM (
                    SELECT run_id, fan_out_key FROM task_instance
                    WHERE run_id IN %s AND fan_out_key IS NOT NULL
                    GROUP BY run_id, fan_out_key
                    HAVING min(fan_out_index) <> 0 OR max(fan_out_index) <> count(*) - 1
                        OR bool_or(task_key <> fan_out_key || '[' || fan_out_index || ']')) bad"""
                .formatted(in))).as("I9, seed %d", seed).isZero();
        // I10: every join has the structural edge, and an edge from every child of an expanded fan-out.
        assertThat(count("""
                SELECT count(*) FROM task_instance s, jsonb_array_elements(s.fan_out) f,
                     jsonb_array_elements_text(f -> 'joins') j(key)
                WHERE s.run_id IN %s
                  AND NOT EXISTS (SELECT 1 FROM task_edge e WHERE e.run_id = s.run_id
                                    AND e.parent_key = s.task_key AND e.child_key = j.key)""".formatted(in)))
                .as("I10 structural edge, seed %d", seed).isZero();
        assertThat(count("""
                SELECT count(*) FROM task_instance s, jsonb_array_elements(s.fan_out) f,
                     jsonb_array_elements_text(f -> 'joins') j(key), task_instance c
                WHERE s.run_id IN %s AND c.run_id = s.run_id AND c.fan_out_key = f ->> 'key'
                  AND NOT EXISTS (SELECT 1 FROM task_edge e WHERE e.run_id = c.run_id
                                    AND e.parent_key = c.task_key AND e.child_key = j.key)""".formatted(in)))
                .as("I10 child edges, seed %d", seed).isZero();
    }

    private void assertCancelledRunsHoldInvariants(List<UUID> runs) {
        assertThat(count("""
                SELECT count(*) FROM run r
                WHERE r.id IN %s AND r.state = 'CANCELLED'
                  AND (EXISTS (SELECT 1 FROM task_instance t WHERE t.run_id = r.id
                               AND t.state IN ('PENDING', 'READY', 'RUNNING'))
                       OR NOT EXISTS (SELECT 1 FROM task_instance t WHERE t.run_id = r.id
                                      AND t.state <> 'SUCCEEDED'))""".formatted(in(runs)))).as("I6").isZero();
    }

    // ---- Helpers. ----

    /** A fan-out as the API stores it on its source row. */
    record FanOutDef(String key, String from, List<String> path, int maxItems, int maxInputBytes, String handler,
            String inputJson, List<String> joins) {

        static FanOutDef of(String key, String from, String handler, String... joins) {
            return new FanOutDef(key, from, List.of("items"), 50, 65_536, handler, null, List.of(joins));
        }

        FanOutDef withInput(String json) {
            return new FanOutDef(key, from, path, maxItems, maxInputBytes, handler, json, joins);
        }

        FanOutDef withMaxItems(int max) {
            return new FanOutDef(key, from, path, max, maxInputBytes, handler, inputJson, joins);
        }

        FanOutDef withMaxInputBytes(int max) {
            return new FanOutDef(key, from, path, maxItems, max, handler, inputJson, joins);
        }
    }

    /**
     * Inserts a run the way the API does for a definition with fan-outs: ordinary tasks, the structural edge
     * {@code from -> join}, {@code fan_out} on the source rows and {@code fan_in} on the joins, one trace context.
     * Children get the run's retry settings.
     */
    UUID createFanOutRun(List<Spec> specs, List<FanOutDef> fanOuts, Retry retry) {
        List<Spec> withStructural = new ArrayList<>();
        Map<String, List<String>> fanIn = new LinkedHashMap<>();
        for (Spec spec : specs) {
            Set<String> parents = new LinkedHashSet<>(spec.parents());
            for (FanOutDef fanOut : fanOuts) {
                if (fanOut.joins().contains(spec.key())) {
                    parents.add(fanOut.from());
                    fanIn.computeIfAbsent(spec.key(), k -> new ArrayList<>()).add(fanOut.key());
                }
            }
            withStructural.add(new Spec(spec.key(), spec.handler(), spec.input(), List.copyOf(parents)));
        }
        UUID runId = createRun(withStructural, retry);
        jdbc.update("UPDATE task_instance SET trace_parent = ? WHERE run_id = ?", TRACE_PARENT, runId);
        Map<String, List<FanOutSpec>> bySource = new LinkedHashMap<>();
        for (FanOutDef f : fanOuts) {
            Object input;
            try {
                input = f.inputJson() == null ? null : mapper.readValue(f.inputJson(), Object.class);
            } catch (Exception e) {
                throw new IllegalArgumentException(e);
            }
            bySource.computeIfAbsent(f.from(), k -> new ArrayList<>()).add(new FanOutSpec(1, f.key(), f.path(),
                    f.maxItems(), f.maxInputBytes(), f.handler(), input, retry.maxAttempts(), retry.backoffMillis(),
                    retry.maxBackoffMillis(), retry.timeoutMillis(), runId + ":{taskKey}", f.joins()));
        }
        bySource.forEach((source, list) -> jdbc.update("UPDATE task_instance SET fan_out = CAST(? AS jsonb) "
                + "WHERE run_id = ? AND task_key = ?", write(list), runId, source));
        fanIn.forEach((join, keys) -> jdbc.update("UPDATE task_instance SET fan_in = CAST(? AS jsonb) "
                + "WHERE run_id = ? AND task_key = ?", write(Map.of("keys", keys, "maxBytes", 1_048_576)), runId, join));
        return runId;
    }

    private String write(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    private List<String> edges(UUID runId) {
        return jdbc.queryForList("SELECT parent_key || '->' || child_key FROM task_edge WHERE run_id = ? ORDER BY 1",
                String.class, runId);
    }

    private static List<String> fields(JsonNode node) {
        List<String> fields = new ArrayList<>();
        node.fieldNames().forEachRemaining(fields::add);
        return fields;
    }

    private List<ClaimedTask> claimOwn(UUID runId, int expected) {
        return claimOwn(runId, expected, LEASE);
    }

    private List<ClaimedTask> claimOwn(UUID runId, int expected, Duration lease) {
        List<ClaimedTask> claimed = store.claim("tester", 1000, lease).stream()
                .filter(t -> t.runId().equals(runId))
                .sorted(Comparator.comparing(ClaimedTask::taskKey))
                .toList();
        assertThat(claimed).hasSize(expected);
        return claimed;
    }

    /** A store whose worker "dies" between the completion commit and the finish check. */
    private TaskStore crashingStore() {
        return new TaskStore(client, plainTx) {
            @Override
            void finishRunAfterCompletion(UUID runId) {
                // skipped: simulated crash
            }
        };
    }

    private LeaseReaper reaper() {
        return new LeaseReaper(client, plainTx, new AttemptFailures(client, new Random()), 100, 10);
    }

    private <T> Future<T> async(Callable<T> action) {
        return threads.submit(action);
    }

    private static Object guarded(List<String> errors, Callable<?> action) {
        try {
            return action.call();
        } catch (Exception e) {
            errors.add(sqlState(e));
            return null;
        }
    }

    private int count(String sql) {
        return jdbc.queryForObject(sql, Integer.class);
    }

    private static String in(List<UUID> runs) {
        return "(" + String.join(",", runs.stream().map(r -> "'" + r + "'").toList()) + ")";
    }

    /** Whether another session holds the run row: a NOWAIT lock attempt fails with 55P03. */
    private boolean runRowLockedElsewhere(UUID runId) throws SQLException {
        try (Connection probe = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword())) {
            probe.setAutoCommit(false);
            try (PreparedStatement lock = probe.prepareStatement(
                    "SELECT id FROM run WHERE id = ? FOR NO KEY UPDATE NOWAIT")) {
                lock.setObject(1, runId);
                lock.executeQuery().close();
                return false;
            } catch (SQLException e) {
                if ("55P03".equals(e.getSQLState())) {
                    return true;
                }
                throw e;
            } finally {
                probe.rollback();
            }
        }
    }

    /** Statements of this database's sessions that wait for a lock. */
    private List<String> waitingQueries() {
        return jdbc.queryForList("""
                SELECT query FROM pg_stat_activity
                WHERE datname = current_database() AND wait_event_type = 'Lock'""", String.class);
    }

    private void awaitLockWaiters(int n) throws InterruptedException {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (System.nanoTime() < deadline) {
            Integer waiting = jdbc.queryForObject("""
                    SELECT count(*) FROM pg_stat_activity
                    WHERE datname = current_database() AND wait_event_type = 'Lock'""", Integer.class);
            if (waiting != null && waiting >= n) {
                return;
            }
            Thread.sleep(10);
        }
        fail("no session started waiting for a lock");
    }

    private static Connection lockRunRow(UUID runId) throws SQLException {
        Connection connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword());
        connection.setAutoCommit(false);
        try (PreparedStatement lock = connection.prepareStatement(
                "SELECT id FROM run WHERE id = ? FOR NO KEY UPDATE")) {
            lock.setObject(1, runId);
            lock.executeQuery().close();
        }
        return connection;
    }

    private long deadlocks() throws Exception {
        long previous = -1;
        for (int i = 0; i < 30; i++) {
            long current = jdbc.queryForObject("""
                    SELECT deadlocks FROM pg_stat_database WHERE datname = current_database()""", Long.class);
            if (current == previous) {
                return current;
            }
            previous = current;
            Thread.sleep(400);
        }
        return previous;
    }

    private static String sqlState(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql) {
                return sql.getSQLState() + " " + sql.getMessage();
            }
        }
        return error.toString();
    }

    /** Reads the event outbox from the moment it was opened (see {@code CompletionLockingIT.Events}). */
    final class OutboxEvents implements AutoCloseable {
        private final Connection connection;
        private final String start;

        OutboxEvents() throws SQLException {
            connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                    POSTGRES.getPassword());
            try (var statement = connection.createStatement();
                    var rs = statement.executeQuery("SELECT pg_current_snapshot()::text")) {
                rs.next();
                start = rs.getString(1);
            }
        }

        List<JsonNode> forRun(UUID runId) throws Exception {
            List<JsonNode> received = new ArrayList<>();
            try (var statement = connection.prepareStatement("SELECT payload FROM event_outbox "
                    + "WHERE NOT pg_visible_in_snapshot(xid, ?::pg_snapshot) ORDER BY id")) {
                statement.setString(1, start);
                try (var rs = statement.executeQuery()) {
                    while (rs.next()) {
                        JsonNode event = mapper.readTree(rs.getString(1));
                        if (event.path("runId").asText().equals(runId.toString())) {
                            received.add(event);
                        }
                    }
                }
            }
            return received;
        }

        List<JsonNode> graphExtended(UUID runId) throws Exception {
            return forRun(runId).stream().filter(e -> e.path("type").asText().equals("run.graph_extended")).toList();
        }

        long taskTransitions(UUID runId, String taskKey, String state) throws Exception {
            return forRun(runId).stream().filter(e -> e.path("type").asText().equals("task.state_changed")
                    && e.path("taskKey").asText().equals(taskKey) && e.path("state").asText().equals(state)).count();
        }

        long runTransitions(UUID runId, String state) throws Exception {
            return forRun(runId).stream().filter(e -> e.path("type").asText().equals("run.state_changed")
                    && e.path("state").asText().equals(state)).count();
        }

        @Override
        public void close() throws SQLException {
            connection.close();
        }
    }
}
