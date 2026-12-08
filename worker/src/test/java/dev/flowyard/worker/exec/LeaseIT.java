package dev.flowyard.worker.exec;

import static org.assertj.core.api.Assertions.assertThat;

import dev.flowyard.common.execution.AttemptFailures;
import dev.flowyard.common.execution.FailureKind;
import dev.flowyard.common.execution.LeaseReaper;
import dev.flowyard.common.execution.LeaseReaper.Reaped;
import dev.flowyard.common.workflow.BuiltInHandlers;
import dev.flowyard.worker.handler.Handler;
import dev.flowyard.worker.handler.HandlerRegistry;
import dev.flowyard.worker.handler.builtin.EchoHandler;
import dev.flowyard.worker.handler.builtin.SleepHandler;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Heartbeats, the lease reaper and fencing of a worker that lost its lease. */
class LeaseIT extends ExecutionIT {

    private final LeaseReaper reaper = new LeaseReaper(JdbcClient.create(DATA_SOURCE),
            new TransactionTemplate(new DataSourceTransactionManager(DATA_SOURCE)),
            new AttemptFailures(JdbcClient.create(DATA_SOURCE), new Random(3)), 100, 10);

    private ClaimedTask claimOwn(UUID runId, String workerId, Duration lease) {
        List<ClaimedTask> claimed = store.claim(workerId, 1000, lease).stream()
                .filter(t -> t.runId().equals(runId)).toList();
        assertThat(claimed).hasSize(1);
        return claimed.getFirst();
    }

    private Map<String, Object> row(UUID taskId) {
        return jdbc.queryForMap(
                "SELECT state, attempt, worker_id, lease_token, error, output::text AS output FROM task_instance "
                        + "WHERE id = ?", taskId);
    }

