package dev.flowyard.api.leader;

import static dev.flowyard.api.leader.TestDatabases.await;
import static org.assertj.core.api.Assertions.assertThat;

import dev.flowyard.api.FlowyardApiApplication;
import dev.flowyard.api.leader.TestDatabases.Db;
import dev.flowyard.api.observability.StateGauges;
import dev.flowyard.api.scheduler.ExecutionSweeper;
import dev.flowyard.api.scheduler.LeaseReaperJob;
import dev.flowyard.api.events.OutboxCleaner;
import dev.flowyard.api.workers.WorkerRegistryCleaner;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * A leader and a standby as two real application contexts on one database (ADR 0007, test 10): only the leader
 * reclaims, sweeps, deletes outbox rows and old worker rows and exports the database gauges; the standby's scrape
 * has no {@code flowyard_tasks} series but still the outbox age. After the leader stops, the roles are swapped and the
 * new leader's first passes run at once (the gauge loop's interval is one hour, so only the term's first pass can
 * explain a refresh).
 */
@Timeout(180)
class StandbyIT {

    private static final Logger log = LoggerFactory.getLogger(StandbyIT.class);

    private final List<ConfigurableApplicationContext> contexts = new ArrayList<>();
    private Db db;

    @AfterEach
    void stop() {
        contexts.forEach(ConfigurableApplicationContext::close);
        if (db != null) {
            db.close();
        }
    }

    private ConfigurableApplicationContext replica(String id) {
        List<String> properties = new ArrayList<>(db.springProperties());
        properties.addAll(List.of(
                "server.port=0",
                "flowyard.management.port=0",
                "flowyard.instance-id=" + id,
                "flowyard.security.api-token=standby-test-operator-token-0123456789",
                "flowyard.leader.acquire-interval=200ms",
                "flowyard.leader.probe-interval=200ms",
                "flowyard.leader.demote-after=1400ms",
                "flowyard.leader.session-timeout=2400ms",
                "flowyard.scheduler.reaper-interval=200ms",
                "flowyard.scheduler.sweep-interval=200ms",
                "flowyard.metrics.refresh-interval=1h",
                "flowyard.metrics.terminal-refresh-interval=1h",
                "flowyard.events.outbox-retention=0s",
                "flowyard.events.outbox-cleanup-interval=2s"));
        ConfigurableApplicationContext context = new SpringApplicationBuilder(FlowyardApiApplication.class)
                .run(properties.stream().map(p -> "--" + p).toArray(String[]::new));
        contexts.add(context);
        return context;
    }

    private static String scrape(ConfigurableApplicationContext context) {
        return context.getBean(PrometheusMeterRegistry.class).scrape();
    }

    private static LoopPasses passes(ConfigurableApplicationContext context) {
        return context.getBean(LoopPasses.class);
    }

    private static boolean leads(ConfigurableApplicationContext context) {
        return context.getBean(Leadership.class).isLeader();
    }

