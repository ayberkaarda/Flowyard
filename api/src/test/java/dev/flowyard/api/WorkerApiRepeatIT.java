package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.flowyard.api.WorkerClient.Response;
import dev.flowyard.api.workerapi.CredentialSnapshot;
import dev.flowyard.api.workerapi.LeaseReceiptCleaner;
import dev.flowyard.api.workerapi.WorkerPort;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;

/**
 * Repeated calls of the worker API (ADR 0012, deviation 27): numbered log batches, the replay of a recorded failure,
 * the lines that commit with a success, and the number of tasks a success made READY. A worker cannot tell a lost
 * answer from a lost call, so most cases send a call twice and check what the database holds.
 */
@TestPropertySource(properties = "flowyard.worker-api.max-log-lines-per-attempt=40")
@Timeout(180)
class WorkerApiRepeatIT extends WorkerApiITBase {

    /** A second replica on the same database, started by the first test that needs it. */
    private static ConfigurableApplicationContext replica;

    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();

    @AfterAll
    static void stopReplica() {
        if (replica != null) {
            replica.close();
            replica = null;
        }
    }

    /** The same worker process talking to the other replica. */
    private WorkerClient onAnotherReplica(WorkerClient client) {
        if (replica == null) {
            replica = new SpringApplicationBuilder(FlowyardApiApplication.class).run(
                    "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                    "--spring.datasource.username=" + POSTGRES.getUsername(),
                    "--spring.datasource.password=" + POSTGRES.getPassword(), "--server.port=0",
                    "--flowyard.management.port=0", "--flowyard.instance-id=second",
                    "--" + TestAuth.TOKEN_PROPERTY, "--flowyard.worker-api.enabled=true",
                    "--flowyard.worker-api.port=0", "--flowyard.worker-api.address=127.0.0.1",
                    "--flowyard.worker-api.lease-duration=6s", "--flowyard.worker-api.heartbeat-interval=2s",
                    "--flowyard.handlers.known=echo,sleep,fail.randomly,collect");
        }
        replica.getBean(CredentialSnapshot.class).reload();
        WorkerClient other = new WorkerClient(replica.getBean(WorkerPort.class).port(), client.token);
        other.session = client.session;
        other.workerId = client.workerId;
        return other;
    }

    private static String id(JsonNode task) {
        return task.path("taskId").asText();
    }

    private static JsonNode with(JsonNode task, String member, Object value) {
        ObjectNode copy = task.deepCopy();
        copy.set(member, WorkerClient.MAPPER.valueToTree(value));
        return copy;
    }

    /** The task's log without the line the claim writes. */
    private List<String> lines(JsonNode task) {
        return jdbc.queryForList("SELECT message FROM task_log WHERE task_instance_id = ?::uuid "
                + "AND message NOT LIKE 'attempt % started on worker %' ORDER BY id", String.class, id(task));
    }

    private static boolean replayed(Response response) {
        return response.body().path("replayed").asBoolean();
    }

    private static List<String> numbered(String prefix, int count) {
        return IntStream.range(0, count).mapToObj(i -> prefix + i).toList();
    }

    private static Connection connection() throws Exception {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private static void lockTask(Connection holder, JsonNode task, String mode) throws Exception {
        holder.setAutoCommit(false);
        try (PreparedStatement lock = holder.prepareStatement(
                "SELECT 1 FROM task_instance WHERE id = ?::uuid " + mode)) {
            lock.setString(1, id(task));
            lock.execute();
        }
    }

    /**
     * Sends the calls while another connection holds the task's row, so that all of them have found the attempt running
     * before the first one can record its outcome.
     */
    private List<Response> atOnce(JsonNode task, List<Callable<Response>> calls) throws Exception {
        List<Future<Response>> results = new ArrayList<>();
        try (Connection holder = connection()) {
            lockTask(holder, task, "FOR NO KEY UPDATE");
            for (Callable<Response> call : calls) {
                results.add(threads.submit(call));
            }
            awaitLockWaiters(calls.size());
            holder.commit();
        }
        List<Response> responses = new ArrayList<>();
        for (Future<Response> result : results) {
            responses.add(result.get(30, TimeUnit.SECONDS));
        }
        return responses;
    }

    private void awaitLockWaiters(int count) {
        long until = System.nanoTime() + 10_000_000_000L;
        int waiting = 0;
        while (waiting < count && System.nanoTime() < until) {
            sleep(20);
            waiting = jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' "
                    + "AND datname = current_database()", Integer.class);
        }
        assertThat(waiting).as("calls waiting for the task's row").isGreaterThanOrEqualTo(count);
    }

