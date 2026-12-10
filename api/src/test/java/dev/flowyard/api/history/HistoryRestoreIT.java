package dev.flowyard.api.history;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.Properties;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

/**
 * ADR 0009 test 4, logical restore: a dump with unsequenced inbox rows, pending rows and a high {@code staged_xid}
 * restored into a fresh cluster with a lower xid counter. The API's lineage check rebases; afterwards new writers'
 * entries are staged and sequenced after the imported ones, nothing skipped or merged.
 */
@Timeout(300)
class HistoryRestoreIT {

    @Test
    void aLogicalRestoreIsRebasedBeforeNewWritersAreSequenced() throws Exception {
        UUID run;
        Path dump = Files.createTempFile("history", ".sql");
        try (HistoryDb source = HistoryDb.create()) {
            run = source.bareRun(1_000_000);
            new HistoryLineage(source.client, source.tx, HistoryProperties.defaults()).check();
            // Sequenced part, then an unsequenced tail: three transactions, two of them staged as pending rows.
            try (Connection c = source.connect()) {
                HistoryDb.append(c, run, "old1");
            }
            source.settle();
            for (String marker : new String[] {"old2", "old3", "old4"}) {
                try (Connection c = source.connect()) {
                    c.setAutoCommit(false);
                    HistoryDb.append(c, run, marker);
                    c.commit();
                }
            }
            JdbcTemplate admin = source.admin();
            // Burn xids so that the source cluster's counter is far above a fresh one's.
            for (int i = 0; i < 3000; i++) {
                admin.queryForObject("SELECT pg_current_xact_id()::text", String.class);
            }
            admin.update("""
                    INSERT INTO run_history_pending (run_id, last_id, xid, entries)
                    SELECT run_id, max(id), xid, count(*) FROM run_history_inbox
                    WHERE run_id = ? AND data ->> 'marker' IN ('old2', 'old3') GROUP BY run_id, xid""", run);
            admin.update("UPDATE run_history_meta SET staged_xid = pg_current_xact_id() WHERE run_id = ?", run);
            assertThat(admin.queryForObject("SELECT count(*) FROM run_history_inbox WHERE run_id = ?", Long.class,
                    run)).isEqualTo(3);
            var result = HistoryDb.POSTGRES.execInContainer("pg_dump", "-U", HistoryDb.POSTGRES.getUsername(),
                    "-d", source.name, "--no-acl", "-f", "/tmp/history.sql");
            assertThat(result.getExitCode()).as(result.getStderr()).isZero();
            HistoryDb.POSTGRES.copyFileFromContainer("/tmp/history.sql", dump.toString());
        }
        try (PostgreSQLContainer<?> fresh = new PostgreSQLContainer<>("postgres:16-alpine")) {
            fresh.start();
            try (HikariDataSource su = HistoryDb.pool(fresh.getJdbcUrl(), fresh.getUsername(), fresh.getPassword(),
                    1)) {
                JdbcTemplate admin = new JdbcTemplate(su);
                admin.execute("CREATE ROLE flowyard_owner LOGIN PASSWORD '" + HistoryDb.OWNER_PASSWORD + "'");
                admin.execute("CREATE ROLE flowyard_app LOGIN PASSWORD '" + HistoryDb.APP_PASSWORD + "'");
                admin.execute("CREATE DATABASE restored OWNER flowyard_owner");
            }
            fresh.copyFileToContainer(MountableFile.forHostPath(dump), "/tmp/history.sql");
            var restore = fresh.execInContainer("psql", "-v", "ON_ERROR_STOP=1", "-U", fresh.getUsername(), "-d",
                    "restored", "-q", "-f", "/tmp/history.sql");
            assertThat(restore.getExitCode()).as(restore.getStderr()).isZero();
            String url = fresh.getJdbcUrl().replace("/" + fresh.getDatabaseName(), "/restored");
            try (HikariDataSource su = HistoryDb.pool(url, fresh.getUsername(), fresh.getPassword(), 1)) {
                JdbcTemplate admin = new JdbcTemplate(su);
                admin.execute("GRANT USAGE ON SCHEMA public TO flowyard_app");
                admin.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO flowyard_app");
                admin.execute("GRANT USAGE ON ALL SEQUENCES IN SCHEMA public TO flowyard_app");
                long freshXid = Long.parseLong(admin.queryForObject("SELECT pg_current_xact_id()::text",
                        String.class));
                long staged = Long.parseLong(admin.queryForObject("SELECT staged_xid::text FROM run_history_meta "
                        + "WHERE run_id = ?", String.class, run));
                assertThat(freshXid).as("the fresh cluster's xids are below the imported cursor").isLessThan(staged);
            }
            try (HikariDataSource app = HistoryDb.pool(url, "flowyard_app", HistoryDb.APP_PASSWORD, 4)) {
                JdbcClient client = JdbcClient.create(app);
                HistoryLineage lineage = new HistoryLineage(client,
                        new TransactionTemplate(new DataSourceTransactionManager(app)), HistoryProperties.defaults());
                assertThat(lineage.check()).as("the start after the restore rebases").isTrue();
                assertThat(lineage.check()).as("and only once").isFalse();
                try (Connection c = app.getConnection()) {
                    c.setAutoCommit(false);
                    HistoryDb.append(c, run, "new1");
                    c.commit();
                    HistoryDb.append(c, run, "new2");
                    c.commit();
                }
                HistorySequencer sequencer = new HistorySequencer(() -> {
                    Properties p = new Properties();
                    p.setProperty("user", "flowyard_app");
                    p.setProperty("password", HistoryDb.APP_PASSWORD);
                    return DriverManager.getConnection(url, p);
                }, HistoryProperties.defaults(), new HistoryMetrics(new SimpleMeterRegistry()));
                sequencer.settle(Duration.ofSeconds(30));
                sequencer.close();
                assertThat(JdbcClient.create(app).sql("SELECT tx || ':' || (data ->> 'marker') FROM run_history "
                        + "WHERE run_id = :r ORDER BY seq").param("r", run).query(String.class).list())
                        .containsExactly("1:old1", "2:old2", "3:old3", "4:old4", "5:new1", "6:new2");
            }
        } finally {
            Files.deleteIfExists(dump);
        }
    }
}
