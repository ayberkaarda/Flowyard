package dev.flowyard.worker.exec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import dev.flowyard.common.execution.AttemptFailures;
import dev.flowyard.common.execution.FailureKind;
import dev.flowyard.worker.handler.Handler;
import dev.flowyard.worker.handler.HandlerRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

/** A live worker never leaves a task RUNNING because recording an outcome or a log line failed. */
class OutcomeRecordingIT extends ExecutionIT {

    /** A store whose selected operations fail as if the database were unreachable. */
    static class FaultyStore extends TaskStore {
        boolean failLog;
        boolean failSucceed;
        boolean failMarkDead;

        FaultyStore() {
            super(JdbcClient.create(DATA_SOURCE), new TransactionTemplate(new DataSourceTransactionManager(DATA_SOURCE)));
        }

        private static RuntimeException down() {
            return new DataAccessResourceFailureException("database unreachable");
        }

        @Override
        public boolean log(ClaimedTask task, String level, String message) {
            if (failLog) {
                throw down();
            }
            return super.log(task, level, message);
        }

        @Override
        public boolean succeed(ClaimedTask task, String outputJson, List<FanOutPlanner.Plan> plans) {
            if (failSucceed) {
                throw down();
            }
            return super.succeed(task, outputJson, plans);
        }

        @Override
        public AttemptFailures.Outcome fail(ClaimedTask task, FailureKind kind, String error) {
            if (failMarkDead) {
                throw down();
            }
            return super.fail(task, kind, error);
        }
    }

    private final FaultyStore faulty = new FaultyStore();

    private ClaimedTask claim(UUID runId) {
        List<ClaimedTask> claimed = faulty.claim("faulty", 1000, Duration.ofSeconds(30)).stream()
                .filter(t -> t.runId().equals(runId)).toList();
        assertThat(claimed).hasSize(1);
        return claimed.getFirst();
    }

    private void run(ClaimedTask task, Handler handler) {
        TaskRunner runner = new TaskRunner(faulty, HandlerRegistry.of(Map.of("h", handler)), mapper, "faulty",
                LEASE, HEARTBEAT);
        runner.run(task, () -> false);
    }

    private Map<String, Object> row(ClaimedTask task) {
        return jdbc.queryForMap("SELECT state, lease_token, worker_id, error FROM task_instance WHERE id = ?",
                task.id());
    }

    @Test
    void failingLogWritesNeverFailTheTask() {
        UUID runId = createRun(List.of(Spec.of("a", "h", "{}")));
        ClaimedTask task = claim(runId);
        faulty.failLog = true;

        run(task, context -> {
            context.log().info("this line is dropped");
            return mapper.createObjectNode().put("ok", true);
        });

        assertThat(row(task).get("state")).isEqualTo("SUCCEEDED");
        assertThat(runState(runId)).isEqualTo("SUCCEEDED");
    }

    @Test
    void unrecordableSuccessReleasesTheLease() {
        UUID runId = createRun(List.of(Spec.of("a", "h", "{}")));
        ClaimedTask task = claim(runId);
        faulty.failSucceed = true;

        run(task, context -> null);

        assertThat(row(task)).containsEntry("state", "READY").containsEntry("lease_token", null)
                .containsEntry("worker_id", null);
    }

    /** Runs a last attempt that succeeds with {@code store} and checks that its task is handed back, not failed. */
    private void succeedsWithoutBeingRecorded(TaskStore store) {
        UUID runId = createRun(List.of(Spec.of("a", "h", "{}")));
        ClaimedTask task = claim(runId);

        new TaskRunner(store, HandlerRegistry.of(Map.of("h", context -> null)), mapper, "faulty", LEASE, HEARTBEAT)
                .run(task, () -> false);

        assertThat(jdbc.queryForMap("SELECT state, attempt, release_count, error FROM task_instance WHERE id = ?",
                task.id())).containsEntry("state", "READY").containsEntry("attempt", 0)
                .containsEntry("release_count", 1).containsEntry("error", null);
        assertThat(runState(runId)).isEqualTo("RUNNING");
    }

