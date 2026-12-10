package dev.flowyard.worker.exec;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.flowyard.common.execution.ExecutionSql;
import dev.flowyard.worker.handler.Handler;
import dev.flowyard.worker.handler.HandlerRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Only real attempt failures spend the retry budget, and every attempt that does not end in SUCCEEDED goes through
 * the shared retry policy, so a task can neither loop forever nor be dead-lettered by events that are not failures.
 */
class AttemptAccountingIT extends ExecutionIT {

    private final TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(DATA_SOURCE));

    private Map<String, Object> row(UUID taskId) {
        return jdbc.queryForMap("SELECT state, attempt, lease_token, worker_id, error FROM task_instance WHERE id = ?",
                taskId);
    }

    private Map<String, Object> deadLetter(UUID taskId) {
        return jdbc.queryForMap("SELECT reason, last_error, attempts FROM dead_letter WHERE task_instance_id = ?",
                taskId);
    }

    private void awaitTaskState(UUID taskId, String state) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!state.equals(row(taskId).get("state"))) {
            assertThat(System.nanoTime()).as("task reaches %s", state).isLessThan(deadline);
            Thread.sleep(10);
        }
    }

    // ---- C3: an outcome that cannot be stored is a counted failure, not an endless release loop. ----

    @Test
    @Timeout(60)
    void outputThatCannotBeStoredIsACountedFailureAndEndsInTheDeadLetterQueue() throws Exception {
        Handler nul = context -> mapper.getNodeFactory().textNode("before\u0000after");
        UUID runId = createRun(List.of(Spec.of("nul", "nul", "{}")), new Retry(2, 0, 0, 60_000));
        startWorker("nul-output", settings(1, Duration.ofSeconds(5)), HandlerRegistry.of(Map.of(
                "nul", counting(nul))));

        assertThat(awaitRunFinished(runId, Duration.ofSeconds(15))).isEqualTo("FAILED");
        UUID id = taskId(runId, "nul");
        Thread.sleep(300);
        assertThat(executions.get(id).get()).as("executions").isEqualTo(2);
        assertThat(row(id)).containsEntry("state", "DEAD").containsEntry("attempt", 2);
        assertThat(deadLetter(id)).containsEntry("reason", "HANDLER_ERROR").containsEntry("attempts", 2);
        assertThat((String) deadLetter(id).get("last_error")).contains("output could not be stored");
    }

    @Test
    @Timeout(60)
    void aNonTransientErrorWhileStoringTheOutputIsACountedFailure() throws Exception {
        TaskStore rejecting = new TaskStore(JdbcClient.create(DATA_SOURCE), tx) {
            @Override
            public boolean succeed(ClaimedTask task, String outputJson, List<FanOutPlanner.Plan> plans) {
                throw new org.springframework.dao.DataIntegrityViolationException("value rejected by the database");
            }
        };
        UUID runId = createRun(List.of(Spec.of("r", "ok", "{}")), new Retry(2, 0, 0, 60_000));
        startWorker("rejected-output", settings(1, Duration.ofSeconds(5)), HEARTBEAT, HandlerRegistry.of(Map.of(
                "ok", counting(context -> mapper.createObjectNode().put("ok", true)))), rejecting);

        assertThat(awaitRunFinished(runId, Duration.ofSeconds(15))).isEqualTo("FAILED");
        UUID id = taskId(runId, "r");
        Thread.sleep(300);
        assertThat(executions.get(id).get()).isEqualTo(2);
        assertThat(deadLetter(id)).containsEntry("attempts", 2);
    }

    // ---- C9: shutdown releases and lost claim replies do not spend attempts. ----

    @Test
    @Timeout(60)
    void shutdownReleaseDoesNotMoveTheTaskCloserToTheDeadLetterQueue() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        AtomicBoolean failing = new AtomicBoolean(false);
        Handler handler = context -> {
            if (failing.get()) {
                throw new IllegalStateException("real failure");
            }
            started.countDown();
            Thread.sleep(20_000);
            return null;
        };
        UUID runId = createRun(List.of(Spec.of("once", "h", "{}")), new Retry(1, 0, 0, 60_000));
        UUID id = taskId(runId, "once");
        ClaimLoop first = startWorker("deploy-1", settings(1, Duration.ofMillis(200)),
                HandlerRegistry.of(Map.of("h", handler)));
        assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();

        first.stop();

        assertThat(row(id)).as("released, attempt budget untouched").containsEntry("state", "READY")
                .containsEntry("attempt", 0).containsEntry("lease_token", null);

        // The one real attempt the task is allowed still runs; its failure is attempt 1 of 1.
        failing.set(true);
        startWorker("deploy-2", settings(1, Duration.ofSeconds(5)), HandlerRegistry.of(Map.of("h", handler)));
        assertThat(awaitRunFinished(runId, Duration.ofSeconds(10))).isEqualTo("FAILED");
        assertThat(deadLetter(id)).containsEntry("attempts", 1);
        assertThat(row(id)).containsEntry("attempt", 1);
    }

    @Test
    @Timeout(60)
    void aClaimWhoseReplyIsLostIsHandedBackWithoutSpendingAnAttempt() throws Exception {
        AtomicBoolean loseNextReply = new AtomicBoolean(true);
        TaskStore lossy = new TaskStore(JdbcClient.create(DATA_SOURCE), tx) {
            @Override
            public List<ClaimedTask> claim(String workerId, int limit, Duration lease) {
                List<ClaimedTask> claimed = super.claim(workerId, limit, lease);
                if (!claimed.isEmpty() && loseNextReply.getAndSet(false)) {
                    // Committed in the database, but the reply never reached the worker.
                    throw new DataAccessResourceFailureException("connection reset while reading the claim");
                }
                return claimed;
            }
        };
        UUID runId = createRun(List.of(Spec.of("lost", "ok", "{}")), new Retry(1, 0, 0, 60_000));
        startWorker("lossy", settings(1, Duration.ofSeconds(5)), HEARTBEAT, HandlerRegistry.of(Map.of(
                "ok", counting(context -> null))), lossy);

        assertThat(awaitRunFinished(runId, Duration.ofSeconds(10))).isEqualTo("SUCCEEDED");
        UUID id = taskId(runId, "lost");
        assertThat(executions.get(id).get()).isEqualTo(1);
        assertThat(row(id)).containsEntry("attempt", 1).containsEntry("worker_id", "lossy");
    }

    // ---- C7: control characters in error and log text cannot forge log lines. ----

    @Test
    @Timeout(60)
    void controlCharactersInErrorsAndLogLinesAreNeutralised() throws Exception {
        Logger runnerLog = (Logger) LoggerFactory.getLogger(TaskRunner.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        runnerLog.addAppender(appender);
        try {
            Handler forging = context -> {
                context.log().info("line one\r\nINFO forged task log line");
                throw new IllegalStateException("boom\r\n2026-01-01 INFO forged worker log line\u0007\u0000");
            };
            UUID runId = createRun(List.of(Spec.of("forge", "forge", "{}")));
            startWorker("forger", settings(1, Duration.ofSeconds(5)), HandlerRegistry.of(Map.of("forge", forging)));
            assertThat(awaitRunFinished(runId, Duration.ofSeconds(10))).isEqualTo("FAILED");
            UUID id = taskId(runId, "forge");

            List<String> stored = new ArrayList<>(jdbc.queryForList(
                    "SELECT message FROM task_log WHERE task_instance_id = ?", String.class, id));
            stored.add((String) row(id).get("error"));
            stored.add((String) deadLetter(id).get("last_error"));
            assertThat(stored).anyMatch(s -> s.contains("forged task log line"))
                    .anyMatch(s -> s.contains("forged worker log line"))
                    .noneMatch(s -> s.matches("(?s).*[\\x00-\\x08\\x0a-\\x1f\\x7f].*"));
            assertThat(appender.list).extracting(ILoggingEvent::getFormattedMessage)
                    .anyMatch(s -> s.contains("forged worker log line"))
                    .noneMatch(s -> s.matches("(?s).*[\\x00-\\x08\\x0a-\\x1f\\x7f].*"));
        } finally {
            runnerLog.detachAppender(appender);
        }
    }

    // ---- C10: the first lease window starts at the claim; a slow start log cannot extend it. ----

    @Test
    @Timeout(60)
    void aSlowStartLogWriteDoesNotLetTheHandlerRunPastTheLease() throws Exception {
        Duration lease = Duration.ofMillis(1500);
        Duration heartbeat = Duration.ofMillis(300);
        CountDownLatch release = new CountDownLatch(1);
        long[] claimedAt = new long[1];
        TaskStore degraded = new TaskStore(JdbcClient.create(DATA_SOURCE), tx) {
            @Override
            public List<ClaimedTask> claim(String workerId, int limit, Duration l) {
                long before = System.nanoTime();
                List<ClaimedTask> claimed = super.claim(workerId, limit, l);
                if (!claimed.isEmpty() && claimedAt[0] == 0) {
                    claimedAt[0] = before;
                }
                return claimed;
            }

            @Override
            public List<ClaimedTask> claimFair(String workerId, int limit, Duration l, int slack, int maxTenants,
                    String startKey) {
                long before = System.nanoTime();
                List<ClaimedTask> claimed = super.claimFair(workerId, limit, l, slack, maxTenants, startKey);
                if (!claimed.isEmpty() && claimedAt[0] == 0) {
                    claimedAt[0] = before;
                }
                return claimed;
            }

            @Override
            public boolean log(ClaimedTask task, String level, String message) {
                // The database stalls: every write and renewal hangs far longer than the lease.
                await();
                return false;
            }

            @Override
            public boolean heartbeat(ClaimedTask task, Duration l) {
                await();
                return false;
            }

            private void await() {
                try {
                    release.await(3 * lease.toMillis(), TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        long[] lastAlive = new long[1];
        CountDownLatch ended = new CountDownLatch(1);
        Handler slow = context -> {
            try {
                long until = System.nanoTime() + Duration.ofSeconds(20).toNanos();
                while (System.nanoTime() < until) {
                    lastAlive[0] = System.nanoTime();
                    Thread.sleep(20);
                }
                return null;
            } finally {
                lastAlive[0] = System.nanoTime();
                ended.countDown();
            }
        };
        UUID runId = createRun(List.of(Spec.of("slow-start", "slow", "{}")), new Retry(3, 0, 0, 60_000));
        try {
            ClaimLoop loop = startWorker("stalled-db", settings(1, Duration.ofSeconds(5), lease), heartbeat,
                    HandlerRegistry.of(Map.of("slow", slow)), degraded);
            // Either the handler never starts, or it is stopped before the lease written by the claim expires.
            boolean finished = ended.await(4 * lease.toMillis(), TimeUnit.MILLISECONDS);
            assertThat(claimedAt[0]).isPositive();
            if (finished) {
                long aliveMillis = (lastAlive[0] - claimedAt[0]) / 1_000_000;
                assertThat(aliveMillis).as("handler alive after the claim (ms)").isLessThan(lease.toMillis());
            } else {
                assertThat(lastAlive[0]).as("handler never started").isZero();
            }
            loop.stop();
        } finally {
            release.countDown();
        }
    }

    // ---- N-2: a success that keeps failing to be recorded is released only a bounded number of times. ----

    @Test
    @Timeout(60)
    void aSuccessThatKeepsFailingTransientlyIsReleasedOnlyABoundedNumberOfTimes() throws Exception {
        UUID runId = createRun(List.of(Spec.of("stuck", "ok", "{}")), new Retry(1, 0, 0, 60_000));
        UUID id = taskId(runId, "stuck");
        // Every success write of this task loses a deadlock (40P01): transient, retried, never recorded.
        jdbc.execute("""
                CREATE OR REPLACE FUNCTION deadlock_success() RETURNS trigger AS $$
                BEGIN
                    IF NEW.id = '%s'::uuid AND NEW.state = 'SUCCEEDED' THEN
                        RAISE EXCEPTION 'simulated deadlock' USING ERRCODE = '40P01';
                    END IF;
                    RETURN NEW;
                END $$ LANGUAGE plpgsql""".formatted(id));
        jdbc.execute("CREATE TRIGGER deadlock_success BEFORE UPDATE ON task_instance FOR EACH ROW "
                + "EXECUTE FUNCTION deadlock_success()");
        try {
            startWorker("blipping", settings(1, Duration.ofSeconds(5)), HandlerRegistry.of(Map.of(
                    "ok", counting(context -> null))));
            assertThat(awaitRunFinished(runId, Duration.ofSeconds(30))).isEqualTo("FAILED");
            Thread.sleep(300);
            assertThat(executions.get(id).get()).as("executions").isBetween(2, 4);
            assertThat(deadLetter(id)).containsEntry("attempts", 1);
            assertThat((String) deadLetter(id).get("last_error")).contains("could not be recorded");
        } finally {
            jdbc.execute("DROP TRIGGER deadlock_success ON task_instance");
            jdbc.execute("DROP FUNCTION deadlock_success()");
        }
    }

    // ---- N-3: worker ids must be unique; a live lease under the same id is reported at startup. ----

    @Test
    @Timeout(30)
    void startupWarnsWhenLiveLeasesAlreadyExistUnderTheSameWorkerId() throws Exception {
        UUID runId = createRun(List.of(Spec.of("held", "echo", "{}")));
        jdbc.update("""
                UPDATE task_instance SET state = 'RUNNING', attempt = 1, worker_id = 'twin',
                    lease_token = gen_random_uuid(), lease_until = now() + interval '1 minute'
                WHERE run_id = ?""", runId);
        Logger loopLog = (Logger) LoggerFactory.getLogger(ClaimLoop.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        loopLog.addAppender(appender);
        try {
            startWorker("twin", settings(1, Duration.ofSeconds(5)), HandlerRegistry.of(Map.of()));
            assertThat(appender.list).extracting(ILoggingEvent::getFormattedMessage)
                    .anyMatch(m -> m.contains("worker id 'twin'") && m.contains("unique"));
        } finally {
            loopLog.detachAppender(appender);
        }
    }

    // ---- P1: the claim never takes more rows than requested, whatever plan the database picks. ----

    @Test
    @Timeout(60)
    void claimTakesAtMostTheLimitEvenUnderAForcedSemiJoinPlan() {
        List<Spec> specs = new ArrayList<>();
        for (int i = 0; i < 2000; i++) {
            specs.add(Spec.of("p" + i, "echo", "{}"));
        }
        createRun(specs);
        jdbc.execute("ANALYZE task_instance");
        Integer claimed = tx.execute(status -> {
            jdbc.execute("SET LOCAL enable_hashjoin = off");
            jdbc.execute("SET LOCAL enable_mergejoin = off");
            jdbc.execute("SET LOCAL enable_material = off");
            jdbc.execute("SET LOCAL enable_hashagg = off");
            jdbc.execute("SET LOCAL enable_sort = off");
            jdbc.execute("SET LOCAL enable_bitmapscan = off");
            int count = JdbcClient.create(DATA_SOURCE).sql(ExecutionSql.CLAIM)
                    .param("workerId", "planner")
                    .param("leaseMillis", 30_000)
                    .param("limit", 1)
                    .query().listOfRows().size();
            status.setRollbackOnly();
            return count;
        });
        assertThat(claimed).as("rows claimed with limit 1").isLessThanOrEqualTo(1);
    }
}
