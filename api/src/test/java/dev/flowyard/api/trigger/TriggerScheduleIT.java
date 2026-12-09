package dev.flowyard.api.trigger;

import static org.assertj.core.api.Assertions.assertThat;

import dev.flowyard.api.leader.Fixtures;
import dev.flowyard.api.leader.LeaderJobs;
import dev.flowyard.api.leader.LoopPasses;
import dev.flowyard.api.leader.Term;
import dev.flowyard.api.leader.TestDatabases;
import dev.flowyard.api.leader.TestDatabases.Db;
import dev.flowyard.api.trigger.TriggerFiring.Hooks;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.transaction.TransactionStatus;

/**
 * The leader's schedule loop (ADR 0008, tests 4 to 7): firing on time, missed-run policies, two loops on one database
 * (with and without the row lock), the per-unit term guard and the bound on a frozen former leader's lock.
 */
@Timeout(240)
class TriggerScheduleIT {

    private static final String YEARLY = "0 0 0 1 1 *";

    private Db db;
    private Replica a;
    private Replica b;

    @BeforeEach
    void setUp() {
        db = TestDatabases.create();
        a = new Replica(db);
        b = new Replica(db);
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    private static Instant ts(Object value) {
        return ((Timestamp) value).toInstant();
    }

    // ---- Test 4 ----

    @Test
    void aTriggerEveryTenSecondsFiresOnTimeForThreeSlots() throws Exception {
        String wf = a.workflow("wf");
        UUID id = a.cron("every-10s", wf, "*/10 * * * * *", null, null);
        AtomicBoolean stop = new AtomicBoolean();
        Thread loop = Thread.ofPlatform().start(() -> {
            while (!stop.get()) {
                a.loop.runPass(() -> !stop.get(), 1);
                sleep(1_000);
            }
        });
        try {
            TestDatabases.await("three firings", Duration.ofSeconds(45), () -> a.firings(id).size() >= 3);
        } finally {
            stop.set(true);
            loop.join();
        }
        List<Map<String, Object>> rows = a.firings(id).subList(0, 3);
        Instant previous = null;
        for (Map<String, Object> row : rows) {
            assertThat(row.get("source")).isEqualTo("SCHEDULE");
            assertThat(row.get("outcome")).isEqualTo("STARTED");
            assertThat(row.get("leader_epoch")).isEqualTo(1L);
            Instant slot = ts(row.get("scheduled_for"));
            assertThat(slot.getEpochSecond() % 10).isZero();
            if (previous != null) {
                assertThat(Duration.between(previous, slot)).isEqualTo(Duration.ofSeconds(10));
            }
            previous = slot;
            assertThat(Duration.between(slot, ts(row.get("fired_at")))).isLessThan(Duration.ofSeconds(2));
            UUID run = (UUID) row.get("run_id");
            assertThat(run).isNotNull();
            long stateChanged = db.jdbc().queryForObject("SELECT min(id) FROM event_outbox WHERE payload::jsonb "
                    + "->> 'type' = 'run.state_changed' AND payload::jsonb ->> 'runId' = ?", Long.class,
                    run.toString());
            long fired = db.jdbc().queryForObject("SELECT id FROM event_outbox WHERE payload::jsonb ->> 'type' = "
                    + "'trigger.fired' AND payload::jsonb ->> 'runId' = ?", Long.class, run.toString());
            assertThat(fired).isGreaterThan(stateChanged);
        }
        assertThat(rows.stream().map(r -> r.get("run_id")).distinct()).hasSize(3);
    }

    // ---- Test 5 ----

    /** Waits until the database clock is not within a few seconds of a 5-minute boundary + 60 s. */
    private Instant quietNow() {
        while (true) {
            Instant now = a.dbNow();
            long into = Math.floorMod(now.getEpochSecond() - 60, 300);
            if (into > 5 && into < 290) {
                return now;
            }
            sleep(1_000);
        }
    }

    private record Backlog(Instant t, List<Instant> missed, Instant firstDue) {
    }

    private Backlog backlog(Instant now) {
        CronSchedule schedule = CronSchedule.parse("0 */5 * * * *", "UTC");
        Instant t = schedule.next(now.minus(Duration.ofMinutes(62)));
        Instant c = now.minusSeconds(60);
        List<Instant> missed = new ArrayList<>();
        Instant s = t;
        for (; s.isBefore(c); s = schedule.next(s)) {
            missed.add(s);
        }
        return new Backlog(t, missed, s);
    }

    private UUID downtime(String name, String policy, Integer limit, Instant t) {
        UUID id = a.cron(name, a.workflow("wf-" + name), "0 */5 * * * *", policy, limit);
        a.cursor(id, t);
        return id;
    }

    @Test
    void skipRecordsOneRowAndStartsNoRun() {
        Backlog backlog = backlog(quietNow());
        UUID id = downtime("skip", "SKIP", null, backlog.t());
        long runs = a.runs();
        assertThat(a.firing.scheduleUnit(id, 1).outcome()).isEqualTo(TriggerFiring.UnitOutcome.WRITTEN);
        List<Map<String, Object>> rows = a.firings(id);
        assertThat(rows).hasSize(1);
        assertThat(rows.getFirst()).containsEntry("outcome", "SKIPPED").containsEntry("reason", "missed")
                .containsEntry("missed_count", backlog.missed().size()).containsEntry("missed_count_capped", false);
        assertThat(ts(rows.getFirst().get("scheduled_for"))).isEqualTo(backlog.t());
        assertThat(a.runs()).isEqualTo(runs);
        assertThat(a.cursor(id)).isEqualTo(backlog.firstDue());
    }

    @Test
    void runOnceStartsOneRunForTheLatestMissedSlot() {
        Backlog backlog = backlog(quietNow());
        UUID id = downtime("once", "RUN_ONCE", null, backlog.t());
        long runs = a.runs();
        a.firing.scheduleUnit(id, 1);
        List<Map<String, Object>> rows = a.firings(id);
        assertThat(rows).hasSize(1);
        assertThat(rows.getFirst()).containsEntry("source", "CATCH_UP").containsEntry("outcome", "STARTED")
                .containsEntry("missed_count", backlog.missed().size());
        assertThat(ts(rows.getFirst().get("scheduled_for"))).isEqualTo(backlog.missed().getLast());
        assertThat(a.runs()).isEqualTo(runs + 1);
        assertThat(a.cursor(id)).isEqualTo(backlog.firstDue());
    }

    @Test
    void runAllWithinTheLimitStartsOneRunPerMissedSlot() {
        Backlog backlog = backlog(quietNow());
        UUID id = downtime("all", "RUN_ALL", 20, backlog.t());
        long runs = a.runs();
        for (int i = 0; i < backlog.missed().size(); i++) {
            a.firing.scheduleUnit(id, 1);
        }
        List<Map<String, Object>> rows = a.firings(id);
        assertThat(rows).extracting(r -> ts(r.get("scheduled_for"))).isEqualTo(backlog.missed());
        assertThat(rows).allSatisfy(r -> assertThat(r).containsEntry("source", "CATCH_UP")
                .containsEntry("outcome", "STARTED").containsEntry("missed_count", 1));
        assertThat(a.runs()).isEqualTo(runs + backlog.missed().size());
        assertThat(a.cursor(id)).isEqualTo(backlog.firstDue());
    }

    @Test
    void runAllAboveTheLimitSkipsTheOldestSlotsInOneRow() {
        Backlog backlog = backlog(quietNow());
        int n = backlog.missed().size();
        UUID id = downtime("all-limited", "RUN_ALL", 5, backlog.t());
        long runs = a.runs();
        for (int i = 0; i < 6; i++) {
            a.firing.scheduleUnit(id, 1);
        }
        List<Map<String, Object>> rows = a.firings(id);
        assertThat(rows).hasSize(6);
        assertThat(rows.getFirst()).containsEntry("outcome", "SKIPPED").containsEntry("reason", "catch-up limit")
                .containsEntry("missed_count", n - 5);
        assertThat(ts(rows.getFirst().get("scheduled_for"))).isEqualTo(backlog.t());
        assertThat(rows.subList(1, 6)).extracting(r -> ts(r.get("scheduled_for")))
                .isEqualTo(backlog.missed().subList(n - 5, n));
        assertThat(a.runs()).isEqualTo(runs + 5);
        assertThat(a.cursor(id)).isEqualTo(backlog.firstDue());
    }

    @Test
    void aSlotFortyFiveSecondsLateFiresAsSchedule() {
        UUID id = a.cron("late", a.workflow("wf-late"), YEARLY, "SKIP", null);
        Instant slot = a.dbNow().minusSeconds(45);
        a.cursor(id, slot);
        a.firing.scheduleUnit(id, 1);
        assertThat(a.firings(id)).singleElement().satisfies(row -> {
            assertThat(row).containsEntry("source", "SCHEDULE").containsEntry("outcome", "STARTED");
            assertThat(row.get("missed_count")).isNull();
        });
    }

    // ---- Test 6 ----

    @Test
    void twoLoopsOnOneDatabaseFireEverySlotOnce() {
        String wf = a.workflow("wf");
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            ids.add(a.cron("t" + i, wf, YEARLY, null, null));
        }
        Instant base = a.dbNow().minusSeconds(55);
        for (int round = 0; round < 50; round++) {
            Instant slot = base.plusSeconds(round);
            ids.forEach(id -> a.cursor(id, slot));
            List<Integer> written = together(() -> a.loop.runPass(() -> true, 1), () -> b.loop.runPass(() -> true, 2));
            assertThat(written.get(0) + written.get(1)).as("rows written in round " + round).isEqualTo(20);
            for (UUID id : ids) {
                assertThat(db.jdbc().queryForObject("SELECT count(*) FROM trigger_firing WHERE trigger_id = ? "
                        + "AND scheduled_for = ?", Long.class, id, Timestamp.from(slot))).isEqualTo(1L);
            }
        }
        assertThat(db.jdbc().queryForObject("SELECT count(*) FROM trigger_firing", Long.class)).isEqualTo(1000L);
        assertThat(a.runs()).isEqualTo(1000L);
        assertThat(db.jdbc().queryForObject("SELECT count(DISTINCT run_id) FROM trigger_firing", Long.class))
                .isEqualTo(1000L);
    }