    @Test
    void aSuccessWhoseTransactionGetsNoConnectionReleasesTheLease() throws Exception {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(POSTGRES.getJdbcUrl());
        config.setUsername(POSTGRES.getUsername());
        config.setPassword(POSTGRES.getPassword());
        config.setMaximumPoolSize(1);
        config.setConnectionTimeout(250);
        AtomicInteger finishChecks = new AtomicInteger();
        try (HikariDataSource pool = new HikariDataSource(config); var taken = pool.getConnection()) {
            succeedsWithoutBeingRecorded(new TaskStore(JdbcClient.create(DATA_SOURCE),
                    new TransactionTemplate(new DataSourceTransactionManager(pool))) {
                @Override
                void finishRunAfterCompletion(UUID runId) {
                    finishChecks.incrementAndGet();
                }
            });
        }
        assertThat(finishChecks).as("statements that would wait for a connection again").hasValue(0);
    }

    @Test
    void aSuccessWhoseConnectionIsLostAtTheCommitReleasesTheLease() {
        TransactionTemplate cut = new TransactionTemplate(new DataSourceTransactionManager(DATA_SOURCE)) {
            @Override
            public <T> T execute(TransactionCallback<T> action) throws TransactionException {
                return super.execute(status -> {
                    T result = action.doInTransaction(status);
                    Integer backend = JdbcClient.create(DATA_SOURCE).sql("SELECT pg_backend_pid()")
                            .query(Integer.class).single();
                    Thread terminator = Thread.ofPlatform().start(() -> jdbc.queryForObject(
                            "SELECT pg_terminate_backend(?, 5000)", Boolean.class, backend));
                    try {
                        terminator.join();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return result;
                });
            }
        };
        succeedsWithoutBeingRecorded(new TaskStore(JdbcClient.create(DATA_SOURCE), cut));
    }

    @Test
    void unrecordableFailureReleasesTheLease() {
        UUID runId = createRun(List.of(Spec.of("a", "h", "{}")));
        ClaimedTask task = claim(runId);
        faulty.failMarkDead = true;

        run(task, context -> {
            throw new IllegalStateException("boom");
        });

        assertThat(row(task)).containsEntry("state", "READY").containsEntry("lease_token", null);
        assertThat(runState(runId)).isEqualTo("RUNNING");
    }

    @Test
    void stackOverflowInAHandlerIsAnOrdinaryFailure() {
        UUID runId = createRun(List.of(Spec.of("a", "h", "{}")));
        ClaimedTask task = claim(runId);

        run(task, context -> recurse(0));

        assertThat(row(task)).containsEntry("state", "DEAD").containsEntry("error", "StackOverflowError");
        assertThat(runState(runId)).isEqualTo("FAILED");
    }

    @Test
    void outOfMemoryInAHandlerCountsAsAFailedAttemptAndPropagates() {
        UUID runId = createRun(List.of(Spec.of("a", "h", "{}")), new Retry(2, 0, 0, 60_000));
        ClaimedTask task = claim(runId);

        assertThatThrownBy(() -> run(task, context -> {
            throw new OutOfMemoryError("simulated");
        })).isInstanceOf(OutOfMemoryError.class);

        // Counted, so a handler that always exhausts the heap ends in the dead-letter queue instead of looping.
        assertThat(row(task)).containsEntry("state", "READY").containsEntry("lease_token", null)
                .containsEntry("error", "OutOfMemoryError: simulated");
        assertThat(jdbc.queryForObject("SELECT attempt FROM task_instance WHERE id = ?", Integer.class, task.id()))
                .isEqualTo(1);
    }

    private static com.fasterxml.jackson.databind.JsonNode recurse(int depth) {
        return depth < 0 ? null : recurse(depth + 1);
    }
}
