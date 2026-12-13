package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import dev.flowyard.api.WorkerClient.Response;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/**
 * Reconciling claims (ADR 0012, deviation 26): what a worker hands back by leaving it out of {@code held} follows the
 * rule of a release, so honest recovery costs no attempt and a loop ends in the dead-letter queue.
 */
@ExtendWith(OutputCaptureExtension.class)
class WorkerApiReconcileIT extends WorkerApiITBase {

    /**
     * Backoffs of up to a day. The jitter starts at 0, so with short ones the claim that counted a hand-back could
     * return the task itself now and then; a test must not depend on the delay beyond these odds (about one in a
     * million).
     */
    private void backOffForLong(UUID run) {
        jdbc.update("UPDATE task_instance SET backoff_base_ms = 86400000, backoff_cap_ms = 86400000 WHERE run_id = ?",
                run);
    }

    /** Skips the delay of a release or a retry. */
    private void makeAvailable(UUID run) {
        jdbc.update("UPDATE task_instance SET available_at = now() WHERE run_id = ? AND state = 'READY'", run);
    }

    private Map<String, Object> row(String taskId) {
        return jdbc.queryForMap("SELECT state, attempt, release_count, error, worker_id, lease_token::text AS token, "
                + "greatest(0, round(extract(epoch FROM available_at - updated_at) * 10))::int * 100 AS delay "
                + "FROM task_instance WHERE id = ?::uuid", taskId);
    }

    private void spendReleases(UUID run) {
        jdbc.update("UPDATE task_instance SET release_count = 3 WHERE run_id = ?", run);
    }

    @Test
    void anHonestFirstClaimAndOneLostReplyCostNoAttempt() {
        String token = newCredential("honest");
        WorkerClient crashed = new WorkerClient(workerPort.port(), token);
        assertThat(crashed.register("w", UUID.randomUUID(), 2).status()).isEqualTo(201);
        UUID run = startOneTask("echo", "1", "\"maxAttempts\":1");
        // Nothing to reconcile: the first claim of a session gets its task at once.
        JsonNode task = crashed.reconcile(1, List.of()).body().path("tasks").get(0);
        String id = task.path("taskId").asText();
        assertThat(row(id)).containsEntry("attempt", 1).containsEntry("release_count", 0);

        // The process dies; its successor's first claim hands the task back.
        jdbc.update("UPDATE worker_session SET last_seen = now() - interval '10 minutes' WHERE session_id = ?",
                crashed.session);
        WorkerClient restarted = new WorkerClient(workerPort.port(), token);
        assertThat(restarted.register("w", UUID.randomUUID(), 2).status()).isEqualTo(201);
        assertThat(restarted.reconcile(1, List.of()).status()).isEqualTo(200);
        assertThat(row(id)).containsEntry("state", "READY").containsEntry("attempt", 0)
                .containsEntry("release_count", 1).containsEntry("delay", 500).containsEntry("error", null);

        // The reply of its next claim is lost; the one after recovers the task, after the second delay.
        assertThat(claimTaskOf(restarted, run).path("attempt").asInt()).isEqualTo(1);
        assertThat(restarted.reconcile(1, List.of()).status()).isEqualTo(200);
        assertThat(row(id)).containsEntry("release_count", 2).containsEntry("delay", 1000);
        JsonNode again = claimTaskOf(restarted, run);
        assertThat(again.path("attempt").asInt()).isEqualTo(1);
        assertThat(restarted.complete(again, "1").result()).isEqualTo("succeeded");
    }

    @Test
    void aLoopOfHandingBackAndClaimingEndsInTheDeadLetterQueueLikeALoopOfReleases() {
        List<String> released = loopToTheDeadLetterQueue("byrelease",
                (client, task) -> client.release(task, "shutdown"));
        List<String> reconciled = loopToTheDeadLetterQueue("byreconcile",
                (client, task) -> client.reconcile(1, List.of()));
        assertThat(reconciled).isEqualTo(released);
    }