    @Test
    void withoutTheRowLockTheUniqueSlotStillLeavesOneRun() {
        String wf = a.workflow("wf");
        UUID id = a.cron("bypass", wf, YEARLY, null, null);
        CyclicBarrier bothRead = new CyclicBarrier(2);
        Hooks bypass = new Hooks() {
            @Override
            public boolean lockRows() {
                return false;
            }

            @Override
            public void afterLock(UUID triggerId, String source) {
                try {
                    bothRead.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException | BrokenBarrierException | TimeoutException e) {
                    throw new IllegalStateException(e);
                }
            }
        };
        a.firing.setHooks(bypass);
        b.firing.setHooks(bypass);
        Instant slot = a.dbNow().minusSeconds(5);
        a.cursor(id, slot);
        List<Object> results = together(() -> attempt(() -> a.firing.scheduleUnit(id, 1)),
                () -> attempt(() -> b.firing.scheduleUnit(id, 2)));
        assertThat(results).filteredOn(r -> r instanceof org.springframework.dao.DuplicateKeyException).hasSize(1);
        assertThat(a.firings(id)).hasSize(1);
        assertThat(a.runs()).isEqualTo(1L);
        assertThat(a.tasks()).isEqualTo(1L);
    }

    private static Object attempt(java.util.function.Supplier<Object> work) {
        try {
            return work.get();
        } catch (RuntimeException e) {
            return e;
        }
    }