    // ---- Log batches ----

    @Test
    void aNumberedBatchIsWrittenOnceOnAnyReplica() {
        WorkerClient client = registered("seq", 1);
        // Started before the claim: the lease must not run out meanwhile.
        WorkerClient other = onAnotherReplica(client);
        JsonNode task = claimTaskOf(client, startOneTask("echo", "1", null));

        Response first = client.logs(task, 1, List.of("a", "b"));
        assertThat(first.body().path("written").asInt()).isEqualTo(2);
        assertThat(first.body().has("replayed")).isFalse();
        for (WorkerClient again : List.of(client, other)) {
            Response repeat = again.logs(task, 1, List.of("a", "b"));
            assertThat(repeat.result()).isEqualTo("written");
            assertThat(replayed(repeat)).isTrue();
            assertThat(repeat.body().path("written").asInt()).isZero();
        }
        // Numbers only have to grow: a batch the worker gave up on leaves a gap, and nothing older comes after it.
        assertThat(replayed(client.logs(task, 7, List.of("c")))).isFalse();
        assertThat(replayed(client.logs(task, 5, List.of("late")))).isTrue();
        assertThat(lines(task)).containsExactly("a", "b", "c");

        assertThat(client.logs(with(task, "attempt", 2), 8, List.of("x")).result()).isEqualTo("lease_lost");
        assertThat(client.complete(task, "1").result()).isEqualTo("succeeded");
        assertThat(client.logs(task, 8, List.of("x")).result()).isEqualTo("lease_lost");
        assertThat(lines(task)).containsExactly("a", "b", "c", "attempt 1 succeeded");
    }

    @Test
    void batchesWithoutANumberAreWrittenEveryTime() {
        WorkerClient client = registered("plain", 1);
        JsonNode task = claimTaskOf(client, startOneTask("echo", "1", null));
        for (int i = 0; i < 2; i++) {
            Response response = client.logs(task, List.of("same"));
            assertThat(response.body().path("written").asInt()).isEqualTo(1);
            assertThat(response.body().has("replayed")).isFalse();
        }
        assertThat(lines(task)).containsExactly("same", "same");
        assertThat(receipts(task)).isZero();
    }