    @Test
    @Timeout(30)
    void reaperReclaimsAnExpiredLeaseAndTheStaleWorkersLateWritesAreRejected() throws Exception {
        UUID runId = createRun(List.of(Spec.of("a", "echo", "{\"v\": 1}"), Spec.of("b", "echo", "{}", "a")),
                new Retry(3, 0, 0, 60_000));
        // The stale worker claims and then never heartbeats (as if it had been paused or killed).
        ClaimedTask stale = claimOwn(runId, "stale", Duration.ofMillis(300));
        assertThat(store.log(stale, "INFO", "stale line while holding the lease")).isTrue();
        Thread.sleep(500);

        Reaped reaped = reaper.reap();
        assertThat(reaped.retried()).isGreaterThanOrEqualTo(1);
        assertThat(row(stale.id())).containsEntry("state", "READY").containsEntry("attempt", 1)
                .containsEntry("worker_id", null).containsEntry("lease_token", null);
        assertThat((String) row(stale.id()).get("error")).isEqualTo("lease expired on worker stale during attempt 1");

        // Another worker picks it up and finishes the run.
        startWorker("fresh", settings(2, Duration.ofSeconds(5)), HandlerRegistry.of(Map.of(
                BuiltInHandlers.ECHO, counting(new EchoHandler()))));
        assertThat(awaitRunFinished(runId, Duration.ofSeconds(10))).isEqualTo("SUCCEEDED");
        assertThat(row(stale.id())).containsEntry("state", "SUCCEEDED").containsEntry("attempt", 2)
                .containsEntry("worker_id", "fresh").containsEntry("output", "{\"v\": 1}");

        // The stale worker comes back: every write it tries is rejected.
        assertThat(store.heartbeat(stale, Duration.ofSeconds(30))).isFalse();
        assertThat(store.log(stale, "INFO", "late line from the stale worker")).isFalse();
        assertThat(store.succeed(stale, "{\"stale\": true}")).isFalse();
        assertThat(store.fail(stale, FailureKind.HANDLER_ERROR, "late failure").result())
                .isEqualTo(AttemptFailures.Result.LEASE_LOST);
        assertThat(store.release(stale)).isFalse();
        assertThat(row(stale.id())).containsEntry("state", "SUCCEEDED").containsEntry("output", "{\"v\": 1}");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM task_log WHERE task_instance_id = ? AND message LIKE "
                + "'late line%'", Integer.class, stale.id())).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM task_log WHERE task_instance_id = ? AND message LIKE "
                + "'stale line%' AND attempt = 1", Integer.class, stale.id())).isEqualTo(1);
    }

    @Test
    @Timeout(30)
    void aHeartbeatThatWinsTheRaceKeepsTheTask() throws Exception {
        UUID runId = createRun(List.of(Spec.of("a", "echo", "{}")), new Retry(3, 0, 0, 60_000));
        ClaimedTask task = claimOwn(runId, "late-but-alive", Duration.ofMillis(200));
        Thread.sleep(400);
        // Expired but not reaped yet: the holder renews in time, and the reaper re-checks under lock.
        assertThat(store.heartbeat(task, Duration.ofSeconds(30))).isTrue();

        reaper.reap();

        assertThat(row(task.id())).containsEntry("state", "RUNNING").containsEntry("lease_token", task.leaseToken());
        assertThat(store.succeed(task, null)).isTrue();
    }

    @Test
    @Timeout(30)
    void heartbeatsKeepATaskLongerThanTheLeaseFromBeingReclaimed() throws Exception {
        UUID runId = createRun(List.of(Spec.of("long", "sleep", "{\"millis\": 2500}")), new Retry(3, 0, 0, 60_000));
        startWorker("steady", settings(1, Duration.ofSeconds(5), Duration.ofMillis(800)), Duration.ofMillis(200),
                HandlerRegistry.of(Map.of(BuiltInHandlers.SLEEP, counting(new SleepHandler()))));

        AtomicInteger reclaimed = new AtomicInteger();
        AtomicBoolean done = new AtomicBoolean();
        Thread reaping = Thread.ofVirtual().start(() -> {
            while (!done.get()) {
                reclaimed.addAndGet(reaper.reap().total());
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    return;
                }
            }
        });
        try {
            assertThat(awaitRunFinished(runId, Duration.ofSeconds(15))).isEqualTo("SUCCEEDED");
        } finally {
            done.set(true);
            reaping.join();
        }
        UUID id = taskId(runId, "long");
        assertThat(reclaimed.get()).isZero();
        assertThat(executions.get(id).get()).isEqualTo(1);
        assertThat(row(id)).containsEntry("attempt", 1).containsEntry("worker_id", "steady");
    }

    @Test
    @Timeout(30)
    void losingTheLeaseInterruptsTheHandlerAndDiscardsItsResult() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        Handler blocking = context -> {
            started.countDown();
            try {
                Thread.sleep(20_000);
                return null;
            } catch (InterruptedException e) {
                interrupted.countDown();
                context.log().info("line written after the lease was lost");
                throw e;
            }
        };
        UUID runId = createRun(List.of(Spec.of("victim", "block", "{}")), new Retry(3, 0, 0, 60_000));
        startWorker("loser", settings(1, Duration.ofSeconds(5), Duration.ofSeconds(2)), Duration.ofMillis(100),
                HandlerRegistry.of(Map.of("block", blocking)));
        assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
        UUID id = taskId(runId, "victim");

        // Someone else now owns the task (as after a reclaim and a new claim).
        UUID thief = UUID.randomUUID();
        jdbc.update("UPDATE task_instance SET lease_token = ?, worker_id = 'thief' WHERE id = ?", thief, id);

        assertThat(interrupted.await(5, TimeUnit.SECONDS)).as("handler interrupted after a failed heartbeat")
                .isTrue();
        Thread.sleep(300);
        assertThat(row(id)).containsEntry("state", "RUNNING").containsEntry("lease_token", thief)
                .containsEntry("worker_id", "thief").containsEntry("attempt", 1).containsEntry("error", null);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM task_log WHERE task_instance_id = ? AND message LIKE "
                + "'line written after%'", Integer.class, id)).isZero();
    }

    @Test
    @Timeout(30)
    void aHeartbeatThatNeverReturnsStillGivesTheLeaseUpBeforeItExpires() throws Exception {
        // Simulates a half-open connection: the renewal call blocks far longer than the lease.
        CountDownLatch release = new CountDownLatch(1);
        TaskStore hanging = new TaskStore(JdbcClient.create(DATA_SOURCE),
                new TransactionTemplate(new DataSourceTransactionManager(DATA_SOURCE))) {
            @Override
            public boolean heartbeat(ClaimedTask task, Duration lease) {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return false;
            }
        };
        CountDownLatch started = new CountDownLatch(1);
        long[] startedAt = new long[1];
        long[] interruptedAt = new long[1];
        CountDownLatch interrupted = new CountDownLatch(1);
        Handler blocking = context -> {
            startedAt[0] = System.nanoTime();
            started.countDown();
            try {
                Thread.sleep(20_000);
                return null;
            } catch (InterruptedException e) {
                interruptedAt[0] = System.nanoTime();
                interrupted.countDown();
                throw e;
            }
        };
        Duration lease = Duration.ofMillis(1500);
        Duration heartbeat = Duration.ofMillis(300);
        UUID runId = createRun(List.of(Spec.of("hung", "block", "{}")), new Retry(3, 0, 0, 60_000));
        try {
            startWorker("hung-db", settings(1, Duration.ofSeconds(5), lease), heartbeat,
                    HandlerRegistry.of(Map.of("block", blocking)), hanging);
            assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();

            assertThat(interrupted.await(5, TimeUnit.SECONDS)).as("handler interrupted despite the hung heartbeat")
                    .isTrue();
            long heldMillis = (interruptedAt[0] - startedAt[0]) / 1_000_000;
            // Given up after lease - heartbeat without a renewal, i.e. before the lease written by the claim expires.
            assertThat(heldMillis).isGreaterThanOrEqualTo(lease.minus(heartbeat).toMillis() - 100)
                    .isLessThan(lease.toMillis());
            assertThat(jdbc.queryForObject("SELECT lease_until > now() FROM task_instance WHERE run_id = ?",
                    Boolean.class, runId)).as("the stored lease has not expired yet").isTrue();
        } finally {
            release.countDown();
        }
    }

    @Test
    @Timeout(30)
    void aHandlerThatIgnoresInterruptsKeepsItsSlotUntilItReturns() throws Exception {
        AtomicBoolean stubbornDone = new AtomicBoolean();
        Handler stubborn = context -> {
            long until = System.nanoTime() + Duration.ofMillis(2500).toNanos();
            while (System.nanoTime() < until) {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException ignored) {
                    // Deliberately ignores the interrupt.
                }
            }
            stubbornDone.set(true);
            return null;
        };
        AtomicBoolean nextSawStubbornDone = new AtomicBoolean();
        Handler next = context -> {
            nextSawStubbornDone.set(stubbornDone.get());
            return null;
        };
        UUID first = createRun(List.of(Spec.of("stubborn", "stubborn", "{}")), new Retry(1, 0, 0, 200));
        startWorker("one-slot", settings(1, Duration.ofSeconds(5)), HandlerRegistry.of(Map.of(
                "stubborn", stubborn, "next", next)));
        assertThat(awaitRunFinished(first, Duration.ofSeconds(10))).isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("SELECT reason FROM dead_letter d JOIN task_instance t "
                + "ON t.id = d.task_instance_id WHERE t.run_id = ?", String.class, first)).isEqualTo("ATTEMPT_TIMEOUT");
        assertThat(stubbornDone.get()).as("timed out while the handler still runs").isFalse();

        UUID second = createRun(List.of(Spec.of("next", "next", "{}")));
        assertThat(awaitRunFinished(second, Duration.ofSeconds(10))).isEqualTo("SUCCEEDED");
        assertThat(nextSawStubbornDone.get()).as("the only slot was free again only after the zombie returned")
                .isTrue();
    }

    @Test
    @Timeout(30)
    void oneTaskThatCannotBeReapedDoesNotBlockTheOthers() throws Exception {
        UUID runId = createRun(List.of(Spec.of("poison", "echo", "{}"), Spec.of("fine", "echo", "{}")),
                new Retry(3, 0, 0, 60_000));
        UUID poison = taskId(runId, "poison");
        UUID fine = taskId(runId, "fine");
        jdbc.update("""
                UPDATE task_instance SET state = 'RUNNING', attempt = 1, worker_id = 'gone',
                    lease_token = gen_random_uuid(),
                    lease_until = now() - CASE WHEN task_key = 'poison' THEN interval '1 hour' ELSE interval '1 second' END
                WHERE run_id = ?""", runId);
        jdbc.execute("""
                CREATE OR REPLACE FUNCTION reject_poison() RETURNS trigger AS $$
                BEGIN
                    IF NEW.id = '%s'::uuid AND NEW.state <> 'RUNNING' THEN
                        RAISE EXCEPTION 'poison row';
                    END IF;
                    RETURN NEW;
                END $$ LANGUAGE plpgsql""".formatted(poison));
        jdbc.execute("CREATE TRIGGER reject_poison BEFORE UPDATE ON task_instance FOR EACH ROW "
                + "EXECUTE FUNCTION reject_poison()");
        try {
            Reaped reaped = reaper.reap();
            assertThat(reaped.failed()).isGreaterThanOrEqualTo(1);
            assertThat(row(poison)).containsEntry("state", "RUNNING");
            assertThat(row(fine)).containsEntry("state", "READY");
        } finally {
            jdbc.execute("DROP TRIGGER reject_poison ON task_instance");
            jdbc.execute("DROP FUNCTION reject_poison()");
        }
    }
}