    // ---- Test 7 ----

    @Test
    void aTermThatEndsDuringAPassStopsBeforeTheNextUnit() {
        String wf = a.workflow("wf");
        Instant slot = a.dbNow().minusSeconds(5);
        for (int i = 0; i < 3; i++) {
            a.cursor(a.cron("t" + i, wf, YEARLY, null, null), slot);
        }
        Term term = Fixtures.term(7);
        a.firing.setHooks(new Hooks() {
            @Override
            public void afterRunCreation(UUID triggerId, TransactionStatus outer) {
                Fixtures.end(term);
            }
        });
        assertThat(a.loop.runPass(term::isCurrent, term.epoch())).isEqualTo(1);
        assertThat(db.jdbc().queryForList("SELECT leader_epoch FROM trigger_firing", Long.class)).containsExactly(7L);
    }

    @Test
    void aStandbyDoesNotFireAndALeaderDoes() {
        String wf = a.workflow("wf");
        UUID id = a.cron("t", wf, YEARLY, null, null);
        a.cursor(id, a.dbNow().minusSeconds(5));
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(2);
        scheduler.initialize();
        try {
            Term lost = Fixtures.term(3);
            Fixtures.end(lost);
            LeaderJobs standby = new LeaderJobs(scheduler, List.of(a.loop), new LoopPasses(new SimpleMeterRegistry()));
            standby.onAcquired(lost);
            sleep(2_500);
            assertThat(a.firings(id)).isEmpty();

            Term current = Fixtures.term(4);
            LeaderJobs leader = new LeaderJobs(scheduler, List.of(b.loop), new LoopPasses(new SimpleMeterRegistry()));
            leader.onAcquired(current);
            TestDatabases.await("the leader to fire", Duration.ofSeconds(10), () -> a.firings(id).size() == 1);
            assertThat(a.firings(id).getFirst()).containsEntry("leader_epoch", 4L);
            Fixtures.end(current);
        } finally {
            scheduler.shutdown();
        }
    }