    @Test
    void theSameBatchSentManyTimesAtOnceIsWrittenOnce() throws Exception {
        WorkerClient client = registered("atonce", 1);
        WorkerClient other = onAnotherReplica(client);
        JsonNode task = claimTaskOf(client, startOneTask("echo", "1", null));
        for (int seq = 1; seq <= 5; seq++) {
            int number = seq;
            List<Future<Response>> calls = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                WorkerClient via = i % 2 == 0 ? client : other;
                calls.add(threads.submit(() -> via.logs(task, number, List.of("batch " + number))));
            }
            int written = 0;
            for (Future<Response> call : calls) {
                Response response = call.get(30, TimeUnit.SECONDS);
                assertThat(response.result()).isEqualTo("written");
                written += replayed(response) ? 0 : 1;
            }
            assertThat(written).isEqualTo(1);
        }
        assertThat(lines(task)).containsExactly("batch 1", "batch 2", "batch 3", "batch 4", "batch 5");
    }

    @Test
    void numbersOutsideTheRangeAreRefused() {
        WorkerClient client = registered("range", 1);
        JsonNode task = claimTaskOf(client, startOneTask("echo", "1", "\"maxAttempts\":1"));
        client.validate = false;
        for (int seq : new int[] {0, -1, Integer.MAX_VALUE}) {
            Response refused = client.logs(task, seq, List.of("x"));
            assertThat(refused.status()).isEqualTo(400);
            assertThat(refused.code()).isEqualTo("INVALID_REQUEST");
        }
        client.validate = true;
        assertThat(client.logs(task, Integer.MAX_VALUE - 1, List.of("last")).result()).isEqualTo("written");
        // The lines of the outcome have a number of their own above all of these.
        assertThat(client.fail(task, "handler_error", "boom", List.of("with the failure")).result())
                .isEqualTo("dead");
        assertThat(lines(task)).startsWith("last", "with the failure").hasSize(3);
    }

    @Test
    void aReplayGivesItsLinesBackToTheBudgetOfTheAttempt() {
        WorkerClient client = registered("budget", 1);
        JsonNode task = claimTaskOf(client, startOneTask("echo", "1", null));
        // The budget is 40 lines.
        assertThat(client.logs(task, 1, numbered("a", 15)).result()).isEqualTo("written");
        for (int i = 0; i < 5; i++) {
            assertThat(replayed(client.logs(task, 1, numbered("a", 15)))).isTrue();
        }
        assertThat(client.logs(task, 2, numbered("b", 25)).result()).isEqualTo("written");
        // The batch that goes over it is replaced by one line.
        assertThat(client.logs(task, 3, List.of("c")).result()).isEqualTo("budget_exhausted");
        assertThat(client.logs(task, 4, List.of("d")).result()).isEqualTo("budget_exhausted");
        assertThat(lines(task)).hasSize(41).endsWith("log budget of 40 lines exhausted");
    }

    /**
     * A failed attempt locks the task first and writes the receipt last. A numbered batch must not hold the receipt
     * while it waits for the task, or the two would wait for each other.
     */
    @Test
    void aBatchWaitingForTheTaskDoesNotHoldTheReceipt() throws Exception {
        WorkerClient client = registered("order", 1);
        JsonNode task = claimTaskOf(client, startOneTask("echo", "1", null));
        assertThat(client.logs(task, 1, List.of("before")).result()).isEqualTo("written");
        Future<Response> batch;
        try (Connection failure = connection()) {
            lockTask(failure, task, "FOR UPDATE");
            batch = threads.submit(() -> client.logs(task, 2, List.of("meanwhile")));
            awaitLockWaiters(1);
            try (PreparedStatement receipt = failure.prepareStatement(
                    "SELECT 1 FROM worker_lease_receipt WHERE lease_token = ?::uuid FOR UPDATE NOWAIT")) {
                receipt.setString(1, task.path("leaseToken").asText());
                assertThat(receipt.executeQuery().next()).isTrue();
            }
            failure.commit();
        }
        assertThat(batch.get(30, TimeUnit.SECONDS).result()).isEqualTo("written");
        assertThat(lines(task)).containsExactly("before", "meanwhile");
    }

    /** The same with a real failure that schedules a retry: both calls are answered, and the late lines are refused. */
    @Test
    void aBatchThatMeetsAScheduledRetryIsRefusedAndHoldsNothingUp() throws Exception {
        WorkerClient client = registered("meets", 1);
        JsonNode task = claimTaskOf(client, startOneTask("echo", "1", "\"maxAttempts\":2,\"backoffMillis\":60000"));
        assertThat(client.logs(task, 1, List.of("before")).result()).isEqualTo("written");
        Future<Response> failure;
        Future<Response> batch;
        try (Connection holder = connection()) {
            holder.setAutoCommit(false);
            try (PreparedStatement lock = holder.prepareStatement(
                    "SELECT 1 FROM worker_lease_receipt WHERE lease_token = ?::uuid FOR UPDATE")) {
                lock.setString(1, task.path("leaseToken").asText());
                lock.execute();
            }
            // Stops the failure at its last statement, with the task locked and its retry written.
            failure = threads.submit(() -> client.fail(task, "handler_error", "boom"));
            awaitLockWaiters(1);
            batch = threads.submit(() -> client.logs(task, 2, List.of("late")));
            awaitLockWaiters(2);
            holder.commit();
        }
        Response failed = failure.get(30, TimeUnit.SECONDS);
        assertThat(failed.result()).isEqualTo("retry_scheduled");
        assertThat(replayed(failed)).isFalse();
        assertThat(batch.get(30, TimeUnit.SECONDS).result()).isEqualTo("lease_lost");
        assertThat(lines(task)).hasSize(2).first().isEqualTo("before");
    }

    // ---- Failed attempts ----

    @Test
    void aRepeatedFailureGetsTheFirstAnswerOnAnyReplica() {
        WorkerClient client = registered("retry", 1);
        WorkerClient other = onAnotherReplica(client);
        JsonNode task = claimTaskOf(client, startOneTask("echo", "1", "\"maxAttempts\":3"));
        Response first = client.fail(task, "handler_error", "boom", List.of("why"));
        assertThat(first.result()).isEqualTo("retry_scheduled");
        assertThat(first.body().has("replayed")).isFalse();
        jdbc.update("UPDATE worker_lease_receipt SET retry_at = now() + interval '20 seconds' "
                + "WHERE lease_token = ?::uuid", task.path("leaseToken").asText());

        // The first call decides: the kind and the error of a repeat change nothing.
        Response second = other.fail(task, "timeout", "another text", List.of("why"));
        sleep(50);
        Response third = client.complete(task, "1", List.of("why"));
        for (Response repeat : List.of(second, third)) {
            assertThat(repeat.result()).isEqualTo("retry_scheduled");
            assertThat(replayed(repeat)).isTrue();
            assertThat(repeat.body().path("attempt").asInt()).isEqualTo(1);
            assertThat(repeat.body().path("maxAttempts").asInt()).isEqualTo(3);
        }
        // What is left of the delay, not the delay of the first answer.
        assertThat(second.body().path("retryInMillis").asLong()).isBetween(1L, 20_000L);
        assertThat(third.body().path("retryInMillis").asLong()).isPositive()
                .isLessThan(second.body().path("retryInMillis").asLong());
        assertThat(lines(task)).hasSize(2).first().isEqualTo("why");
        assertThat(jdbc.queryForObject("SELECT error FROM task_instance WHERE id = ?::uuid", String.class, id(task)))
                .isEqualTo("boom");
    }

    @Test
    void theReceiptHoldsTheTimeOfTheRetry() {
        WorkerClient client = registered("when", 1);
        JsonNode task = claimTaskOf(client, startOneTask("echo", "1", "\"maxAttempts\":2,\"backoffMillis\":60000"));
        assertThat(client.fail(task, "handler_error", "boom").result()).isEqualTo("retry_scheduled");
        assertThat(jdbc.queryForObject("SELECT r.retry_at = t.available_at FROM worker_lease_receipt r "
                + "JOIN task_instance t ON t.id = r.task_id WHERE r.lease_token = ?::uuid", Boolean.class,
                task.path("leaseToken").asText())).isTrue();
    }

    @Test
    void aFailureIsReplayedOnlyToTheWorkerAndAttemptItBelongsTo() {
        WorkerClient client = registered("mine", 1);
        JsonNode task = claimTaskOf(client, startOneTask("echo", "1", "\"maxAttempts\":1"));
        assertThat(client.fail(task, "handler_error", "boom").result()).isEqualTo("dead");
        assertThat(replayed(client.fail(task, "handler_error", "boom"))).isTrue();

        assertThat(client.fail(with(task, "attempt", 2), "handler_error", "x").result()).isEqualTo("lease_lost");
        assertThat(client.fail(with(task, "leaseToken", UUID.randomUUID()), "handler_error", "x").result())
                .isEqualTo("lease_lost");
        assertThat(registered("other", 1).fail(task, "handler_error", "x").result()).isEqualTo("lease_lost");
        WorkerClient sibling = new WorkerClient(client.port, client.token);
        assertThat(sibling.register("w2", UUID.randomUUID(), 1).status()).isEqualTo(201);
        assertThat(sibling.fail(task, "handler_error", "x").result()).isEqualTo("lease_lost");
    }

    @Test
    void aFailureIsStillReplayedAfterARequeueAndDoesNotTouchTheNewAttempt() {
        WorkerClient client = registered("requeue", 1);
        UUID run = startOneTask("echo", "1", "\"maxAttempts\":1");
        JsonNode task = claimTaskOf(client, run);
        assertThat(client.fail(task, "handler_error", "boom").result()).isEqualTo("dead");
        Response dead = client.fail(task, "handler_error", "boom");
        assertThat(dead.result()).isEqualTo("dead");
        assertThat(replayed(dead)).isTrue();
        assertThat(dead.body().has("retryInMillis")).isFalse();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM dead_letter WHERE task_instance_id = ?::uuid",
                Integer.class, id(task))).isEqualTo(1);

        assertThat(postJson("/dlq/" + id(task) + "/requeue", "{}").getStatusCode().value()).isEqualTo(200);
        JsonNode fresh = claimTaskOf(client, run);
        assertThat(fresh.path("attempt").asInt()).isEqualTo(1);
        Response old = client.fail(task, "handler_error", "boom");
        assertThat(old.result()).isEqualTo("dead");
        assertThat(replayed(old)).isTrue();
        assertThat(state(id(task))).isEqualTo("RUNNING");
        assertThat(client.complete(fresh, "1").result()).isEqualTo("succeeded");
    }

    @Test
    void aFailureIsStillReplayedAfterACancel() {
        WorkerClient client = registered("cancel", 2);
        UUID run = startOneTask("echo", "1", "\"maxAttempts\":2");
        JsonNode failed = claimTaskOf(client, run);
        assertThat(client.fail(failed, "handler_error", "boom").result()).isEqualTo("retry_scheduled");
        postJson("/runs/" + run + "/cancel", "{}");
        assertThat(state(id(failed))).isEqualTo("CANCELLED");
        Response repeat = client.fail(failed, "handler_error", "boom");
        assertThat(repeat.result()).isEqualTo("retry_scheduled");
        assertThat(replayed(repeat)).isTrue();

        // Without a recorded outcome the cancel is the answer, as before.
        UUID otherRun = startOneTask("echo", "1", null);
        JsonNode running = claimTaskOf(client, otherRun);
        postJson("/runs/" + otherRun + "/cancel", "{}");
        assertThat(client.fail(running, "handler_error", "boom").result()).isEqualTo("cancelled");
        assertThat(client.complete(running, "1").result()).isEqualTo("cancelled");
    }

    @Test
    void aTimeoutTheServerRecordedIsTheAnswerToTheLateOutcome() {
        WorkerClient client = registered("late", 1);
        JsonNode task = claimTaskOf(client, startOneTask("echo", "1", "\"timeoutMillis\":500,\"maxAttempts\":1"));
        sleep(700);
        assertThat(client.heartbeat(List.of(task)).body().path("leases").get(0).path("result").asText())
                .isEqualTo("timeout");
        for (Response late : List.of(client.fail(task, "timeout", "too slow"), client.complete(task, "1"))) {
            assertThat(late.result()).isEqualTo("dead");
            assertThat(replayed(late)).isTrue();
        }
    }

    @Test
    void aLeaseHandedBackByReleaseOrByReconcilingStaysLost() {
        WorkerClient client = registered("handed", 1);
        for (boolean spent : new boolean[] {false, true}) {
            for (boolean reconcile : new boolean[] {false, true}) {
                UUID run = startOneTask("echo", "1", "\"maxAttempts\":1");
                JsonNode task = claimTaskOf(client, run);
                if (spent) {
                    // The next hand-back counts as a failed attempt, here the last one.
                    jdbc.update("UPDATE task_instance SET release_count = 3 WHERE run_id = ?", run);
                }
                assertThat((reconcile ? client.reconcile(1, List.of()) : client.release(task, "shutdown")).status())
                        .isEqualTo(200);
                assertThat(state(id(task))).isEqualTo(spent ? "DEAD" : "READY");
                assertThat(client.fail(task, "handler_error", "boom").result()).isEqualTo("lease_lost");
                assertThat(client.release(task, "shutdown").result()).isEqualTo("lease_lost");
                postJson("/runs/" + run + "/cancel", "{}");
            }
        }
    }

    @Test
    void twoFailuresAtOnceAreRecordedOnceAndBothAnswered() throws Exception {
        WorkerClient client = registered("both", 1);
        WorkerClient other = onAnotherReplica(client);
        for (int maxAttempts = 1; maxAttempts <= 2; maxAttempts++) {
            JsonNode task = claimTaskOf(client, startOneTask("echo", "1", "\"maxAttempts\":" + maxAttempts));
            List<Response> answers = atOnce(task, List.of(
                    () -> client.fail(task, "handler_error", "boom", List.of("why")),
                    () -> other.fail(task, "handler_error", "boom", List.of("why"))));
            assertThat(answers).extracting(Response::result)
                    .containsOnly(maxAttempts == 1 ? "dead" : "retry_scheduled");
            assertThat(answers.stream().filter(WorkerApiRepeatIT::replayed)).hasSize(1);
            assertThat(lines(task)).hasSize(2).first().isEqualTo("why");
        }
    }

    /** The API died between the lines of a failure and the failure itself: the repeat records only what is missing. */
    @Test
    void aFailureWhoseLinesAreAlreadyStoredIsRecordedWithoutThem() {
        WorkerClient client = registered("died", 1);
        JsonNode task = claimTaskOf(client, startOneTask("echo", "1", "\"maxAttempts\":1"));
        assertThat(client.logs(task, 1, List.of("why")).result()).isEqualTo("written");
        jdbc.update("UPDATE worker_lease_receipt SET log_seq = 2147483647 WHERE lease_token = ?::uuid",
                task.path("leaseToken").asText());
        Response recorded = client.fail(task, "handler_error", "boom", List.of("why"));
        assertThat(recorded.result()).isEqualTo("dead");
        assertThat(recorded.body().has("replayed")).isFalse();
        assertThat(lines(task)).hasSize(2).first().isEqualTo("why");
    }

    // ---- Successes ----

    @Test
    void twoCompletionsAtOnceAreRecordedOnceAndBothAnswered() throws Exception {
        WorkerClient client = registered("twice", 1);
        WorkerClient other = onAnotherReplica(client);
        JsonNode task = claimTaskOf(client, startOneTask("echo", "1", null));
        List<Response> answers = atOnce(task, List.of(
                () -> client.complete(task, "{\"v\":1}", List.of("one", "two")),
                () -> other.complete(task, "{\"v\":1}", List.of("one", "two"))));
        assertThat(answers).extracting(Response::result).containsOnly("succeeded");
        assertThat(answers.stream().filter(WorkerApiRepeatIT::replayed)).hasSize(1);
        assertThat(lines(task)).containsExactly("one", "two", "attempt 1 succeeded");
    }

    @Test
    void theLinesOfASuccessCommitWithIt() throws Exception {
        WorkerClient client = registered("with", 1);
        JsonNode task = claimTaskOf(client, startOneTask("echo", "1", null));
        Future<Response> call;
        try (Connection holder = connection()) {
            lockTask(holder, task, "FOR NO KEY UPDATE");
            call = threads.submit(() -> client.complete(task, "1", List.of("carried")));
            awaitLockWaiters(1);
            assertThat(lines(task)).as("before the success is recorded").isEmpty();
            holder.commit();
        }
        assertThat(call.get(30, TimeUnit.SECONDS).result()).isEqualTo("succeeded");
        assertThat(lines(task)).containsExactly("carried", "attempt 1 succeeded");
        assertThat(receipts(task)).as("a success needs no receipt").isZero();
    }

    @Test
    void theLinesOfARefusedSuccessAreWrittenOnceBeforeTheFailure() {
        WorkerClient client = registered("refused", 1);
        JsonNode task = claimTaskOf(client, startOneTask("echo", "1", "\"maxAttempts\":1"));
        for (int i = 0; i < 2; i++) {
            Response answer = client.complete(task, "\"a\\u0000b\"", List.of("carried"));
            assertThat(answer.result()).isEqualTo("dead");
            assertThat(replayed(answer)).isEqualTo(i == 1);
        }
        assertThat(lines(task)).hasSize(2).first().isEqualTo("carried");
    }

    /**
     * The database failed a first completion and also the release after it, which had stored the lines already: the
     * task still runs, and the repeat records the success without them.
     */
    @Test
    void aSuccessWhoseLinesAreAlreadyStoredIsRecordedWithoutThem() {
        WorkerClient client = registered("stored", 1);
        JsonNode task = claimTaskOf(client, startOneTask("echo", "1", null));
        assertThat(client.logs(task, 1, List.of("carried")).result()).isEqualTo("written");
        jdbc.update("UPDATE worker_lease_receipt SET log_seq = 2147483647 WHERE lease_token = ?::uuid",
                task.path("leaseToken").asText());
        assertThat(client.complete(task, "1", List.of("carried")).result()).isEqualTo("succeeded");
        assertThat(lines(task)).containsExactly("carried", "attempt 1 succeeded");
    }

    /** More lines than a success takes into its transaction, or a fan-out: written first, and still only once. */
    @Test
    void manyLinesAndTheLinesOfAFanOutSourceAreWrittenOnceToo() throws Exception {
        WorkerClient client = registered("first", 2);
        JsonNode many = claimTaskOf(client, startOneTask("echo", "1", null));
        List<String> eleven = numbered("line ", 11);
        List<Response> answers = atOnce(many, List.of(() -> client.complete(many, "1", eleven),
                () -> client.complete(many, "1", eleven)));
        assertThat(answers).extracting(Response::result).containsOnly("succeeded");
        List<String> expected = new ArrayList<>(eleven);
        expected.add("attempt 1 succeeded");
        assertThat(lines(many)).containsExactlyElementsOf(expected);

        JsonNode source = claimTaskOf(client, startFanOut());
        for (int i = 0; i < 2; i++) {
            Response answer = client.complete(source, "{\"items\":[1,2,3]}", List.of("planned"));
            assertThat(answer.result()).isEqualTo("succeeded");
            assertThat(replayed(answer)).isEqualTo(i == 1);
        }
        assertThat(lines(source)).containsExactly("planned", "fan-out 'each': 3 tasks created",
                "attempt 1 succeeded");
    }

    @Test
    void noTextOfALineKeepsASuccessFromBeingRecorded() {
        WorkerClient client = registered("text", 1);
        JsonNode task = claimTaskOf(client, startOneTask("echo", "1", null));
        // Sent as JSON escapes: U+0000, a surrogate without its other half, and a pair that the length limit of 4,000
        // would cut in two.
        String path = "/worker/v1/tasks/" + id(task) + "/complete";
        String line = "{\"level\":\"INFO\",\"message\":\"%s\"}";
        Response done = client.post(path, "{\"leaseToken\":\"" + task.path("leaseToken").asText()
                + "\",\"attempt\":1,\"output\":1,\"logs\":[" + String.join(",", line.formatted("nul \\u0000"),
                        line.formatted("lone \\ud83d"), line.formatted("x".repeat(3999) + "\\ud83d\\ude00"),
                        line.formatted("quote \\\" backslash \\\\ brace } NULL")) + "]}");
        assertThat(done.result()).isEqualTo("succeeded");
        assertThat(lines(task)).containsExactly("nul \\u0000", "lone \\ud83d", "x".repeat(3999),
                "quote \" backslash \\ brace } NULL", "attempt 1 succeeded");
    }

    // ---- The tasks a success made READY ----

    private UUID startFanOut() {
        return startRun("{\"name\":\"fan-" + UUID.randomUUID().toString().substring(0, 8) + "\",\"tasks\":["
                + "{\"key\":\"src\",\"handler\":\"echo\",\"input\":1},"
                + "{\"key\":\"each\",\"handler\":\"echo\",\"input\":\"${item}\",\"fanOut\":{\"from\":\"src\","
                + "\"path\":\"$.items\",\"maxItems\":10}},"
                + "{\"key\":\"join\",\"handler\":\"collect\",\"dependsOn\":[\"each\"]}]}");
    }

    @Test
    void aSuccessReportsTheTasksItMadeReady() {
        WorkerClient client = registered("readied", 4);
        UUID chain = startRun("{\"name\":\"chain-" + UUID.randomUUID().toString().substring(0, 8) + "\",\"tasks\":["
                + "{\"key\":\"a\",\"handler\":\"echo\",\"input\":1},"
                + "{\"key\":\"b\",\"handler\":\"echo\",\"input\":1,\"dependsOn\":[\"a\"]}]}");
        JsonNode a = claimTaskOf(client, chain);
        assertThat(client.complete(a, "1").body().path("readied").asInt(-1)).isEqualTo(1);
        assertThat(client.complete(a, "1").body().has("readied")).as("a replay readies nothing").isFalse();
        assertThat(client.complete(claimTaskOf(client, chain), "1").body().path("readied").asInt(-1)).isZero();

        UUID fanOut = startFanOut();
        assertThat(client.complete(claimTaskOf(client, fanOut), "{\"items\":[1,2,3]}").body().path("readied")
                .asInt(-1)).isEqualTo(3);
        List<Integer> children = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            children.add(client.complete(claimTaskOf(client, fanOut), "1").body().path("readied").asInt(-1));
        }
        assertThat(children).as("only the last parent readies the join").containsExactly(0, 0, 1);
        JsonNode join = claimTaskOf(client, fanOut);
        assertThat(client.fail(join, "handler_error", "x").body().has("readied")).isFalse();
    }

    // ---- Cleanup ----

    @Test
    void theCleanerKeepsYoungReceiptsAndThoseOfRunningAttempts() {
        WorkerClient client = registered("clean", 4);
        JsonNode running = claimTaskOf(client, startOneTask("echo", "1", null));
        JsonNode finished = claimTaskOf(client, startOneTask("echo", "1", null));
        JsonNode young = claimTaskOf(client, startOneTask("echo", "1", "\"maxAttempts\":1"));
        for (JsonNode task : List.of(running, finished, young)) {
            assertThat(client.logs(task, 1, List.of("x")).result()).isEqualTo("written");
        }
        jdbc.update("UPDATE worker_lease_receipt SET touched_at = now() - interval '11 minutes'");
        assertThat(client.complete(finished, "1").result()).isEqualTo("succeeded");
        // Recording the failure starts the time its receipt is kept anew.
        assertThat(client.fail(young, "handler_error", "boom").result()).isEqualTo("dead");

        new LeaseReceiptCleaner(JdbcClient.create(jdbc), Duration.ofSeconds(6)).pass(() -> true);
        assertThat(receipts(finished)).isZero();
        assertThat(receipts(running)).isEqualTo(1);
        assertThat(receipts(young)).isEqualTo(1);
        assertThat(replayed(client.logs(running, 1, List.of("x")))).isTrue();
        assertThat(replayed(client.fail(young, "handler_error", "boom"))).isTrue();

        // Twice a long lease is more than ten minutes.
        jdbc.update("UPDATE worker_lease_receipt SET touched_at = now() - interval '11 minutes' "
                + "WHERE task_id = ?::uuid", id(young));
        new LeaseReceiptCleaner(JdbcClient.create(jdbc), Duration.ofMinutes(6)).pass(() -> true);
        assertThat(receipts(young)).isEqualTo(1);
    }

    private int receipts(JsonNode task) {
        return jdbc.queryForObject("SELECT count(*) FROM worker_lease_receipt WHERE task_id = ?::uuid",
                Integer.class, id(task));
    }
}
