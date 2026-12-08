package dev.flowyard.worker.exec;

import static org.assertj.core.api.Assertions.assertThat;

import dev.flowyard.common.execution.AttemptFailures;
import dev.flowyard.common.execution.FailureKind;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Store-level checks of claim, fencing and promotion, driven step by step without claim loops. */
class FencedCompletionIT extends ExecutionIT {

    /** Claims READY tasks until those of {@code runId} are found (other test runs may share the table). */
    private List<ClaimedTask> claimOwn(UUID runId, int expected) {
        List<ClaimedTask> claimed = store.claim("tester", 1000, LEASE).stream()
                .filter(t -> t.runId().equals(runId))
                .sorted(Comparator.comparing(ClaimedTask::taskKey))
                .toList();
        assertThat(claimed).hasSize(expected);
        return claimed;
    }

    private static ClaimedTask withToken(ClaimedTask task, UUID token) {
        return new ClaimedTask(task.id(), task.runId(), task.taskKey(), task.handler(), task.attempt(),
                task.maxAttempts(), token, task.idempotencyKey(), task.input(), task.params(), task.timeoutMillis(),
                task.releases(), task.queueWaitMillis(), task.traceParent(), task.fanOut(), task.fanIn());
    }

    @Test
    void claimSetsLeaseWorkerAndFirstAttempt() {
        UUID runId = createRun(List.of(Spec.of("a", "echo", "{\"x\": 1}")));

        ClaimedTask task = claimOwn(runId, 1).getFirst();

        assertThat(task.attempt()).isEqualTo(1);
        assertThat(task.leaseToken()).isNotNull();
        assertThat(task.input()).isEqualTo("{\"x\": 1}");
        assertThat(task.params()).isEqualTo("{}");
        assertThat(task.idempotencyKey()).isEqualTo(runId + ":a");
        Map<String, Object> row = jdbc.queryForMap("""
                SELECT state, worker_id, lease_token, lease_until > now() + interval '25 seconds' AS leased
                FROM task_instance WHERE id = ?""", task.id());
        assertThat(row).containsEntry("state", "RUNNING").containsEntry("worker_id", "tester")
                .containsEntry("lease_token", task.leaseToken()).containsEntry("leased", true);
        assertThat(store.claim("tester", 1000, LEASE)).noneMatch(t -> t.runId().equals(runId));
    }

    @Test
    void completionWithWrongLeaseTokenUpdatesNothing() {
        UUID runId = createRun(List.of(Spec.of("a", "echo", "{}"), Spec.of("b", "echo", "{}", "a")));
        ClaimedTask task = claimOwn(runId, 1).getFirst();
        ClaimedTask zombie = withToken(task, UUID.randomUUID());

        assertThat(store.succeed(zombie, "{\"stale\": true}")).isFalse();
        assertThat(store.fail(zombie, FailureKind.HANDLER_ERROR, "stale failure").result())
                .isEqualTo(AttemptFailures.Result.LEASE_LOST);
        assertThat(store.heartbeat(zombie, LEASE)).isFalse();
        assertThat(store.log(zombie, "INFO", "stale line")).isFalse();
        assertThat(store.release(zombie)).isFalse();

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT state, output, error, lease_token FROM task_instance WHERE id = ?", task.id());
        assertThat(row.get("state")).isEqualTo("RUNNING");
        assertThat(row.get("output")).isNull();
        assertThat(row.get("error")).isNull();
        assertThat(row.get("lease_token")).isEqualTo(task.leaseToken());
        assertThat(taskStates(runId)).containsEntry("b", "PENDING");
        assertThat(runState(runId)).isEqualTo("RUNNING");

        // The real lease holder still completes, exactly once.
        assertThat(store.succeed(task, "{\"ok\": true}")).isTrue();
        assertThat(store.succeed(task, "{\"again\": true}")).isFalse();
        assertThat(jdbc.queryForObject("SELECT output::text FROM task_instance WHERE id = ?", String.class,
                task.id())).isEqualTo("{\"ok\": true}");
        assertThat(taskStates(runId)).containsEntry("b", "READY");
    }

    @Test
    void childIsPromotedOnlyWhenAllParentsSucceeded() {
        UUID runId = createRun(List.of(
                Spec.of("p1", "echo", "{}"),
                Spec.of("p2", "echo", "{}"),
                Spec.of("p3", "echo", "{}"),
                Spec.of("child", "echo", "{}", "p1", "p2", "p3")));
        List<ClaimedTask> parents = claimOwn(runId, 3);

        assertThat(store.succeed(parents.get(0), null)).isTrue();
        assertThat(taskStates(runId)).containsEntry("child", "PENDING");
        assertThat(store.succeed(parents.get(1), null)).isTrue();
        assertThat(taskStates(runId)).containsEntry("child", "PENDING");
        assertThat(store.claim("tester", 1000, LEASE)).noneMatch(t -> t.runId().equals(runId));

        assertThat(store.succeed(parents.get(2), null)).isTrue();
        assertThat(taskStates(runId)).containsEntry("child", "READY");
        assertThat(runState(runId)).isEqualTo("RUNNING");

        ClaimedTask child = claimOwn(runId, 1).getFirst();
        assertThat(child.taskKey()).isEqualTo("child");
        assertThat(store.succeed(child, null)).isTrue();
        assertThat(runState(runId)).isEqualTo("SUCCEEDED");
    }

    @Test
    void childOfAFailedParentIsNeverPromoted() {
        UUID runId = createRun(List.of(
                Spec.of("ok", "echo", "{}"),
                Spec.of("bad", "echo", "{}"),
                Spec.of("child", "echo", "{}", "ok", "bad"),
                Spec.of("grandchild", "echo", "{}", "child")));
        List<ClaimedTask> parents = claimOwn(runId, 2);

        assertThat(store.fail(parents.get(0), FailureKind.HANDLER_ERROR, "boom").result()) // "bad" sorts first
                .isEqualTo(AttemptFailures.Result.DEAD);
        assertThat(store.succeed(parents.get(1), null)).isTrue();

        assertThat(taskStates(runId)).containsEntry("bad", "DEAD").containsEntry("ok", "SUCCEEDED")
                .containsEntry("child", "UPSTREAM_FAILED").containsEntry("grandchild", "UPSTREAM_FAILED");
        assertThat(runState(runId)).isEqualTo("FAILED");
    }

    @Test
    void concurrentCompletionOfSiblingParentsPromotesTheSharedChild() throws Exception {
        for (int round = 0; round < 20; round++) {
            UUID runId = createRun(List.of(
                    Spec.of("l", "echo", "{}"), Spec.of("r", "echo", "{}"), Spec.of("join", "echo", "{}", "l", "r")));
            List<ClaimedTask> parents = claimOwn(runId, 2);
            Thread left = Thread.ofVirtual().start(() -> store.succeed(parents.get(0), null));
            Thread right = Thread.ofVirtual().start(() -> store.succeed(parents.get(1), null));
            left.join();
            right.join();
            assertThat(taskStates(runId)).as("round %d", round).containsEntry("join", "READY");
            claimOwn(runId, 1);
        }
    }
}