    @Test
    void aFrozenFormerLeaderLosesItsRowLockAfterTheIdleTimeout() throws Exception {
        String wf = a.workflow("wf");
        UUID id = a.cron("frozen", wf, YEARLY, null, null);
        Instant slot = a.dbNow().minusSeconds(2);
        a.cursor(id, slot);
        AtomicInteger locked = new AtomicInteger();
        a.firing.setHooks(new Hooks() {
            @Override
            public void afterLock(UUID triggerId, String source) {
                locked.incrementAndGet();
                sleep(9_000); // frozen while holding the row
            }
        });
        long start = System.nanoTime();
        CompletableFuture<Object> frozen = CompletableFuture.supplyAsync(() -> attempt(() -> a.firing.scheduleUnit(id, 1)));
        TestDatabases.await("the frozen unit to lock the row", Duration.ofSeconds(5), () -> locked.get() == 1);
        // The other loop skips the locked row until the server ends the idle transaction (firing-idle-timeout 5 s).
        TestDatabases.await("the slot fired by the other loop", Duration.ofSeconds(8), () -> {
            b.loop.runPass(() -> true, 2);
            return !b.firings(id).isEmpty();
        });
        Duration took = Duration.ofNanos(System.nanoTime() - start);
        assertThat(took).isGreaterThanOrEqualTo(Duration.ofSeconds(4)).isLessThan(Duration.ofSeconds(9));
        assertThat(a.firings(id)).singleElement().satisfies(row -> {
            assertThat(row).containsEntry("source", "SCHEDULE").containsEntry("leader_epoch", 2L);
            assertThat(ts(row.get("scheduled_for"))).isEqualTo(slot);
        });
        assertThat(frozen.get(15, TimeUnit.SECONDS)).isInstanceOf(RuntimeException.class);
        assertThat(a.firings(id)).hasSize(1);
        assertThat(a.runs()).isEqualTo(1L);
    }

    // ---- Review findings ----

    /** A loop with a sustained backlog yields after its budget, so another leader loop on one thread still runs. */
    @Test
    void aPassYieldsAfterItsBudgetAndOtherLeaderLoopsKeepRunning() throws Exception {
        String wf = a.workflow("wf");
        Instant slot = a.dbNow().minusSeconds(5);
        for (int i = 0; i < 400; i++) {
            a.cursor(a.cron("busy" + i, wf, YEARLY, null, null), slot);
        }
        a.firing.setHooks(new Hooks() {
            @Override
            public void afterLock(UUID triggerId, String source) {
                sleep(15);
            }
        });
        TriggerLoop budgeted = new TriggerLoop(a.triggers, a.firing, a.metrics, Duration.ofSeconds(1),
                Duration.ofMillis(800));
        long start = System.nanoTime();
        int written = budgeted.runPass(() -> true, 1);
        Duration took = Duration.ofNanos(System.nanoTime() - start);
        assertThat(took).isLessThan(Duration.ofMillis(2_000));
        assertThat(written).isPositive().isLessThan(400);

        // One scheduler thread for both loops, as a busy leader: the other loop gets passes while triggers stay due.
        AtomicInteger otherPasses = new AtomicInteger();
        dev.flowyard.api.leader.LeaderTask reaper = new dev.flowyard.api.leader.LeaderTask() {
            @Override
            public String loopName() {
                return "reaper";
            }

            @Override
            public Duration interval() {
                return Duration.ofMillis(100);
            }

            @Override
            public void pass(java.util.function.BooleanSupplier proceed) {
                otherPasses.incrementAndGet();
            }
        };
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.initialize();
        Term term = Fixtures.term(9);
        try {
            new LeaderJobs(scheduler, List.of(budgeted, reaper), new LoopPasses(new SimpleMeterRegistry()))
                    .onAcquired(term);
            TestDatabases.await("the other loop to pass twice", Duration.ofSeconds(4), () -> otherPasses.get() >= 2);
            assertThat(db.jdbc().queryForObject("SELECT count(*) FROM trigger_def WHERE next_fire_at <= now()",
                    Long.class)).as("triggers still due").isPositive();
        } finally {
            Fixtures.end(term);
            scheduler.shutdown();
        }
    }

