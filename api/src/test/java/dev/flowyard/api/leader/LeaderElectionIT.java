package dev.flowyard.api.leader;

import static dev.flowyard.api.leader.TestDatabases.await;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.flowyard.api.leader.LeaderListener.LossReason;
import dev.flowyard.api.leader.TestDatabases.Db;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.context.ConfigurationPropertiesAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

/**
 * Leader election against a real PostgreSQL 16 (ADR 0007, tests 1 to 7). Every test has its own database, and the
 * electors are plain objects ("replicas") with shortened timing: probe 200 ms, demote after 1.4 s, session timeout
 * 2.4 s, acquire every 200 ms.
 */
@Timeout(120)
class LeaderElectionIT {

    private static final Logger log = LoggerFactory.getLogger(LeaderElectionIT.class);

    static final Duration PROBE = Duration.ofMillis(200);
    static final Duration ACQUIRE = Duration.ofMillis(200);
    static final Duration DEMOTE = Duration.ofMillis(1400);
    static final Duration SESSION = Duration.ofMillis(2400);
    static final LeaderProperties FAST = new LeaderProperties(true, ACQUIRE, PROBE, DEMOTE, SESSION);
    /** Allowance for scheduling, connection setup and the container's network on top of an interval. */
    static final Duration SLACK = Duration.ofMillis(1500);

    /** Records every term change of one elector, with the monotonic time it was seen. */
    static final class Recorder implements LeaderListener {
        record Change(boolean acquired, Term term, LossReason reason, long nanos) {
        }

        final List<Change> changes = new CopyOnWriteArrayList<>();

        @Override
        public void onAcquired(Term term) {
            changes.add(new Change(true, term, null, System.nanoTime()));
        }

        @Override
        public void onLost(Term term, LossReason reason) {
            changes.add(new Change(false, term, reason, System.nanoTime()));
        }

        List<Change> losses() {
            return changes.stream().filter(change -> !change.acquired()).toList();
        }

        List<Change> acquisitions() {
            return changes.stream().filter(Change::acquired).toList();
        }
    }

    record Replica(String id, LeaderElector elector, Recorder recorder) {
    }

    private final List<Db> databases = new ArrayList<>();
    private final List<Replica> replicas = new ArrayList<>();

    @AfterEach
    void stopAll() {
        replicas.forEach(replica -> replica.elector().stop());
        databases.forEach(Db::close);
    }

    private Db database() {
        Db db = TestDatabases.create();
        databases.add(db);
        return db;
    }

    private Replica replica(Db db, String id, LeaderProperties properties) {
        Recorder recorder = new Recorder();
        LeaderElector elector = new LeaderElector(db.details(), properties, id, List.of(recorder),
                new SimpleMeterRegistry());
        Replica replica = new Replica(id, elector, recorder);
        replicas.add(replica);
        return replica;
    }