    /** Hands the task back after every claim until it is dead; returns what history, events and rows say of the run. */
    private List<String> loopToTheDeadLetterQueue(String name, BiConsumer<WorkerClient, JsonNode> handBack) {
        WorkerClient client = registered("loop", 1);
        UUID run = startRun("{\"name\":\"" + name + "\",\"tasks\":[{\"key\":\"a\",\"handler\":\"echo\","
                + "\"input\":1,\"maxAttempts\":2},{\"key\":\"b\",\"handler\":\"echo\","
                + "\"input\":1,\"dependsOn\":[\"a\"]}]}");
        backOffForLong(run);
        List<Integer> attempts = new ArrayList<>();
        String id = null;
        for (int i = 0; i < 30 && (id == null || !"DEAD".equals(state(id))); i++) {
            makeAvailable(run);
            JsonNode task = claimTaskOf(client, run);
            id = task.path("taskId").asText();
            attempts.add(task.path("attempt").asInt());
            handBack.accept(client, task);
        }
        assertThat(attempts).as("four claims per counted attempt").containsExactly(1, 1, 1, 1, 2, 2, 2, 2);
        List<String> seen = new ArrayList<>(jdbc.queryForList("SELECT task_key || ' ' || state || ' ' || attempt "
                + "|| ' ' || release_count || ' ' || (error IS NOT NULL) FROM task_instance WHERE run_id = ? "
                + "ORDER BY task_key", String.class, run));
        seen.add("run " + jdbc.queryForObject("SELECT state FROM run WHERE id = ?", String.class, run));
        seen.addAll(jdbc.queryForList("SELECT 'dead ' || reason || ' ' || attempts FROM dead_letter "
                + "WHERE task_instance_id = ?::uuid", String.class, id));
        seen.addAll(jdbc.queryForList("SELECT level || ' ' || attempt || ' ' || split_part(message, ':', 1) "
                + "FROM task_log WHERE task_instance_id = ?::uuid AND level <> 'INFO' ORDER BY id", String.class, id));
        seen.addAll(history(run));
        assertThat(seen).contains("a DEAD 2 3 true", "b UPSTREAM_FAILED 0 0 false", "run FAILED",
                "dead HANDLER_ERROR 2", "WARN 1 attempt 1 of 2 failed (HANDLER_ERROR)",
                "ERROR 2 attempt 2 of 2 failed (HANDLER_ERROR)");
        return seen;
    }

    /** The history entries of a run at rest, without ids and times. */
    private List<String> history(UUID run) {
        long until = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (true) {
            List<String> entries = new ArrayList<>();
            for (JsonNode entry : json(http.getForEntity("/runs/" + run + "/history?limit=500", String.class))
                    .path("entries")) {
                JsonNode data = entry.path("data");
                entries.add(entry.path("kind").asText() + " " + entry.path("taskKey").asText() + " "
                        + entry.path("cause").asText() + " " + data.path("state").asText() + " "
                        + data.path("attempt").asText() + " " + data.path("attemptEnded").path("outcome").asText()
                        + " " + data.path("attemptEnded").path("failure").asText());
            }
            if (entries.stream().anyMatch(e -> e.startsWith("RUN_STATE") && e.contains("FAILED"))) {
                assertThat(entries).anyMatch(e -> e.contains("RETRY HANDLER_ERROR"))
                        .anyMatch(e -> e.contains("DEAD HANDLER_ERROR")).anyMatch(e -> e.contains("RELEASED"));
                return entries;
            }
            assertThat(System.nanoTime()).as("history of the run: " + entries).isLessThan(until);
            sleep(200);
        }
    }

