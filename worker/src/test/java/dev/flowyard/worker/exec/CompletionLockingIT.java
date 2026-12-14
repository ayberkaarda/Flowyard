package dev.flowyard.worker.exec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.flowyard.common.execution.AttemptFailures;
import dev.flowyard.common.execution.DeadLetters;
import dev.flowyard.common.execution.ExecutionSql;
import dev.flowyard.common.execution.FailureKind;
import dev.flowyard.common.execution.IsolationGuard;
import dev.flowyard.common.execution.LeaseReaper;
import dev.flowyard.common.execution.RunCancellation;
import dev.flowyard.common.execution.RunSweep;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Completion without the run lock (ADR 0004): deterministic interleavings driven with transactions held open before
 * their commit, stress races, and a randomized mix of every writer. The safety sweep only runs where a test calls
 * it, so a lost promotion or a run that is never finished shows up.
 */
class CompletionLockingIT extends ExecutionIT {

    private static final Duration WAIT = Duration.ofSeconds(15);
    private static final Retry TWO_ATTEMPTS = new Retry(2, 0, 0, 3_600_000);

    private final JdbcClient client = JdbcClient.create(DATA_SOURCE);
    private final PlatformTransactionManager txManager = new DataSourceTransactionManager(DATA_SOURCE);
    private final TransactionTemplate plainTx = new TransactionTemplate(txManager);
    private final GatedTx gatedTx = new GatedTx(txManager);
    /** A store whose next transaction stops before its commit until the gate is opened. */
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

    // ---- 1. Sibling parents. ----