    private List<Replica> startTogether(Db db, int n) throws Exception {
        List<Replica> started = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            started.add(replica(db, "r" + i, FAST));
        }
        CountDownLatch go = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(n)) {
            for (Replica replica : started) {
                pool.submit(() -> {
                    go.await();
                    replica.elector().start();
                    return null;
                });
            }
            go.countDown();
        }
        return started;
    }

    private static List<Replica> current(List<Replica> replicas) {
        return replicas.stream().filter(r -> r.elector().isLeader()).toList();
    }

    private static Replica awaitSingleLeader(List<Replica> replicas, Duration timeout) {
        await("exactly one current term", timeout, () -> current(replicas).size() == 1);
        return current(replicas).getFirst();
    }

    private static long leaderEvents(Db db) {
        return db.jdbc().queryForObject(
                "SELECT count(*) FROM event_outbox WHERE payload::jsonb ->> 'type' = 'leader.changed'", Long.class);
    }

    // ---- 1. Contention ----

    @RepeatedTest(3)
    void twoContendersElectExactlyOneLeader() throws Exception {
        assertSingleWinner(2);
    }

    @RepeatedTest(3)
    void fiveContendersElectExactlyOneLeader() throws Exception {
        assertSingleWinner(5);
    }

    private void assertSingleWinner(int n) throws Exception {
        Db db = database();
        List<Replica> all = startTogether(db, n);
        Replica leader = awaitSingleLeader(all, SLACK);
        // Several acquire intervals later still exactly one.
        Thread.sleep(ACQUIRE.multipliedBy(4).toMillis());
        assertThat(current(all)).containsExactly(leader);
        assertThat(db.lockHolders()).containsExactly(leader.id());
        assertThat(db.epoch()).isEqualTo(1);
        assertThat(db.jdbc().queryForObject("SELECT instance_id FROM control_plane_leader", String.class))
                .isEqualTo(leader.id());
        assertThat(leader.elector().term().epoch()).isEqualTo(1);
        assertThat(db.electionSessions()).hasSize(n);
        assertThat(leaderEvents(db)).isEqualTo(1);
    }

    // ---- 2. Leader connection killed ----

    @Test
    void killedLeaderConnectionHandsOverWithinOneProbeAndOneAcquireInterval() throws Exception {
        Db db = database();
        List<Replica> all = startTogether(db, 2);
        Replica leader = awaitSingleLeader(all, SLACK);
        Replica other = all.get(all.get(0) == leader ? 1 : 0);
        Term first = leader.elector().term();

        long killedAt = System.nanoTime();
        assertThat(db.terminate(leader.id())).isEqualTo(1);

        Duration lost = await("onLost on the old leader", PROBE.plus(SLACK),
                () -> !leader.recorder().losses().isEmpty());
        assertThat(leader.recorder().losses().getFirst().reason()).isEqualTo(LossReason.CONNECTION);
        assertThat(first.isCurrent()).isFalse();
        await("a new term", ACQUIRE.plus(SLACK).plus(PROBE), () -> db.epoch() == 2);
        Replica next = awaitSingleLeader(all, SLACK);
        log.info("Connection kill: onLost after {} ms, new term (epoch 2 on {}) after {} ms", lost.toMillis(),
                next.id(), Duration.ofNanos(System.nanoTime() - killedAt).toMillis());
        assertThat(next.elector().term().epoch()).isEqualTo(2);
        assertThat(leaderEvents(db)).isEqualTo(2);
        assertThat(db.lockHolders()).containsExactly(next.id());
        // The old leader competes again: it is in the session list either way.
        await("both replicas connected", SLACK.multipliedBy(2), () -> db.electionSessions().size() == 2);
        assertThat(other.elector().isRunning()).isTrue();
    }

    // ---- 3. Graceful stop ----

    @Test
    void gracefulStopHandsOverWithinOneAcquireInterval() throws Exception {
        Db db = database();
        List<Replica> all = startTogether(db, 2);
        Replica leader = awaitSingleLeader(all, SLACK);
        Replica other = all.get(all.get(0) == leader ? 1 : 0);

        long stoppedAt = System.nanoTime();
        leader.elector().stop();
        assertThat(leader.recorder().losses()).singleElement()
                .satisfies(loss -> assertThat(loss.reason()).isEqualTo(LossReason.SHUTDOWN));
        await("the other replica to lead", ACQUIRE.plus(SLACK), () -> other.elector().isLeader());
        log.info("Graceful stop: takeover after {} ms", Duration.ofNanos(System.nanoTime() - stoppedAt).toMillis());
        assertThat(db.electionSessions()).containsExactly(other.id());
        assertThat(db.epoch()).isEqualTo(2);
    }

    // ---- 4. Silent leader ----

    @Test
    void silentLeaderStopsActingBeforeTheServerReleasesItsLock() throws Exception {
        Db db = database();
        List<Replica> all = startTogether(db, 3);
        Replica leader = awaitSingleLeader(all, SLACK);
        List<Replica> others = all.stream().filter(r -> r != leader).toList();
        Term term = leader.elector().term();
        AtomicLong newTermAt = new AtomicLong();
        others.forEach(r -> r.recorder().changes.clear());

        long frozenAt = System.nanoTime();
        leader.elector().suspendProbes(true);

        Duration demoted = await("the silent leader's term to stop being current", DEMOTE.plus(SLACK),
                () -> !term.isCurrent());
        long demotedAt = System.nanoTime();
        // Demoted by its own clock, not by a loss: the session (and the lock) are still there.
        assertThat(term.hasEnded()).isFalse();
        assertThat(leader.recorder().losses()).isEmpty();
        assertThat(db.lockHolders()).containsExactly(leader.id());
        assertThat(others).noneMatch(r -> r.elector().isLeader());
        assertThat(demoted).isGreaterThanOrEqualTo(DEMOTE.minus(PROBE).minusMillis(100));

        await("another replica to lead", SESSION.plus(ACQUIRE).plus(SLACK), () -> {
            boolean any = others.stream().anyMatch(r -> r.elector().isLeader());
            if (any) {
                newTermAt.compareAndSet(0, System.nanoTime());
            }
            return any;
        });
        Duration takeover = Duration.ofNanos(newTermAt.get() - frozenAt);
        log.info("Silent leader: demoted after {} ms, new term after {} ms (session timeout {} ms)",
                demoted.toMillis(), takeover.toMillis(), SESSION.toMillis());
        // The order: the old term stopped being current before the new one began.
        assertThat(demotedAt).isLessThan(newTermAt.get());
        assertThat(takeover).isGreaterThanOrEqualTo(SESSION.minus(PROBE).minusMillis(100));
        assertThat(db.epoch()).isEqualTo(2);

        leader.elector().suspendProbes(false);
        await("onLost after the probes resume", PROBE.plus(SLACK), () -> !leader.recorder().losses().isEmpty());
        assertThat(leader.recorder().losses().getFirst().reason()).isEqualTo(LossReason.CONNECTION);
        assertThat(term.isCurrent()).isFalse();
        Thread.sleep(ACQUIRE.multipliedBy(3).toMillis());
        assertThat(current(all)).hasSize(1).doesNotContain(leader);
    }

    // ---- 5. Every session terminated (a database restart, as clients see it) ----

    @Test
    void everySessionTerminatedAtOnceEndsWithExactlyOneLeader() throws Exception {
        Db db = database();
        List<Replica> all = startTogether(db, 3);
        awaitSingleLeader(all, SLACK);
        assertThat(db.epoch()).isEqualTo(1);

        int terminated = db.jdbc().queryForObject("""
                SELECT count(*) FILTER (WHERE pg_terminate_backend(pid))::int FROM pg_stat_activity
                WHERE datname = ? AND starts_with(application_name, 'flowyard-control/')""", Integer.class, db.name());
        assertThat(terminated).isEqualTo(3);

        await("every replica reconnected", SLACK.multipliedBy(3), () -> db.electionSessions().size() == 3);
        Replica leader = awaitSingleLeader(all, SLACK.multipliedBy(2));
        Thread.sleep(ACQUIRE.multipliedBy(4).toMillis());
        assertThat(current(all)).containsExactly(leader);
        assertThat(db.epoch()).isEqualTo(2);
        assertThat(db.lockHolders()).containsExactly(leader.id());
    }

    // ---- 6. Deposed ----

    @Test
    void leaderStepsDownWhenAForeignSessionChangesTheEpoch() throws Exception {
        Db db = database();
        List<Replica> all = startTogether(db, 2);
        Replica leader = awaitSingleLeader(all, SLACK);
        Term term = leader.elector().term();

        db.jdbc().update("UPDATE control_plane_leader SET epoch = epoch + 10, instance_id = 'foreign' WHERE id = 1");

        await("the leader to step down", PROBE.plus(SLACK), () -> !leader.recorder().losses().isEmpty());
        assertThat(leader.recorder().losses().getFirst().reason()).isEqualTo(LossReason.DEPOSED);
        assertThat(term.isCurrent()).isFalse();
        // Its connection was closed (releasing the lock); some replica starts the next term.
        Replica next = awaitSingleLeader(all, SLACK.multipliedBy(2));
        assertThat(next.elector().term().epoch()).isEqualTo(12);
    }

    // ---- 7. Timing validation and the constant term ----

    @Test
    void refusedTimingCombinationsFailStartup() {
        Duration s = Duration.ofSeconds(1);
        assertThatThrownBy(() -> new LeaderProperties(true, s, Duration.ofMillis(199), Duration.ofSeconds(4),
                Duration.ofSeconds(6))).hasMessageContaining("probe-interval");
        assertThatThrownBy(() -> new LeaderProperties(true, s, s, Duration.ofMillis(2999), Duration.ofSeconds(6)))
                .hasMessageContaining("demote-after");
        assertThatThrownBy(() -> new LeaderProperties(true, s, s, Duration.ofSeconds(4), Duration.ofMillis(4999)))
                .hasMessageContaining("session-timeout");
        assertThatThrownBy(() -> new LeaderProperties(true, Duration.ofSeconds(6), s, Duration.ofSeconds(4),
                Duration.ofSeconds(6))).hasMessageContaining("acquire-interval");
        assertThat(LeaderProperties.defaults().socketTimeoutSeconds()).isEqualTo(3);

        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ConfigurationPropertiesAutoConfiguration.class))
                .withUserConfiguration(BindLeaderProperties.class);
        runner.run(context -> assertThat(context.getBean(LeaderProperties.class))
                .isEqualTo(LeaderProperties.defaults()));
        for (String[] refused : List.of(
                new String[] {"flowyard.leader.probe-interval=100ms"},
                new String[] {"flowyard.leader.demote-after=2s"},
                new String[] {"flowyard.leader.session-timeout=4500ms"},
                new String[] {"flowyard.leader.acquire-interval=6s"},
                new String[] {"flowyard.leader.demote-after=7s"})) {
            runner.withPropertyValues(refused).run(context -> assertThat(context).hasFailed());
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(LeaderProperties.class)
    static class BindLeaderProperties {
    }

    @Test
    void disabledElectionIsAConstantTerm() {
        Recorder recorder = new Recorder();
        StaticLeadership leadership = new StaticLeadership("solo", List.of(recorder));
        leadership.start();
        Term term = leadership.term();
        assertThat(term.epoch()).isZero();
        assertThat(term.isCurrent()).isTrue();
        assertThat(leadership.isLeader()).isTrue();
        assertThat(recorder.acquisitions()).hasSize(1);
        leadership.stop();
        assertThat(term.isCurrent()).isFalse();
        assertThat(recorder.losses()).singleElement()
                .satisfies(loss -> assertThat(loss.reason()).isEqualTo(LossReason.SHUTDOWN));
    }

    @Test
    void instanceIdsAreValidated() {
        assertThat(InstanceId.resolve("api-1.example").value()).isEqualTo("api-1.example");
        assertThat(InstanceId.resolve(null).value()).matches("[A-Za-z0-9._-]{1,40}");
        assertThatThrownBy(() -> InstanceId.resolve("bad id")).hasMessageContaining("FLOWYARD_INSTANCE_ID");
        assertThatThrownBy(() -> InstanceId.resolve("x".repeat(41))).hasMessageContaining("40");
    }
}