    @Test
    void onlyTheTasksMissingFromHeldAreHandedBack() {
        WorkerClient client = registered("mixed", 4);
        UUID run = startEchoTasks(3);
        // In a run of its own: that run fails, and READY tasks of a failed run could not be cancelled after the test.
        UUID failing = startOneTask("echo", "1", "\"maxAttempts\":1");
        List<JsonNode> tasks = new ArrayList<>();
        client.claim(4).body().path("tasks").forEach(tasks::add);
        assertThat(tasks).hasSize(4);
        tasks.sort(java.util.Comparator.comparing(t -> t.path("runId").asText().equals(failing.toString())));
        String kept = tasks.get(0).path("taskId").asText();
        String fresh = tasks.get(1).path("taskId").asText();
        String retried = tasks.get(2).path("taskId").asText();
        String dead = tasks.get(3).path("taskId").asText();
        jdbc.update("UPDATE task_instance SET release_count = 3 WHERE id IN (?::uuid, ?::uuid, ?::uuid)", kept, retried,
                dead);
        backOffForLong(run);
        Map<String, Object> before = row(kept);

        assertThat(client.reconcile(1, List.of(UUID.fromString(kept))).body().path("tasks").size()).isZero();

        assertThat(row(kept)).isEqualTo(before);
        assertThat(row(fresh)).containsEntry("state", "READY").containsEntry("attempt", 0)
                .containsEntry("release_count", 1);
        assertThat(row(retried)).containsEntry("state", "READY").containsEntry("attempt", 1)
                .containsEntry("release_count", 0);
        assertThat((String) row(retried).get("error")).startsWith("no outcome after 4 claims");
        assertThat(state(dead)).isEqualTo("DEAD");
        assertThat(client.heartbeat(List.of(tasks.get(0))).body().path("leases").get(0).path("result").asText())
                .isEqualTo("renewed");
        assertThat(client.complete(tasks.get(0), "1").result()).isEqualTo("succeeded");
        assertThat(client.complete(tasks.get(2), "1").result()).isEqualTo("lease_lost");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM dead_letter d JOIN task_instance t "
                + "ON t.id = d.task_instance_id WHERE t.run_id = ?", Integer.class, failing)).isEqualTo(1);
    }

    @Test
    void aFullBatchOfCountedHandBacksIsOneTransaction() {
        WorkerClient client = registered("batch", 32);
        UUID run = startEchoTasks(32);
        assertThat(client.claim(32).body().path("tasks").size()).isEqualTo(32);
        spendReleases(run);
        backOffForLong(run);
        assertThat(client.reconcile(32, List.of()).status()).isEqualTo(200);
        // All of this stays true if a task is claimed again at once: xmin, the transaction that wrote a row, is read
        // from the log lines of the failures, which nothing changes later, not from the tasks.
        assertThat(jdbc.queryForMap("SELECT count(*) AS lines, count(DISTINCT l.task_instance_id) AS tasks, "
                + "count(DISTINCT l.xmin::text) AS transactions FROM task_log l JOIN task_instance t "
                + "ON t.id = l.task_instance_id WHERE t.run_id = ? AND l.message LIKE 'attempt 1 of % failed (%'", run))
                .containsEntry("lines", 32L).containsEntry("tasks", 32L).containsEntry("transactions", 1L);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM task_instance WHERE run_id = ? AND release_count = 0 "
                + "AND error LIKE 'no outcome after 4 claims%'", Integer.class, run)).isEqualTo(32);
    }

    private int countedFailures(UUID run) {
        Integer lines = jdbc.queryForObject("SELECT count(*) FROM task_log l JOIN task_instance t "
                + "ON t.id = l.task_instance_id WHERE t.run_id = ? AND l.message LIKE 'attempt % failed (%'",
                Integer.class, run);
        return lines == null ? 0 : lines;
    }

    @Test
    void aWorkerThatHandsTasksBackAllTheTimeIsReportedOncePerMinute(CapturedOutput output) {
        WorkerClient client = registered("noisy", 1);
        UUID run = startOneTask("echo", "1", "\"maxAttempts\":100");
        backOffForLong(run);
        for (int i = 0; i < 6; i++) {
            makeAvailable(run);
            claimTaskOf(client, run);
            assertThat(client.reconcile(1, List.of()).status()).isEqualTo(200);
        }
        String credential = client.token.substring(4, client.token.indexOf('_', 4));
        assertThat(output.toString().lines().filter(l -> l.contains("handed back") && l.contains(credential)))
                .hasSize(1);
    }

    /** Both calls wait for the task's row, in a known order: the first ends the lease, the second changes nothing. */
    @ParameterizedTest
    @CsvSource({"true,false", "true,true", "false,false", "false,true"})
    void theFirstOfAHandBackAndACompletionToGetTheRowWins(boolean handBackFirst, boolean spent) throws Exception {
        WorkerClient client = registered("order", 1);
        UUID run = startOneTask("echo", "1", "\"maxAttempts\":5");
        backOffForLong(run);
        JsonNode task = claimTaskOf(client, run);
        String id = task.path("taskId").asText();
        if (spent) {
            spendReleases(run);
        }
        Callable<Response> handBack = () -> client.reconcile(1, List.of());
        Callable<Response> complete = () -> client.complete(task, "1");
        CountDownLatch now = new CountDownLatch(0);
        FutureTask<Response> first;
        FutureTask<Response> second;
        try (Connection holder = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword())) {
            holder.setAutoCommit(false);
            try (PreparedStatement lock = holder.prepareStatement(
                    "SELECT id FROM task_instance WHERE id = ?::uuid FOR UPDATE")) {
                lock.setString(1, id);
                lock.execute();
            }
            first = started(now, handBackFirst ? handBack : complete);
            awaitWaitingForTasks(1);
            second = started(now, handBackFirst ? complete : handBack);
            awaitWaitingForTasks(2);
            holder.rollback();
        }
        Response completed = (handBackFirst ? second : first).get();
        assertThat((handBackFirst ? first : second).get().status()).isEqualTo(200);
        assertThat(completed.result()).isEqualTo(handBackFirst ? "lease_lost" : "succeeded");
        assertEndedOnce(run, id, completed.result(), spent);
    }

    /** Waits until {@code n} statements on tasks wait for a lock. */
    private void awaitWaitingForTasks(int n) {
        long until = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() "
                + "AND wait_event_type = 'Lock' AND query LIKE '%task_instance%'", Integer.class) < n) {
            assertThat(System.nanoTime()).as(n + " statements waiting for the task").isLessThan(until);
            sleep(10);
        }
    }

    /** The lease ended exactly once, by the completion or by a hand-back. */
    private void assertEndedOnce(UUID run, String id, String completed, boolean spent) {
        if ("succeeded".equals(completed)) {
            assertThat(row(id)).containsEntry("state", "SUCCEEDED").containsEntry("attempt", 1);
            assertThat(countedFailures(run)).isZero();
        } else {
            assertThat(completed).isEqualTo("lease_lost");
            assertThat(row(id)).containsEntry("state", "READY").containsEntry("attempt", spent ? 1 : 0)
                    .containsEntry("release_count", spent ? 0 : 1);
            assertThat(countedFailures(run)).isEqualTo(spent ? 1 : 0);
        }
    }

    /** Two hand-backs, a heartbeat and a completion of the same lease at once: whoever wins, the lease ends once. */
    @Test
    void handBacksAHeartbeatAndACompletionAtTheSameTimeEndTheLeaseOnce() throws Exception {
        WorkerClient client = registered("race", 1);
        for (int i = 0; i < 30; i++) {
            boolean spent = i % 2 == 1;
            UUID run = startOneTask("echo", "1", "\"maxAttempts\":5");
            backOffForLong(run);
            JsonNode task = claimTaskOf(client, run);
            String id = task.path("taskId").asText();
            if (spent) {
                spendReleases(run);
            }
            CountDownLatch start = new CountDownLatch(1);
            FutureTask<Response> completed = started(start, () -> client.complete(task, "1"));
            List<FutureTask<Response>> others = List.of(started(start, () -> client.reconcile(1, List.of())),
                    started(start, () -> client.reconcile(1, List.of())),
                    started(start, () -> client.heartbeat(List.of(task))));
            start.countDown();
            String result = completed.get().result();
            for (FutureTask<Response> other : others) {
                assertThat(other.get().status()).isEqualTo(200);
            }
            assertEndedOnce(run, id, result, spent);
            postJson("/runs/" + run + "/cancel", "{}");
        }
    }

    private static FutureTask<Response> started(CountDownLatch start, Callable<Response> call) {
        FutureTask<Response> task = new FutureTask<>(() -> {
            start.await();
            return call.call();
        });
        Thread.ofVirtual().start(task);
        return task;
    }

    @Test
    void theLastHandBackOfACancelledRunChangesNothing() {
        WorkerClient client = registered("gone", 1);
        UUID run = startOneTask("echo", "1", "\"maxAttempts\":1");
        String id = claimTaskOf(client, run).path("taskId").asText();
        spendReleases(run);
        postJson("/runs/" + run + "/cancel", "{}");
        Map<String, Object> before = row(id);
        assertThat(before).containsEntry("state", "CANCELLED");
        assertThat(client.reconcile(1, List.of()).status()).isEqualTo(200);
        assertThat(row(id)).isEqualTo(before);
        assertThat(countedFailures(run)).isZero();
    }
}