    /** 100 triggers whose units keep failing do not starve a healthy one behind them. */
    @Test
    void aHealthyTriggerFiresBehindAHundredFailingOnes() {
        String wf = a.workflow("wf");
        Instant old = a.dbNow().minusSeconds(30);
        java.util.Set<UUID> failing = new java.util.HashSet<>();
        for (int i = 0; i < 100; i++) {
            UUID id = a.cron("failing" + i, wf, YEARLY, null, null);
            a.cursor(id, old);
            failing.add(id);
        }
        UUID healthy = a.cron("healthy", wf, YEARLY, null, null);
        a.cursor(healthy, old.plusSeconds(10));
        a.firing.setHooks(new Hooks() {
            @Override
            public void afterLock(UUID triggerId, String source) {
                if (failing.contains(triggerId)) {
                    throw new IllegalStateException("unit fails");
                }
            }
        });
        a.loop.runPass(() -> true, 1);
        assertThat(a.firings(healthy)).singleElement().satisfies(row -> assertThat(row)
                .containsEntry("outcome", "STARTED"));
        assertThat(db.jdbc().queryForObject("SELECT count(*) FROM trigger_firing", Long.class)).isEqualTo(1L);
    }

    /** Without the row lock, the delivery's unique receipt still leaves one run for two concurrent copies. */
    @Test
    void withoutTheRowLockTheUniqueDeliveryStillLeavesOneRun() {
        Map.Entry<UUID, String> hook = a.webhook("race", a.workflow("wf"), null, null);
        UUID id = hook.getKey();
        CyclicBarrier bothChecked = new CyclicBarrier(2);
        Hooks bypass = new Hooks() {
            @Override
            public boolean lockRows() {
                return false;
            }

            @Override
            public void afterDuplicateCheck(UUID triggerId) {
                try {
                    bothChecked.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException | BrokenBarrierException | TimeoutException e) {
                    // The retry after the loser's rollback passes alone.
                }
            }
        };
        a.firing.setHooks(bypass);
        b.firing.setHooks(bypass);
        long ts = a.epochNow();
        List<org.springframework.http.ResponseEntity<Object>> answers = together(
                () -> a.deliver(id, ts, "{\"same\": 1}", hook.getValue()),
                () -> b.deliver(id, ts, "{\"same\": 1}", hook.getValue()));
        assertThat(answers).extracting(r -> r.getStatusCode().value()).containsExactlyInAnyOrder(202, 200);
        assertThat(answers).extracting(r -> Replica.body(r).get("firingId")).doesNotContainNull().hasSize(2)
                .containsOnly(Replica.body(answers.get(0)).get("firingId"));
        assertThat(a.firings(id)).hasSize(1);
        assertThat(a.runs()).isEqualTo(1L);
        assertThat(a.tasks()).isEqualTo(1L);
    }

    // ---- Helpers ----

    static <T> List<T> together(java.util.function.Supplier<T> first, java.util.function.Supplier<T> second) {
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        CompletableFuture<T> x = CompletableFuture.supplyAsync(() -> {
            awaitLatch(go);
            return first.get();
        });
        CompletableFuture<T> y = CompletableFuture.supplyAsync(() -> {
            awaitLatch(go);
            return second.get();
        });
        go.countDown();
        return List.of(x.join(), y.join());
    }

    private static void awaitLatch(java.util.concurrent.CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
