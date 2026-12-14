package dev.flowyard.worker.exec;

import static org.assertj.core.api.Assertions.assertThat;

import dev.flowyard.worker.chaos.ChaosCommandPoller;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The worker's chaos poller: presence reports, single-use halt commands, expiry and a failing database. */
class ChaosCommandPollerIT extends ExecutionIT {

    private final List<Integer> halts = new CopyOnWriteArrayList<>();

    private ChaosCommandPoller poller(String workerId) {
        return new ChaosCommandPoller(workerId, DATA_SOURCE::getConnection, halts::add, Duration.ofMillis(50),
                Duration.ofSeconds(5));
    }

    private void command(String workerId, UUID incarnation, String expiresIn) {
        jdbc.update("INSERT INTO chaos_command (worker_id, incarnation, kind, expires_at) "
                + "VALUES (?, ?, 'halt', now() + ?::interval)", workerId, incarnation, expiresIn);
    }

    @AfterEach
    void clearChaosTables() {
        jdbc.update("DELETE FROM chaos_command");
        jdbc.update("DELETE FROM chaos_worker");
    }

    @Test
    void reportsPresenceAndHaltsOnceOnItsOwnLiveCommand() {
        ChaosCommandPoller poller = poller("p-victim");
        poller.pollOnce();
        assertThat(halts).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chaos_worker WHERE worker_id = 'p-victim' "
                + "AND incarnation = ? AND last_seen > now() - interval '5 seconds'", Long.class,
                poller.incarnation())).isEqualTo(1);

        command("p-other", UUID.randomUUID(), "30 seconds");
        poller.pollOnce();
        assertThat(halts).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chaos_command WHERE worker_id = 'p-other'",
                Long.class)).isEqualTo(1);

        command("p-victim", poller.incarnation(), "30 seconds");
        poller.pollOnce();
        assertThat(halts).containsExactly(ChaosCommandPoller.HALT_STATUS);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chaos_command WHERE worker_id = 'p-victim'",
                Long.class)).isZero();
        poller.pollOnce();
        assertThat(halts).hasSize(1);
    }

    @Test
    void aCommandForAnotherIncarnationOfTheSameWorkerIdIsDroppedWithoutHalting() {
        ChaosCommandPoller previous = poller("p-restarted");
        ChaosCommandPoller restarted = poller("p-restarted");
        assertThat(restarted.incarnation()).isNotEqualTo(previous.incarnation());
        command("p-restarted", previous.incarnation(), "30 seconds");
        restarted.pollOnce();
        assertThat(halts).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chaos_command", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT incarnation FROM chaos_worker WHERE worker_id = 'p-restarted'",
                UUID.class)).isEqualTo(restarted.incarnation());
    }

    @Test
    void aWorkerWithAPendingKillDoesNotReportItselfAgain() {
        ChaosCommandPoller poller = poller("p-doomed");
        command("p-doomed", poller.incarnation(), "30 seconds");
        poller.pollOnce();
        assertThat(halts).containsExactly(ChaosCommandPoller.HALT_STATUS);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chaos_worker WHERE worker_id = 'p-doomed'",
                Long.class)).isZero();
    }

    /** The report waits for the row the kill is deleting, then writes it again: it could not see the command. */
    @Test
    void aReportThatOverlapsTheKillDoesNotLeaveTheHaltedWorkerListed() throws Exception {
        ChaosCommandPoller poller = new ChaosCommandPoller("p-overlap", DATA_SOURCE::getConnection, halts::add,
                Duration.ofMillis(50), Duration.ZERO);
        poller.pollOnce();
        Thread report;
        try (var kill = DATA_SOURCE.getConnection()) {
            kill.setAutoCommit(false);
            try (var statement = kill.createStatement()) {
                statement.executeUpdate("DELETE FROM chaos_worker WHERE worker_id = 'p-overlap'");
                statement.executeUpdate("INSERT INTO chaos_command (worker_id, incarnation, kind, expires_at) VALUES "
                        + "('p-overlap', '" + poller.incarnation() + "', 'halt', now() + interval '30 seconds')");
                report = Thread.ofPlatform().start(poller::pollOnce);
                long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
                while (jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' "
                        + "AND query LIKE '%chaos_worker%'", Long.class) == 0 && System.nanoTime() < until) {
                    Thread.sleep(10);
                }
                kill.commit();
            } finally {
                kill.setAutoCommit(true);
            }
        }
        report.join();
        assertThat(halts).isEmpty();

        poller.pollOnce();
        assertThat(halts).containsExactly(ChaosCommandPoller.HALT_STATUS);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chaos_worker WHERE worker_id = 'p-overlap'",
                Long.class)).isZero();
    }

    @Test
    void anExpiredCommandIsDroppedWithoutHalting() {
        ChaosCommandPoller poller = poller("p-late");
        command("p-late", poller.incarnation(), "-1 second");
        poller.pollOnce();
        assertThat(halts).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chaos_command", Long.class)).isZero();
    }

    @Test
    void aFailingDatabaseIsSurvivedAndTheNextPollReconnects() {
        AtomicInteger opens = new AtomicInteger();
        ChaosCommandPoller poller = new ChaosCommandPoller("p-flaky", () -> {
            if (opens.incrementAndGet() == 1) {
                throw new SQLException("connection refused");
            }
            return DATA_SOURCE.getConnection();
        }, halts::add, Duration.ofMillis(50), Duration.ofSeconds(5));
        poller.pollOnce();
        command("p-flaky", poller.incarnation(), "30 seconds");
        poller.pollOnce();
        assertThat(opens).hasValue(2);
        assertThat(halts).containsExactly(ChaosCommandPoller.HALT_STATUS);
    }
}
