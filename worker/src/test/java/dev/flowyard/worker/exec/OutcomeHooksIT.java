package dev.flowyard.worker.exec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.flowyard.common.execution.AttemptFailures.Outcome;
import dev.flowyard.common.execution.AttemptFailures.Result;
import dev.flowyard.common.execution.FailureKind;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** The two hooks of {@link TaskStore} that run inside the transaction of an outcome. */
class OutcomeHooksIT extends ExecutionIT {

    /** Notes every call, writes a task log line in it, and can fail the first calls. */
    private static final class HookedStore extends TaskStore {

        private final JdbcClient client = JdbcClient.create(DATA_SOURCE);
        final List<String> calls = new ArrayList<>();
        int transientFailures;
        boolean reject;

        HookedStore() {
            super(JdbcClient.create(DATA_SOURCE),
                    new TransactionTemplate(new DataSourceTransactionManager(DATA_SOURCE)));
        }

        @Override
        protected void completing(ClaimedTask task, int readied) {
            called(task, "completing " + task.taskKey() + " " + readied);
        }

        @Override
        protected void failing(ClaimedTask task, Outcome outcome) {
            called(task, "failing " + task.taskKey() + " " + outcome.result());
        }

        private void called(ClaimedTask task, String call) {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            calls.add(call);
            client.sql("INSERT INTO task_log (task_instance_id, attempt, level, message) VALUES (:id, 1, 'INFO', :m)")
                    .param("id", task.id()).param("m", call).update();
            if (transientFailures > 0) {
                transientFailures--;
                throw new CannotAcquireLockException("try again");
            }
            if (reject) {
                throw new IllegalStateException("rejected by the hook");
            }
        }
    }

    private final HookedStore hooked = new HookedStore();

    private ClaimedTask claim(UUID runId, String key) {
        return store.claim("hooks", 1000, LEASE).stream()
                .filter(t -> t.runId().equals(runId) && t.taskKey().equals(key)).findFirst().orElseThrow();
    }

    private List<String> lines(ClaimedTask task) {
        return jdbc.queryForList("SELECT message FROM task_log WHERE task_instance_id = ? ORDER BY id", String.class,
                task.id());
    }

    @Test
    void completingIsToldHowManyTasksBecameReady() {
        UUID runId = createRun(List.of(Spec.of("a", "h", "{}"), Spec.of("b", "h", "{}"),
                Spec.of("join", "h", "{}", "a", "b"), Spec.of("only-b", "h", "{}", "b")));
        List<ClaimedTask> roots = store.claim("hooks", 1000, LEASE).stream().filter(t -> t.runId().equals(runId))
                .toList();
        assertThat(roots).hasSize(2);
        for (ClaimedTask root : roots.stream().sorted(java.util.Comparator.comparing(ClaimedTask::taskKey)).toList()) {
            assertThat(hooked.succeed(root, null)).isTrue();
        }
        assertThat(hooked.succeed(claim(runId, "join"), null)).isTrue();

        // Only the parent that completes last readies the join.
        assertThat(hooked.calls).containsExactly("completing a 0", "completing b 2", "completing join 0");
        assertThat(lines(roots.getFirst())).hasSize(1);
    }

    @Test
    void aLostLeaseCallsNoHook() {
        UUID runId = createRun(List.of(Spec.of("a", "h", "{}")), new Retry(2, 0, 0, 3_600_000));
        ClaimedTask task = claim(runId, "a");
        assertThat(store.release(task)).isTrue();

        assertThat(hooked.succeed(task, null)).isFalse();
        assertThat(hooked.fail(task, FailureKind.HANDLER_ERROR, "boom").result()).isEqualTo(Result.LEASE_LOST);
        assertThat(hooked.calls).isEmpty();
    }

    @Test
    void failingIsToldTheAnswerOfTheRetryPolicy() {
        UUID runId = createRun(List.of(Spec.of("a", "h", "{}")), new Retry(2, 0, 0, 3_600_000));
        assertThat(hooked.fail(claim(runId, "a"), FailureKind.HANDLER_ERROR, "boom").result())
                .isEqualTo(Result.RETRY_SCHEDULED);
        assertThat(hooked.fail(claim(runId, "a"), FailureKind.HANDLER_ERROR, "boom").result()).isEqualTo(Result.DEAD);
        assertThat(hooked.calls).containsExactly("failing a RETRY_SCHEDULED", "failing a DEAD");
    }

    @Test
    void aRetriedTransactionCallsTheHookAgainAndKeepsOnlyTheLastWrite() {
        UUID runId = createRun(List.of(Spec.of("a", "h", "{}"), Spec.of("b", "h", "{}", "a")));
        ClaimedTask task = claim(runId, "a");
        hooked.transientFailures = 1;

        assertThat(hooked.succeed(task, null)).isTrue();

        assertThat(hooked.calls).containsExactly("completing a 1", "completing a 1");
        assertThat(lines(task)).containsExactly("completing a 1");
    }

    @Test
    void whatTheHookThrowsRollsTheOutcomeBack() {
        UUID runId = createRun(List.of(Spec.of("a", "h", "{}"), Spec.of("b", "h", "{}", "a")));
        ClaimedTask task = claim(runId, "a");
        hooked.reject = true;

        assertThatThrownBy(() -> hooked.succeed(task, null)).hasMessage("rejected by the hook");
        assertThatThrownBy(() -> hooked.fail(task, FailureKind.HANDLER_ERROR, "x")).hasMessage("rejected by the hook");

        assertThat(taskStates(runId)).containsEntry("a", "RUNNING").containsEntry("b", "PENDING");
        assertThat(lines(task)).isEmpty();
        assertThat(store.heartbeat(task, Duration.ofSeconds(30))).isTrue();
    }
}