    @Test
    void onlyTheLeaderDoesTheSingletonWorkAndTheStandbyTakesOverAtOnce() throws Exception {
        db = TestDatabases.create();
        ConfigurableApplicationContext a = replica("replica-a");
        assertThat(leads(a)).as("a single replica leads within its first attempt").isTrue();
        ConfigurableApplicationContext b = replica("replica-b");
        assertThat(leads(b)).isFalse();

        // Expired leases keep arriving while both replicas run: only the leader may reclaim them.
        List<UUID> runs = new ArrayList<>();
        for (int wave = 0; wave < 5; wave++) {
            runs.add(Fixtures.expiredLeases(db.jdbc(), 4, 3));
            Thread.sleep(300);
        }
        await("every expired lease reclaimed", Duration.ofSeconds(10), () -> db.jdbc().queryForObject(
                "SELECT count(*) FROM task_instance WHERE state = 'RUNNING'", Long.class) == 0);
        // Repairable runs keep arriving too: only the leader may sweep them (20 repairs: 10 finished, 10 promoted).
        List<UUID> repairable = new ArrayList<>();
        for (int wave = 0; wave < 5; wave++) {
            repairable.addAll(Fixtures.repairableRuns(db.jdbc(), 4));
            Thread.sleep(300);
        }
        await("every run repaired", Duration.ofSeconds(10), () -> repairable.stream().allMatch(run ->
                db.jdbc().queryForObject("SELECT state = 'SUCCEEDED' OR EXISTS (SELECT 1 FROM task_instance t "
                        + "WHERE t.run_id = run.id AND t.task_key = 'b' AND t.state = 'READY') FROM run WHERE id = ?",
                        Boolean.class, run)));
        db.jdbc().update("INSERT INTO event_outbox (payload) VALUES ('{\"type\":\"standby-test\"}')");
        await("the outbox row deleted", Duration.ofSeconds(15), () -> db.jdbc().queryForObject(
                "SELECT count(*) FROM event_outbox WHERE payload LIKE '%standby-test%'", Long.class) == 0);

        String leaderScrape = scrape(a);
        String standbyScrape = scrape(b);
        assertThat(leaderScrape).contains("flowyard_reaper_reclaimed_total 20.0")
                .contains("flowyard_sweep_repairs_total 20.0")
                .contains("flowyard_tasks{state=\"READY\"}")
                .contains("flowyard_workers{worker_kind=\"java\"} 0.0")
                .contains("flowyard_leader{instance_id=\"replica-a\"} 1.0")
                .contains("flowyard_leader_epoch 1.0");
        assertThat(standbyScrape).contains("flowyard_reaper_reclaimed_total 0.0")
                .contains("flowyard_sweep_repairs_total 0.0")
                .doesNotContain("flowyard_tasks{")
                .doesNotContain("flowyard_runs{")
                .doesNotContain("flowyard_dead_letters ")
                .doesNotContain("flowyard_workers{")
                .contains("flowyard_events_outbox_oldest_seconds")
                .contains("flowyard_leader{instance_id=\"replica-b\"} 0.0")
                .contains("flowyard_leader_epoch 0.0");
        for (String loop : List.of(LeaseReaperJob.LOOP, ExecutionSweeper.LOOP, StateGauges.LOOP, OutboxCleaner.LOOP,
                WorkerRegistryCleaner.LOOP)) {
            assertThat(passes(a).lastPassMillis(loop)).as("leader loop %s", loop).isPositive();
            assertThat(passes(b).lastPassMillis(loop)).as("standby loop %s", loop).isZero();
        }
        assertThat(leaderScrape).contains("flowyard_leader_loop_last_pass_timestamp_seconds{loop=\"reaper\"}");
        assertThat(standbyScrape).doesNotContain("flowyard_leader_loop_last_pass_timestamp_seconds{");

        // One live worker and one nobody heard of for hours: the new leader's first passes count and delete them.
        db.jdbc().update("""
                INSERT INTO worker_process (incarnation, worker_id, kind, handlers, concurrency, report_millis,
                                            started_at, last_seen)
                VALUES (gen_random_uuid(), 'standby-live', 'java', '{echo}', 1, 600000, now(), now()),
                       (gen_random_uuid(), 'standby-old', 'java', '{echo}', 1, 1000, now() - interval '3 hours',
                        now() - interval '2 hours')""");

        // Takeover: the leader stops; the standby leads and its first passes run at once.
        long stoppedAtMillis = System.currentTimeMillis();
        a.close();
        Duration takeover = await("the standby to lead", Duration.ofSeconds(3), () -> leads(b));
        log.info("Standby took over {} ms after the leader's context closed", takeover.toMillis());
        await("the new leader's first passes", Duration.ofSeconds(3), () -> List.of(LeaseReaperJob.LOOP,
                ExecutionSweeper.LOOP, StateGauges.LOOP, WorkerRegistryCleaner.LOOP).stream().allMatch(loop ->
                passes(b).lastPassMillis(loop) >= stoppedAtMillis));
        assertThat(db.jdbc().queryForList("SELECT worker_id FROM worker_process", String.class))
                .containsExactly("standby-live");
        assertThat(scrape(b)).contains("flowyard_tasks{state=\"READY\"}")
                .contains("flowyard_workers{worker_kind=\"java\"} 1.0")
                .contains("flowyard_leader{instance_id=\"replica-b\"} 1.0")
                .contains("flowyard_leader_epoch 2.0")
                .contains("flowyard_leader_acquisitions_total 1.0");
        assertThat(db.electionSessions()).containsExactly("replica-b");
    }
}
