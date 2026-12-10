package dev.flowyard.api.history;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Properties;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.Testcontainers;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

/** ADR 0009 test 4: the premises of the settling rule. */
@Timeout(300)
class HistoryPremisesIT {

    private HistoryDb db;

    @BeforeEach
    void setUp() {
        db = HistoryDb.create();
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    private Connection superuser(String database) throws SQLException {
        String url = HistoryDb.POSTGRES.getJdbcUrl().replace("/" + HistoryDb.POSTGRES.getDatabaseName(),
                "/" + database);
        return DriverManager.getConnection(url, HistoryDb.POSTGRES.getUsername(), HistoryDb.POSTGRES.getPassword());
    }

    private static void exec(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    /** Takes a mark and reports whether it is ripe after a short wait. */
    private boolean ripeSoon(HistorySequencer sequencer, HistorySequencer.Mark mark) throws Exception {
        for (int i = 0; i < 20; i++) {
            HistorySequencer.Mark current = sequencer.ripen();
            if (current != null && current.n() >= mark.n()) {
                return true;
            }
            Thread.sleep(25);
        }
        return false;
    }

    @Test
    void aMarkWaitsForWritersOnOtherConnectionsAndDatabasesAndForPreparedTransactions() throws Exception {
        HistorySequencer sequencer = db.sequencer();
        // Another connection of this database.
        try (Connection other = db.connect()) {
            other.setAutoCommit(false);
            exec(other, "SELECT pg_current_xact_id()");
            HistorySequencer.Mark mark = sequencer.takeMark();
            assertThat(ripeSoon(sequencer, mark)).isFalse();
            other.commit();
            assertThat(ripeSoon(sequencer, mark)).isTrue();
        }
        // Another database of the cluster.
        try (Connection other = superuser(HistoryDb.POSTGRES.getDatabaseName())) {
            other.setAutoCommit(false);
            exec(other, "SELECT pg_current_xact_id()");
            HistorySequencer.Mark mark = sequencer.takeMark();
            assertThat(ripeSoon(sequencer, mark)).isFalse();
            other.rollback();
            assertThat(ripeSoon(sequencer, mark)).isTrue();
        }
        // Prepared transactions survive their session; COMMIT PREPARED and ROLLBACK PREPARED release the mark.
        for (String end : new String[] {"COMMIT PREPARED", "ROLLBACK PREPARED"}) {
            String gid = "h" + UUID.randomUUID().toString().substring(0, 8);
            try (Connection other = superuser(db.name)) {
                other.setAutoCommit(false);
                exec(other, "SELECT pg_current_xact_id()");
                exec(other, "PREPARE TRANSACTION '" + gid + "'");
            }
            HistorySequencer.Mark mark = sequencer.takeMark();
            assertThat(ripeSoon(sequencer, mark)).as("held by the prepared transaction").isFalse();
            try (Connection other = superuser(db.name)) {
                exec(other, end + " '" + gid + "'");
            }
            assertThat(ripeSoon(sequencer, mark)).as("after " + end).isTrue();
        }
    }

    @Test
    void anAppendHasItsXidBeforeItsIdAndTheMarkDrawsVBeforeN() throws Exception {
        UUID run = db.bareRun(1_000_000);
        HistorySequencer sequencer = db.sequencer();
        HistorySequencer.Mark mark = sequencer.takeMark();
        try (Connection c = db.connect()) {
            c.setAutoCommit(false);
            long id = HistoryDb.append(c, run, "x");   // the transaction's first write
            long xid;
            try (var rs = c.createStatement().executeQuery("SELECT pg_current_xact_id()::text")) {
                rs.next();
                xid = Long.parseLong(rs.getString(1));
            }
            c.commit();
            assertThat(xid).isGreaterThan(mark.n());
            assertThat(id).as("L2: a transaction with xid > N draws ids above V").isGreaterThan(mark.v());
        }
        // The mutant order (N before V) admits a transaction with xid > N and an id below V: L2 would not hold.
        try (Connection markConn = db.connect(); Connection writer = db.connect()) {
            long n;
            try (var rs = markConn.createStatement().executeQuery("SELECT pg_current_xact_id()::text")) {
                rs.next();
                n = Long.parseLong(rs.getString(1));
            }
            writer.setAutoCommit(false);
            long id = HistoryDb.append(writer, run, "late");
            long v;
            try (var rs = markConn.createStatement().executeQuery("SELECT nextval('run_history_inbox_id_seq')")) {
                rs.next();
                v = rs.getLong(1);
            }
            writer.commit();
            long writerXid = db.jdbc.queryForObject("SELECT xid::text FROM run_history_inbox WHERE id = ?",
                    String.class, id).transform(Long::parseLong);
            assertThat(writerXid).isGreaterThan(n);
            assertThat(id).as("the interleaving that breaks a mark drawn N first").isLessThan(v);
        }
    }

    @Test
    void marksDieWithTheConnection() throws Exception {
        HistorySequencer sequencer = db.sequencer();
        try (Connection open = db.connect()) {
            open.setAutoCommit(false);
            exec(open, "SELECT pg_current_xact_id()");
            sequencer.takeMark();
            sequencer.takeMark();
            assertThat(sequencer.pendingMarks()).isEqualTo(2);
            sequencer.close();
            assertThat(sequencer.pendingMarks()).isZero();
            assertThat(sequencer.current()).isNull();
            open.rollback();
        }
    }

    @Test
    void savepointsBelongToTheOuterTransaction() throws Exception {
        UUID run = db.bareRun(1_000_000);
        try (Connection c = db.connect()) {
            c.setAutoCommit(false);
            exec(c, "SAVEPOINT s");
            HistoryDb.append(c, run, "released");
            exec(c, "RELEASE SAVEPOINT s");
            c.rollback();
            HistoryDb.append(c, run, "outer1");
            exec(c, "SAVEPOINT s");
            HistoryDb.append(c, run, "inner");
            exec(c, "ROLLBACK TO SAVEPOINT s");
            HistoryDb.append(c, run, "outer2");
            c.commit();
        }
        db.settle();
        assertThat(db.markers(run)).containsExactly("1:outer1", "1:outer2");
    }

    /** A sequencer pointed at a hot standby cannot take a mark: it moves nothing and counts failures. */
    @Test
    void aSequencerOnAHotStandbyMovesNothingAndCountsFailures() throws Exception {
        try (Connection admin = superuser(db.name)) {
            exec(admin, "SELECT 1");
        }
        int port = HistoryDb.POSTGRES.getMappedPort(5432);
        HistoryDb.POSTGRES.execInContainer("sh", "-c",
                "echo 'host replication all all trust' >> /var/lib/postgresql/data/pg_hba.conf");
        try (Connection admin = superuser(HistoryDb.POSTGRES.getDatabaseName())) {
            exec(admin, "SELECT pg_reload_conf()");
        }
        Testcontainers.exposeHostPorts(port);
        UUID run = db.bareRun(1_000_000);
        try (Connection c = db.connect()) {
            HistoryDb.append(c, run, "before");
        }
        try (GenericContainer<?> standby = new GenericContainer<>("postgres:16-alpine")
                .withEnv("PGPASSWORD", HistoryDb.POSTGRES.getPassword())
                .withCreateContainerCmdModifier(cmd -> cmd.withEntrypoint("sh", "-c",
                        "mkdir -p /tmp/pg && chown postgres /tmp/pg && chmod 700 /tmp/pg && "
                                + "su-exec postgres pg_basebackup -h host.testcontainers.internal -p " + port
                                + " -U " + HistoryDb.POSTGRES.getUsername() + " -D /tmp/pg -R -X stream && "
                                + "exec su-exec postgres postgres -D /tmp/pg -c hot_standby=on -c max_connections=300 -c max_prepared_transactions=20"))
                .withExposedPorts(5432)
                .withLogConsumer(frame -> System.out.print("standby: " + frame.getUtf8String()))
                .waitingFor(Wait.forLogMessage(".*database system is ready to accept read.only connections.*", 1)
                        .withStartupTimeout(Duration.ofSeconds(300)))) {
            standby.start();
            String url = "jdbc:postgresql://" + standby.getHost() + ":" + standby.getMappedPort(5432) + "/" + db.name;
            HistoryMetrics metrics = new HistoryMetrics(new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
            HistorySequencer onStandby = new HistorySequencer(() -> {
                Properties p = new Properties();
                p.setProperty("user", "flowyard_app");
                p.setProperty("password", HistoryDb.APP_PASSWORD);
                return DriverManager.getConnection(url, p);
            }, HistoryProperties.defaults(), metrics);
            for (int i = 0; i < 3; i++) {
                onStandby.pass(() -> true);
            }
            onStandby.close();
            assertThat(metrics.failureCount()).isGreaterThanOrEqualTo(3);
        }
        assertThat(db.markers(run)).isEmpty();
        db.settle();
        assertThat(db.markers(run)).containsExactly("1:before");
    }

    @SuppressWarnings("unused")
    private static JdbcTemplate template(HikariDataSource ds) {
        return new JdbcTemplate(ds);
    }
}