    @Test
    void siblingParentWaitsForTheUncommittedOtherParentAndPromotesTheChildOnce() throws Exception {
        UUID runId = createRun(List.of(Spec.of("l", "echo", "{}"), Spec.of("r", "echo", "{}"),
                Spec.of("join", "echo", "{}", "l", "r")));
        List<ClaimedTask> parents = claimOwn(runId, 2);
        try (Events events = new Events()) {
            Gate gate = gatedTx.arm();
            Future<Boolean> left = async(() -> gatedStore.succeed(parents.get(0), null));
            gate.awaitReached();

            Future<Boolean> right = async(() -> store.succeed(parents.get(1), null));
            awaitLockWaiters(1);
            assertThat(right.isDone()).as("second parent waits on the child row").isFalse();
            assertThat(taskStates(runId)).containsEntry("join", "PENDING");

            gate.open();
            assertThat(left.get(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
            assertThat(right.get(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
            assertThat(taskStates(runId)).containsEntry("join", "READY");
            assertThat(events.taskTransitions(runId, "join", "READY")).isEqualTo(1);
        }
        assertThat(claimOwn(runId, 1).getFirst().taskKey()).isEqualTo("join");
    }

    @Test
    void fiftyParentsCompletingConcurrentlyPromoteTheirChildExactlyOnce() throws Exception {
        for (int round = 0; round < 10; round++) {
            List<Spec> specs = new ArrayList<>();
            List<String> keys = new ArrayList<>();
            for (int i = 0; i < 50; i++) {
                specs.add(Spec.of("p" + i, "echo", "{}"));
                keys.add("p" + i);
            }
            specs.add(Spec.of("child", "echo", "{}", keys.toArray(String[]::new)));
            UUID runId = createRun(specs);
            List<ClaimedTask> parents = claimOwn(runId, 50);
            try (Events events = new Events()) {
                List<Future<Boolean>> done = new ArrayList<>();
                CountDownLatch start = new CountDownLatch(1);
                for (ClaimedTask parent : parents) {
                    done.add(async(() -> {
                        start.await();
                        return store.succeed(parent, null);
                    }));
                }
                start.countDown();
                for (Future<Boolean> f : done) {
                    assertThat(f.get(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
                }
                assertThat(taskStates(runId)).as("round %d", round).containsEntry("child", "READY");
                assertThat(events.taskTransitions(runId, "child", "READY")).as("round %d", round).isEqualTo(1);
            }
            ClaimedTask child = claimOwn(runId, 1).getFirst();
            assertThat(store.succeed(child, null)).isTrue();
            assertThat(runState(runId)).isEqualTo("SUCCEEDED");
        }
    }

    // ---- 2. Two last finishers. ----

    @Test
    void lastTwoFinishersCompleteTheRunOnceAfterTheLaterCommit() throws Exception {
        UUID runId = createRun(List.of(Spec.of("a", "echo", "{}"), Spec.of("b", "echo", "{}")));
        List<ClaimedTask> tasks = claimOwn(runId, 2);
        try (Events events = new Events()) {
            Gate gate = gatedTx.arm();
            Future<Boolean> a = async(() -> gatedStore.succeed(tasks.get(0), null));
            gate.awaitReached();

            // b does not wait for a, and its finish check still sees a RUNNING.
            assertThat(async(() -> store.succeed(tasks.get(1), null)).get(WAIT.toSeconds(), TimeUnit.SECONDS))
                    .isTrue();
            assertThat(runState(runId)).isEqualTo("RUNNING");

            gate.open();
            assertThat(a.get(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
            assertThat(runState(runId)).isEqualTo("SUCCEEDED");
            assertThat(events.runTransitions(runId, "SUCCEEDED")).isEqualTo(1);
        }
        assertThat(jdbc.queryForObject("SELECT finished_at IS NOT NULL FROM run WHERE id = ?", Boolean.class, runId))
                .isTrue();
    }

    @Test
    void sixtyFourLeavesCompletingConcurrentlyFinishTheRunOnce() throws Exception {
        for (int round = 0; round < 5; round++) {
            List<Spec> specs = new ArrayList<>();
            for (int i = 0; i < 64; i++) {
                specs.add(Spec.of("leaf" + i, "echo", "{}"));
            }
            UUID runId = createRun(specs);
            List<ClaimedTask> leaves = claimOwn(runId, 64);
            try (Events events = new Events()) {
                CountDownLatch start = new CountDownLatch(1);
                List<Future<Boolean>> done = new ArrayList<>();
                for (ClaimedTask leaf : leaves) {
                    done.add(async(() -> {
                        start.await();
                        return store.succeed(leaf, null);
                    }));
                }
                start.countDown();
                for (Future<Boolean> f : done) {
                    assertThat(f.get(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
                }
                assertThat(runState(runId)).as("round %d", round).isEqualTo("SUCCEEDED");
                assertThat(events.runTransitions(runId, "SUCCEEDED")).as("round %d", round).isEqualTo(1);
            }
        }
    }

    // ---- 3. Independence. ----

    @Test
    void completionDoesNotWaitForAnUnrelatedUncommittedCompletionOrALockedRunRow() throws Exception {
        // a and c have a child each, b none: no two of them share a row.
        UUID runId = createRun(List.of(Spec.of("a", "echo", "{}"), Spec.of("b", "echo", "{}"),
                Spec.of("c", "echo", "{}"), Spec.of("x", "echo", "{}", "a"), Spec.of("y", "echo", "{}", "c")));
        List<ClaimedTask> tasks = claimOwn(runId, 3);

        Gate gate = gatedTx.arm();
        Future<Boolean> a = async(() -> gatedStore.succeed(tasks.get(0), null));
        gate.awaitReached();
        assertThat(async(() -> store.succeed(tasks.get(2), null)).get(5, TimeUnit.SECONDS)).isTrue();
        gate.open();
        assertThat(a.get(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();

        try (Connection holder = lockRunRow(runId)) {
            assertThat(async(() -> store.succeed(tasks.get(1), null)).get(5, TimeUnit.SECONDS)).isTrue();
            holder.rollback();
        }
        assertThat(taskStates(runId)).containsEntry("b", "SUCCEEDED").containsEntry("x", "READY")
                .containsEntry("y", "READY");
    }

    // ---- 4. Retry path without the run lock; the last attempt takes it. ----

    @Test
    void retryDoesNotWaitOnALockedRunRowButTheLastAttemptDoes() throws Exception {
        UUID runId = createRun(List.of(Spec.of("a", "echo", "{}"), Spec.of("b", "echo", "{}", "a")), TWO_ATTEMPTS);
        ClaimedTask first = claimOwn(runId, 1).getFirst();
        try (Connection holder = lockRunRow(runId)) {
            AttemptFailures.Outcome retry = async(() -> store.fail(first, FailureKind.HANDLER_ERROR, "boom"))
                    .get(5, TimeUnit.SECONDS);
            assertThat(retry.result()).isEqualTo(AttemptFailures.Result.RETRY_SCHEDULED);

            ClaimedTask second = claimOwn(runId, 1).getFirst();
            assertThat(second.attempt()).isEqualTo(2);
            Future<AttemptFailures.Outcome> last = async(() -> store.fail(second, FailureKind.HANDLER_ERROR, "boom"));
            awaitLockWaiters(1);
            assertThat(last.isDone()).as("last attempt waits for the run row").isFalse();
            holder.rollback();
            assertThat(last.get(WAIT.toSeconds(), TimeUnit.SECONDS).result()).isEqualTo(AttemptFailures.Result.DEAD);
        }
        assertThat(taskStates(runId)).containsEntry("a", "DEAD").containsEntry("b", "UPSTREAM_FAILED");
        assertThat(runState(runId)).isEqualTo("FAILED");
    }

    // ---- 5. Cancel vs completion. ----

    @Test
    void cancelWaitingForAnUncommittedCompletionCancelsThePromotedChild() throws Exception {
        UUID runId = createRun(List.of(Spec.of("a", "echo", "{}"), Spec.of("b", "echo", "{}", "a")));
        ClaimedTask a = claimOwn(runId, 1).getFirst();
        Gate gate = gatedTx.arm();
        Future<Boolean> completion = async(() -> gatedStore.succeed(a, null));
        gate.awaitReached();

        Future<RunCancellation.Result> cancel = async(() -> plainTx.execute(s -> cancellation.cancel(runId)));
        awaitLockWaiters(1);
        gate.open();

        assertThat(completion.get(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
        RunCancellation.Result result = cancel.get(WAIT.toSeconds(), TimeUnit.SECONDS);
        assertThat(result.status()).isEqualTo(RunCancellation.Status.CANCELLED);
        assertThat(taskStates(runId)).containsEntry("a", "SUCCEEDED").containsEntry("b", "CANCELLED");
        assertThat(runState(runId)).isEqualTo("CANCELLED");
        assertCancelledRunsHoldInvariants(List.of(runId));
    }

    @Test
    void completionWaitingForAnUncommittedCancelLosesItsLease() throws Exception {
        UUID runId = createRun(List.of(Spec.of("a", "echo", "{}"), Spec.of("b", "echo", "{}", "a")));
        ClaimedTask a = claimOwn(runId, 1).getFirst();
        Gate gate = gatedTx.arm();
        Future<RunCancellation.Result> cancel = async(() -> gatedTx.execute(s -> cancellation.cancel(runId)));
        gate.awaitReached();

        Future<Boolean> completion = async(() -> store.succeed(a, null));
        awaitLockWaiters(1);
        gate.open();

        assertThat(cancel.get(WAIT.toSeconds(), TimeUnit.SECONDS).status())
                .isEqualTo(RunCancellation.Status.CANCELLED);
        assertThat(completion.get(WAIT.toSeconds(), TimeUnit.SECONDS)).isFalse();
        assertThat(taskStates(runId)).containsEntry("a", "CANCELLED").containsEntry("b", "CANCELLED");
        assertThat(runState(runId)).isEqualTo("CANCELLED");
    }

    @Test
    void cancelRacingCompletionsLeavesNoUnfinishedTaskAndNoDeadlock() throws Exception {
        Random random = new Random(7);
        List<UUID> cancelled = new ArrayList<>();
        for (int round = 0; round < 20; round++) {
            List<Spec> specs = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                specs.add(Spec.of("r" + i, "echo", "{}"));
            }
            for (int i = 0; i < 6; i++) {
                specs.add(Spec.of("c" + i, "echo", "{}", "r" + (2 * i), "r" + (2 * i + 1)));
            }
            UUID runId = createRun(specs);
            cancelled.add(runId);
            List<ClaimedTask> roots = claimOwn(runId, 12);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Boolean>> done = new ArrayList<>();
            for (ClaimedTask root : roots) {
                done.add(async(() -> {
                    start.await();
                    return store.succeed(root, null);
                }));
            }
            int delay = random.nextInt(5);
            Future<RunCancellation.Result> cancel = async(() -> {
                start.await();
                Thread.sleep(delay);
                return plainTx.execute(s -> cancellation.cancel(runId));
            });
            start.countDown();
            for (Future<Boolean> f : done) {
                f.get(WAIT.toSeconds(), TimeUnit.SECONDS);
            }
            assertThat(cancel.get(WAIT.toSeconds(), TimeUnit.SECONDS).status())
                    .isEqualTo(RunCancellation.Status.CANCELLED);
            assertThat(runState(runId)).isEqualTo("CANCELLED");
            assertThat(taskStates(runId).values()).as("round %d", round).doesNotContain("PENDING", "READY", "RUNNING");
        }
        assertCancelledRunsHoldInvariants(cancelled);
    }

    // ---- 6. Cancel in the finish gap. ----

    @Test
    void cancelInTheFinishGapFinishesTheRunInstead() {
        UUID runId = createRun(List.of(Spec.of("a", "echo", "{}")));
        ClaimedTask a = claimOwn(runId, 1).getFirst();
        assertThat(crashingStore().succeed(a, null)).isTrue();
        assertThat(runState(runId)).isEqualTo("RUNNING");

        RunCancellation.Result result = plainTx.execute(s -> cancellation.cancel(runId));
        assertThat(result.status()).isEqualTo(RunCancellation.Status.ALREADY_FINISHED);
        assertThat(result.runState()).isEqualTo("SUCCEEDED");
        assertThat(runState(runId)).isEqualTo("SUCCEEDED");
        assertThat(taskStates(runId)).containsEntry("a", "SUCCEEDED");
    }

    // ---- 7. Last-attempt failure vs sibling success. ----

    @Test
    void lastAttemptFailureCommittedFirstKeepsTheSharedChildFromBeingPromoted() throws Exception {
        UUID runId = createRun(List.of(Spec.of("bad", "echo", "{}"), Spec.of("ok", "echo", "{}"),
                Spec.of("child", "echo", "{}", "ok", "bad")));
        List<ClaimedTask> parents = claimOwn(runId, 2); // bad, ok
        try (Events events = new Events()) {
            Gate gate = gatedTx.arm();
            Future<AttemptFailures.Outcome> failure = async(
                    () -> gatedStore.fail(parents.get(0), FailureKind.HANDLER_ERROR, "boom"));
            gate.awaitReached();
            Future<Boolean> success = async(() -> store.succeed(parents.get(1), null));
            awaitLockWaiters(1);
            gate.open();

            assertThat(failure.get(WAIT.toSeconds(), TimeUnit.SECONDS).result())
                    .isEqualTo(AttemptFailures.Result.DEAD);
            assertThat(success.get(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
            assertThat(events.taskTransitions(runId, "child", "READY")).isZero();
        }
        assertThat(taskStates(runId)).containsEntry("bad", "DEAD").containsEntry("ok", "SUCCEEDED")
                .containsEntry("child", "UPSTREAM_FAILED");
        assertThat(runState(runId)).isEqualTo("FAILED");
    }

    @Test
    void siblingSuccessCommittedFirstDoesNotPromoteAndTheFailureMarksTheChild() throws Exception {
        UUID runId = createRun(List.of(Spec.of("bad", "echo", "{}"), Spec.of("ok", "echo", "{}"),
                Spec.of("child", "echo", "{}", "ok", "bad")));
        List<ClaimedTask> parents = claimOwn(runId, 2);
        try (Events events = new Events()) {
            Gate gate = gatedTx.arm();
            Future<Boolean> success = async(() -> gatedStore.succeed(parents.get(1), null));
            gate.awaitReached();
            Future<AttemptFailures.Outcome> failure = async(
                    () -> store.fail(parents.get(0), FailureKind.HANDLER_ERROR, "boom"));
            awaitLockWaiters(1);
            gate.open();

            assertThat(success.get(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
            assertThat(failure.get(WAIT.toSeconds(), TimeUnit.SECONDS).result())
                    .isEqualTo(AttemptFailures.Result.DEAD);
            assertThat(events.taskTransitions(runId, "child", "READY")).isZero();
        }
        assertThat(taskStates(runId)).containsEntry("child", "UPSTREAM_FAILED");
        assertThat(runState(runId)).isEqualTo("FAILED");
    }

    @Test
    void lastAttemptFailuresRacingSiblingSuccessesNeverPromote() throws Exception {
        for (int round = 0; round < 20; round++) {
            UUID runId = createRun(List.of(Spec.of("bad", "echo", "{}"), Spec.of("ok", "echo", "{}"),
                    Spec.of("child", "echo", "{}", "ok", "bad"), Spec.of("grandchild", "echo", "{}", "child")));
            List<ClaimedTask> parents = claimOwn(runId, 2);
            CountDownLatch start = new CountDownLatch(1);
            Future<AttemptFailures.Outcome> failure = async(() -> {
                start.await();
                return store.fail(parents.get(0), FailureKind.HANDLER_ERROR, "boom");
            });
            Future<Boolean> success = async(() -> {
                start.await();
                return store.succeed(parents.get(1), null);
            });
            start.countDown();
            assertThat(failure.get(WAIT.toSeconds(), TimeUnit.SECONDS).result())
                    .isEqualTo(AttemptFailures.Result.DEAD);
            assertThat(success.get(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
            assertThat(taskStates(runId)).as("round %d", round).containsEntry("child", "UPSTREAM_FAILED")
                    .containsEntry("grandchild", "UPSTREAM_FAILED");
            assertThat(runState(runId)).isEqualTo("FAILED");
        }
    }

    /**
     * Many last attempts of one run end at once, over a graph whose failures share most of their descendants, while
     * siblings succeed, leases expire, dead tasks are requeued, the sweep runs and, in some rounds, the run is
     * cancelled.
     */
    @Test
    void manyLastAttemptFailuresOfOneRunRaceEveryOtherWriter() throws Exception {
        long deadlocksBefore = deadlocks();
        List<UUID> runs = new ArrayList<>();
        for (int round = 0; round < 10; round++) {
            int width = 24;
            List<Spec> specs = new ArrayList<>();
            for (int layer = 0; layer < 5; layer++) {
                for (int i = 0; i < width; i++) {
                    specs.add(layer == 0 ? Spec.of("l0-" + i, "echo", "{}") : Spec.of("l" + layer + "-" + i, "echo", "{}",
                            "l" + (layer - 1) + "-" + i, "l" + (layer - 1) + "-" + (i + 1) % width));
                }
            }
            UUID runId = createRun(specs);
            runs.add(runId);
            List<ClaimedTask> roots = new ArrayList<>(claimOwn(runId, width));
            java.util.Collections.shuffle(roots);
            List<ClaimedTask> abandoned = roots.subList(16, width);
            for (ClaimedTask task : abandoned) {
                jdbc.update("UPDATE task_instance SET lease_until = now() - interval '1 second' WHERE id = ?", task.id());
            }
            boolean cancel = round % 3 == 2;
            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> writers = new ArrayList<>();
            for (int i = 0; i < 16; i++) {
                ClaimedTask task = roots.get(i);
                boolean fails = i % 2 == 0;
                writers.add(async(() -> {
                    start.await();
                    if (fails) {
                        store.fail(task, FailureKind.HANDLER_ERROR, "boom");
                        return plainTx.execute(s -> task.hashCode() % 2 == 0 ? deadLetters.requeue(task.id()) : null);
                    }
                    return store.succeed(task, null);
                }));
            }
            for (int i = 0; i < 2; i++) {
                writers.add(async(() -> {
                    start.await();
                    return reaper().reap();
                }));
                writers.add(async(() -> {
                    start.await();
                    return plainTx.execute(s -> runSweep.sweep(runId));
                }));
            }
            if (cancel) {
                writers.add(async(() -> {
                    start.await();
                    return plainTx.execute(s -> cancellation.cancel(runId));
                }));
            }
            start.countDown();
            for (Future<?> writer : writers) {
                writer.get(WAIT.toSeconds(), TimeUnit.SECONDS);
            }
            assertThat(runState(runId)).as("round %d", round).isIn("FAILED", "CANCELLED", "RUNNING");
            assertInvariants(List.of(runId), round);
        }
        assertThat(deadlocks() - deadlocksBefore).as("deadlocks detected by PostgreSQL").isZero();
    }

    // ---- 8. Stale completion vs reaper on the last attempt. ----

    @Test
    void reaperWaitingForAnUncommittedStaleCompletionFindsTheLeaseGone() throws Exception {
        UUID runId = createRun(List.of(Spec.of("a", "echo", "{}"), Spec.of("b", "echo", "{}", "a")));
        ClaimedTask a = claimOwn(runId, 1, Duration.ofMillis(1)).getFirst();
        Thread.sleep(20);
        Gate gate = gatedTx.arm();
        Future<Boolean> completion = async(() -> gatedStore.succeed(a, null));
        gate.awaitReached();
        Future<LeaseReaper.Reaped> reaped = async(() -> reaper().reap());
        awaitLockWaiters(1);
        gate.open();

        assertThat(completion.get(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
        assertThat(reaped.get(WAIT.toSeconds(), TimeUnit.SECONDS).total()).isZero();
        assertThat(taskStates(runId)).containsEntry("a", "SUCCEEDED").containsEntry("b", "READY");
    }

    @Test
    void staleCompletionRacingTheReaperHasExactlyOneOutcome() throws Exception {
        LeaseReaper reaper = reaper();
        for (int round = 0; round < 30; round++) {
            UUID runId = createRun(List.of(Spec.of("a", "echo", "{}"), Spec.of("b", "echo", "{}", "a"),
                    Spec.of("c", "echo", "{}", "b")));
            ClaimedTask a = claimOwn(runId, 1, Duration.ofMillis(1)).getFirst();
            Thread.sleep(5);
            CountDownLatch start = new CountDownLatch(1);
            Future<Boolean> completion = async(() -> {
                start.await();
                return store.succeed(a, null);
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
                assertThat(states).containsEntry("a", "SUCCEEDED").containsEntry("b", "READY")
                        .containsEntry("c", "PENDING");
                assertThat(runState(runId)).isEqualTo("RUNNING");
            } else {
                assertThat(result.dead()).as("round %d", round).isEqualTo(1);
                assertThat(states).containsEntry("a", "DEAD").containsEntry("b", "UPSTREAM_FAILED")
                        .containsEntry("c", "UPSTREAM_FAILED");
                assertThat(runState(runId)).isEqualTo("FAILED");
            }
            jdbc.update("UPDATE task_instance SET state = 'CANCELLED' WHERE run_id = ? AND state IN "
                    + "('PENDING', 'READY', 'RUNNING')", runId);
        }
    }

    // ---- 9. Requeue vs completion of a sibling parent. ----

    @Test
    void requeueCommittedBeforeTheSiblingCompletionPromotesTheChildAfterTheRequeuedTask() throws Exception {
        UUID runId = createRun(List.of(Spec.of("d", "echo", "{}"), Spec.of("p", "echo", "{}"),
                Spec.of("c", "echo", "{}", "d", "p")));
        List<ClaimedTask> parents = claimOwn(runId, 2); // d, p
        assertThat(store.fail(parents.get(0), FailureKind.HANDLER_ERROR, "boom").result())
                .isEqualTo(AttemptFailures.Result.DEAD);
        assertThat(taskStates(runId)).containsEntry("c", "UPSTREAM_FAILED");

        Gate gate = gatedTx.arm();
        Future<DeadLetters.Requeue> requeue = async(() -> gatedTx.execute(
                s -> deadLetters.requeue(parents.get(0).id())));
        gate.awaitReached();
        Future<Boolean> success = async(() -> store.succeed(parents.get(1), null));
        awaitLockWaiters(1);
        gate.open();

        assertThat(requeue.get(WAIT.toSeconds(), TimeUnit.SECONDS).status()).isEqualTo(DeadLetters.Status.REQUEUED);
        assertThat(success.get(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
        finishAfterRequeue(runId);
    }

    @Test
    void requeueWaitingForTheSiblingCompletionResetsTheChildToPending() throws Exception {
        UUID runId = createRun(List.of(Spec.of("d", "echo", "{}"), Spec.of("p", "echo", "{}"),
                Spec.of("c", "echo", "{}", "d", "p")));
        List<ClaimedTask> parents = claimOwn(runId, 2);
        assertThat(store.fail(parents.get(0), FailureKind.HANDLER_ERROR, "boom").result())
                .isEqualTo(AttemptFailures.Result.DEAD);

        Gate gate = gatedTx.arm();
        Future<Boolean> success = async(() -> gatedStore.succeed(parents.get(1), null));
        gate.awaitReached();
        Future<DeadLetters.Requeue> requeue = async(() -> plainTx.execute(
                s -> deadLetters.requeue(parents.get(0).id())));
        awaitLockWaiters(1);
        gate.open();

        assertThat(success.get(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
        assertThat(requeue.get(WAIT.toSeconds(), TimeUnit.SECONDS).status()).isEqualTo(DeadLetters.Status.REQUEUED);
        finishAfterRequeue(runId);
    }

    /** d is READY again, p SUCCEEDED, c PENDING: c becomes READY when d succeeds, then the run finishes. */
    private void finishAfterRequeue(UUID runId) {
        assertThat(taskStates(runId)).containsEntry("d", "READY").containsEntry("p", "SUCCEEDED")
                .containsEntry("c", "PENDING");
        assertThat(runState(runId)).isEqualTo("RUNNING");
        ClaimedTask d = claimOwn(runId, 1).getFirst();
        assertThat(d.taskKey()).isEqualTo("d");
        assertThat(store.succeed(d, null)).isTrue();
        assertThat(taskStates(runId)).containsEntry("c", "READY");
        assertThat(store.succeed(claimOwn(runId, 1).getFirst(), null)).isTrue();
        assertThat(runState(runId)).isEqualTo("SUCCEEDED");
    }

    // ---- 10. Worker crash between commit and finish check. ----

    @Test
    void skippedFinishCheckIsRepairedByOneSweepPass() {
        UUID runId = createRun(List.of(Spec.of("a", "echo", "{}"), Spec.of("b", "echo", "{}", "a")));
        TaskStore crashing = crashingStore();
        assertThat(crashing.succeed(claimOwn(runId, 1).getFirst(), null)).isTrue();
        assertThat(crashing.succeed(claimOwn(runId, 1).getFirst(), null)).isTrue();
        assertThat(taskStates(runId).values()).containsOnly("SUCCEEDED");
        assertThat(runState(runId)).isEqualTo("RUNNING");

        assertThat(runSweep.candidates(1000)).contains(runId);
        int finished = 0;
        for (UUID candidate : runSweep.candidates(1000)) {
            finished += plainTx.execute(s -> runSweep.sweep(candidate)).finished();
        }
        assertThat(finished).isGreaterThanOrEqualTo(1);
        assertThat(runState(runId)).isEqualTo("SUCCEEDED");
    }

    // ---- 11. Lock order of the open-task lock. ----

    @Test
    void openTaskLockTakesRowsInIdOrderSoItCannotDeadlockWithAnAscendingLocker() throws Exception {
        // Two open tasks, the higher id stored first: without ORDER BY id every plan (sequential scan, run_id index,
        // (run_id, task_key) index) returns "high" before "low".
        UUID runId = createRun(List.of());
        String suffix = UUID.randomUUID().toString().substring(24);
        UUID high = UUID.fromString("ffffffff-ffff-4fff-bfff-" + suffix);
        UUID low = UUID.fromString("00000000-0000-4000-8000-" + suffix);
        for (Object[] task : List.of(new Object[] {high, "a-high"}, new Object[] {low, "b-low"})) {
            jdbc.update("""
                    INSERT INTO task_instance (id, run_id, task_key, handler, state, idempotency_key)
                    VALUES (?, ?, ?, 'echo', 'READY', ?)""", task[0], runId, task[1], runId + ":" + task[1]);
        }
        List<String> errors = java.util.Collections.synchronizedList(new ArrayList<>());

        // An ascending-id locker (like a completion locking its task and children) holds "low" ...
        try (Connection ascending = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword())) {
            ascending.setAutoCommit(false);
            lockTask(ascending, low);

            // ... while the open-task lock starts: ordered, it waits for "low" holding nothing.
            Future<List<UUID>> open = async(() -> {
                try {
                    return plainTx.execute(s -> client.sql(ExecutionSql.LOCK_OPEN_TASKS).param("runId", runId)
                            .query(UUID.class).list());
                } catch (RuntimeException e) {
                    errors.add("open-task lock: " + sqlState(e));
                    return List.of();
                }
            });
            awaitLockWaiters(1);

            // Then the ascending locker takes "high": free unless the open-task lock grabbed it out of order, in
            // which case each waits for the other and PostgreSQL aborts one with 40P01 after deadlock_timeout.
            Future<Void> second = async(() -> {
                try {
                    lockTask(ascending, high);
                    ascending.commit();
                } catch (SQLException e) {
                    errors.add("ascending locker: " + sqlState(e));
                    ascending.rollback();
                }
                return null;
            });
            second.get(WAIT.toSeconds(), TimeUnit.SECONDS);
            List<UUID> locked = open.get(WAIT.toSeconds(), TimeUnit.SECONDS);
            assertThat(errors).as("lock errors (40P01 = deadlock)").isEmpty();
            assertThat(locked).containsExactly(low, high);
        }
    }

    private static void lockTask(Connection connection, UUID id) throws SQLException {
        try (PreparedStatement lock = connection.prepareStatement(
                "SELECT id FROM task_instance WHERE id = ? FOR NO KEY UPDATE")) {
            lock.setObject(1, id);
            lock.executeQuery().close();
        }
    }

    // ---- 12. Randomized mix of every writer. ----

    /** Replays a failed mix: {@code -Dflowyard.mix.seed=<seed>} (printed by every run). */
    static final String MIX_SEED_PROPERTY = "flowyard.mix.seed";

    @Test
    void randomizedMixOfAllWritersNeverDeadlocksAndKeepsTheInvariants() throws Exception {
        long deadlocksBefore = deadlocks();
        Long fixedSeed = Long.getLong(MIX_SEED_PROPERTY);
        long seed = fixedSeed != null ? fixedSeed : new Random().nextLong();
        System.out.printf("mix seed %d (%s; replay with -D%s=%d)%n", seed, fixedSeed != null ? "fixed" : "random",
                MIX_SEED_PROPERTY, seed);
        Random random = new Random(seed);
        List<UUID> runs = new java.util.concurrent.CopyOnWriteArrayList<>();
        for (int r = 0; r < 16; r++) {
            runs.add(createRun(randomDag(random), new Retry(1 + random.nextInt(2), 0, 0, 3_600_000)));
        }
        LeaseReaper reaper = reaper();
        List<Throwable> errors = java.util.Collections.synchronizedList(new ArrayList<>());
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
        // Let every abandoned lease expire and reap it, so nothing is left RUNNING.
        Thread.sleep(50);
        while (jdbc.queryForObject("SELECT count(*) FROM task_instance WHERE state = 'RUNNING'", Integer.class) > 0) {
            reaper.reap();
            Thread.sleep(20);
        }

        assertThat(errors).as("seed %d: %s", seed, errors.stream().map(CompletionLockingIT::sqlState).toList())
                .isEmpty();
        assertThat(deadlocks() - deadlocksBefore).as("deadlocks detected by PostgreSQL, seed %d", seed).isZero();
        assertInvariants(runs, seed);

        // The mix did exercise every path.
        String in = "(" + String.join(",", runs.stream().map(r -> "'" + r + "'").toList()) + ")";
        assertThat(count("SELECT count(*) FROM run WHERE id IN " + in + " AND state = 'SUCCEEDED'")).isPositive();
        assertThat(count("SELECT count(*) FROM run WHERE id IN " + in + " AND state = 'CANCELLED'")).isPositive();
        assertThat(count("SELECT count(*) FROM task_log l JOIN task_instance t ON t.id = l.task_instance_id "
                + "WHERE t.run_id IN " + in + " AND l.message LIKE 'requeued%'")).isPositive();
        assertThat(count("SELECT count(*) FROM task_log l JOIN task_instance t ON t.id = l.task_instance_id "
                + "WHERE t.run_id IN " + in + " AND l.message LIKE '%LEASE_EXPIRED%'")).isPositive();
        System.out.printf("mix seed %d: %d runs, %s%n", seed, runs.size(), jdbc.queryForList(
                "SELECT state || ' ' || count(*) FROM run WHERE id IN " + in + " GROUP BY state", String.class));
    }

    private void mixStep(Random random, List<UUID> runs, LeaseReaper reaper) throws Exception {
        int op = random.nextInt(100);
        if (op < 55) {
            for (ClaimedTask task : store.claim("mix", 1 + random.nextInt(3), LEASE)) {
                if (random.nextInt(100) < 75) {
                    store.succeed(task, null);
                } else {
                    store.fail(task, FailureKind.HANDLER_ERROR, "boom");
                }
            }
        } else if (op < 65) {
            // Claimed and abandoned: the lease expires at once, so the reaper and a late (stale) completion race.
            for (ClaimedTask task : store.claim("mix-zombie", 1, Duration.ofMillis(1))) {
                if (random.nextBoolean()) {
                    Thread.sleep(random.nextInt(5));
                    store.succeed(task, null);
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
            String in = "(" + String.join(",", runs.stream().map(r -> "'" + r + "'").toList()) + ")";
            List<UUID> dead = jdbc.queryForList("SELECT d.task_instance_id FROM dead_letter d "
                    + "JOIN task_instance t ON t.id = d.task_instance_id WHERE t.run_id IN " + in
                    + " ORDER BY random() LIMIT 1", UUID.class);
            for (UUID taskId : dead) {
                plainTx.execute(s -> deadLetters.requeue(taskId));
            }
        } else if (op < 97) {
            UUID runId = runs.get(random.nextInt(runs.size()));
            plainTx.execute(s -> cancellation.cancel(runId));
        } else {
            // In one transaction, like the API: tasks must not be claimable before their edges exist.
            List<Spec> dag = randomDag(random);
            Retry retry = new Retry(1 + random.nextInt(2), 0, 0, 3_600_000);
            runs.add(plainTx.execute(s -> createRun(dag, retry)));
        }
    }

    /** A random DAG: 6 to 20 tasks, each with up to 3 parents among the earlier ones. */
    private static List<Spec> randomDag(Random random) {
        int size = 6 + random.nextInt(15);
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
        return specs;
    }

    private void assertInvariants(List<UUID> runs, long seed) {
        String in = "(" + String.join(",", runs.stream().map(r -> "'" + r + "'").toList()) + ")";
        // I1: READY, RUNNING, SUCCEEDED and DEAD tasks have only SUCCEEDED parents.
        assertThat(count("""
                SELECT count(*) FROM task_instance c
                JOIN task_edge e ON e.run_id = c.run_id AND e.child_key = c.task_key
                JOIN task_instance p ON p.run_id = e.run_id AND p.task_key = e.parent_key
                WHERE c.run_id IN %s AND c.state IN ('READY', 'RUNNING', 'SUCCEEDED', 'DEAD')
                  AND p.state <> 'SUCCEEDED'""".formatted(in))).as("I1, seed %d", seed).isZero();
        // I2: no PENDING task of a running run whose parents have all succeeded.
        assertThat(count("""
                SELECT count(*) FROM task_instance c
                WHERE c.run_id IN %s AND c.state = 'PENDING'
                  AND NOT EXISTS (SELECT 1 FROM task_edge e
                                  JOIN task_instance p ON p.run_id = e.run_id AND p.task_key = e.parent_key
                                  WHERE e.run_id = c.run_id AND e.child_key = c.task_key
                                    AND p.state <> 'SUCCEEDED')""".formatted(in))).as("I2, seed %d", seed).isZero();
        // I3: no PENDING or READY task with a DEAD or UPSTREAM_FAILED parent.
        assertThat(count("""
                SELECT count(*) FROM task_instance c
                JOIN task_edge e ON e.run_id = c.run_id AND e.child_key = c.task_key
                JOIN task_instance p ON p.run_id = e.run_id AND p.task_key = e.parent_key
                WHERE c.run_id IN %s AND c.state IN ('PENDING', 'READY')
                  AND p.state IN ('DEAD', 'UPSTREAM_FAILED')""".formatted(in))).as("I3, seed %d", seed).isZero();
        // I4: a SUCCEEDED run has only SUCCEEDED tasks.
        assertThat(count("""
                SELECT count(*) FROM run r JOIN task_instance t ON t.run_id = r.id
                WHERE r.id IN %s AND r.state = 'SUCCEEDED' AND t.state <> 'SUCCEEDED'""".formatted(in)))
                .as("I4, seed %d", seed).isZero();
        // I5: a run with a DEAD task is FAILED or CANCELLED.
        assertThat(count("""
                SELECT count(*) FROM run r
                WHERE r.id IN %s AND r.state NOT IN ('FAILED', 'CANCELLED')
                  AND EXISTS (SELECT 1 FROM task_instance t WHERE t.run_id = r.id AND t.state = 'DEAD')"""
                .formatted(in))).as("I5, seed %d", seed).isZero();
        // I6, plus: a run whose tasks all succeeded is not left RUNNING (no finish check was lost).
        assertCancelledRunsHoldInvariants(runs);
        assertThat(count("""
                SELECT count(*) FROM run r
                WHERE r.id IN %s AND r.state = 'RUNNING'
                  AND NOT EXISTS (SELECT 1 FROM task_instance t WHERE t.run_id = r.id AND t.state <> 'SUCCEEDED')"""
                .formatted(in))).as("finished run left RUNNING, seed %d", seed).isZero();
    }

    /** I6: a CANCELLED run has no PENDING, READY or RUNNING task and at least one task that did not succeed. */
    private void assertCancelledRunsHoldInvariants(List<UUID> runs) {
        String in = "(" + String.join(",", runs.stream().map(r -> "'" + r + "'").toList()) + ")";
        assertThat(count("""
                SELECT count(*) FROM run r
                WHERE r.id IN %s AND r.state = 'CANCELLED'
                  AND (EXISTS (SELECT 1 FROM task_instance t WHERE t.run_id = r.id
                               AND t.state IN ('PENDING', 'READY', 'RUNNING'))
                       OR NOT EXISTS (SELECT 1 FROM task_instance t WHERE t.run_id = r.id
                                      AND t.state <> 'SUCCEEDED'))""".formatted(in))).as("I6").isZero();
    }

    // ---- 13. Isolation level. ----

    @Test
    void executionConnectionsRunAtReadCommittedAndTheGuardRejectsAnythingElse() throws Exception {
        String level = plainTx.execute(s -> IsolationGuard.transactionIsolation(client));
        assertThat(level).isEqualTo("read committed");
        IsolationGuard.requireReadCommitted(client);

        try (Connection connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword())) {
            connection.createStatement().execute("SET default_transaction_isolation = 'repeatable read'");
            JdbcClient repeatable = JdbcClient.create(new SingleConnectionDataSource(connection, true));
            assertThatThrownBy(() -> IsolationGuard.requireReadCommitted(repeatable))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("repeatable read");
        }
    }

    // ---- Helpers. ----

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

    private int count(String sql) {
        return jdbc.queryForObject(sql, Integer.class);
    }

    /** Waits until at least {@code n} sessions of this database wait for a lock. */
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

    /** Holds the run row lock ({@code LOCK_RUN}) in a separate session until the connection is rolled back. */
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
        // Statistics are flushed by each backend with a delay; wait for the counter to settle.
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

    /** One pause point before the commit of a transaction. */
    static final class Gate {
        private final CountDownLatch reached = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);

        void awaitReached() throws InterruptedException, TimeoutException {
            if (!reached.await(WAIT.toSeconds(), TimeUnit.SECONDS)) {
                throw new TimeoutException("transaction never reached its commit");
            }
        }

        void open() {
            release.countDown();
        }
    }

    /** Runs the next transaction to its end, then holds it uncommitted until its gate is opened. */
    static final class GatedTx extends TransactionTemplate {
        private volatile Gate gate;
        private final List<Gate> armed = java.util.Collections.synchronizedList(new ArrayList<>());

        GatedTx(PlatformTransactionManager manager) {
            super(manager);
        }

        Gate arm() {
            Gate next = new Gate();
            armed.add(next);
            gate = next;
            return next;
        }

        void openAll() {
            armed.forEach(Gate::open);
        }

        @Override
        public <T> T execute(TransactionCallback<T> action) throws TransactionException {
            return super.execute(status -> {
                T result = action.doInTransaction(status);
                Gate current = gate;
                gate = null;
                if (current != null) {
                    current.reached.countDown();
                    try {
                        current.release.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return result;
            });
        }
    }

    /**
     * Reads the event outbox (migration V9) from the moment it was opened, so transitions can be counted. The start
     * is a snapshot, not an id: a row belongs to this reader when its transaction had not completed at the start
     * and is visible now (committed), whatever id it got, so writers running concurrently with the start are
     * neither lost nor counted twice. No API runs here, so nothing deletes rows.
     */
    static final class Events implements AutoCloseable {
        private final Connection connection;
        private final ObjectMapper mapper = new ObjectMapper();
        private final String start;

        Events() throws SQLException {
            connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                    POSTGRES.getPassword());
            try (var statement = connection.createStatement();
                    var rs = statement.executeQuery("SELECT pg_current_snapshot()::text")) {
                rs.next();
                start = rs.getString(1);
            }
        }

        private List<JsonNode> drain() throws Exception {
            List<JsonNode> received = new ArrayList<>();
            try (var statement = connection.prepareStatement("SELECT payload FROM event_outbox "
                    + "WHERE NOT pg_visible_in_snapshot(xid, ?::pg_snapshot) ORDER BY id")) {
                statement.setString(1, start);
                try (var rs = statement.executeQuery()) {
                    while (rs.next()) {
                        received.add(mapper.readTree(rs.getString(1)));
                    }
                }
            }
            return received;
        }

        long taskTransitions(UUID runId, String taskKey, String state) throws Exception {
            return drain().stream().filter(e -> e.path("type").asText().equals("task.state_changed")
                    && e.path("runId").asText().equals(runId.toString())
                    && e.path("taskKey").asText().equals(taskKey)
                    && e.path("state").asText().equals(state)).count();
        }

        long runTransitions(UUID runId, String state) throws Exception {
            return drain().stream().filter(e -> e.path("type").asText().equals("run.state_changed")
                    && e.path("runId").asText().equals(runId.toString())
                    && e.path("state").asText().equals(state)).count();
        }

        @Override
        public void close() throws SQLException {
            connection.close();
        }
    }
}
