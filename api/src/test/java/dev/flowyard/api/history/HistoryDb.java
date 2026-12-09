package dev.flowyard.api.history;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import dev.flowyard.api.run.RunCreator;
import dev.flowyard.api.run.RunRepository;
import dev.flowyard.api.run.RunService;
import dev.flowyard.api.web.JsonSupport;
import dev.flowyard.api.workflow.LimitsProperties;
import dev.flowyard.api.workflow.WorkflowRepository;
import dev.flowyard.api.workflow.WorkflowService;
import dev.flowyard.common.execution.RunCancellation;
import dev.flowyard.common.workflow.BuiltInHandlers;
import dev.flowyard.common.workflow.WorkflowValidator;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * A fresh database per test on one PostgreSQL 16 container with the roles of {@code scripts/db/init-roles.sh}:
 * migrated as {@code flowyard_owner}, used as {@code flowyard_app} (ADR 0009, "Tests that must exist"). Prepared
 * transactions are enabled for the mark premises. Builds the plain objects the history tests use.
 */
public final class HistoryDb implements AutoCloseable {

    public static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withCommand("postgres", "-c", "max_connections=300", "-c", "max_prepared_transactions=20");
    static final String OWNER_PASSWORD = "owner-pw";
    static final String APP_PASSWORD = "app-pw";

    static {
        POSTGRES.start();
        JdbcTemplate admin = new JdbcTemplate(pool(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword(), 1));
        admin.execute("CREATE ROLE flowyard_owner LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE PASSWORD '"
                + OWNER_PASSWORD + "'");
        admin.execute("CREATE ROLE flowyard_app LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE PASSWORD '"
                + APP_PASSWORD + "'");
    }

    public final String name;
    public final String url;
    public final HikariDataSource app;
    public final JdbcTemplate jdbc;
    public final JdbcClient client;
    public final TransactionTemplate tx;
    public final JsonSupport json = new JsonSupport(new ObjectMapper().findAndRegisterModules());
    public final LimitsProperties limits = new Binder(new MapConfigurationPropertySource(Map.of()))
            .bindOrCreate("flowyard.limits", LimitsProperties.class);
    private final List<AutoCloseable> closing = new ArrayList<>();

    private HistoryDb(String name, String url) {
        this.name = name;
        this.url = url;
        this.app = pool(url, "flowyard_app", APP_PASSWORD, 20);
        this.jdbc = new JdbcTemplate(app);
        this.client = JdbcClient.create(app);
        this.tx = new TransactionTemplate(new DataSourceTransactionManager(app));
        closing.add(app);
    }

    public static HistoryDb create() {
        return create(null);
    }

    /** A database migrated up to {@code target} (null: the latest version). */
    public static HistoryDb create(String target) {
        String name = "h_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        try (HikariDataSource admin = pool(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(), 1)) {
            new JdbcTemplate(admin).execute("CREATE DATABASE " + name + " OWNER flowyard_owner");
        }
        String url = POSTGRES.getJdbcUrl().replace("/" + POSTGRES.getDatabaseName(), "/" + name);
        try (HikariDataSource admin = pool(url, POSTGRES.getUsername(), POSTGRES.getPassword(), 1)) {
            JdbcTemplate jdbc = new JdbcTemplate(admin);
            jdbc.execute("REVOKE ALL ON DATABASE " + name + " FROM PUBLIC");
            jdbc.execute("GRANT CONNECT ON DATABASE " + name + " TO flowyard_app");
            jdbc.execute("ALTER SCHEMA public OWNER TO flowyard_owner");
            jdbc.execute("REVOKE ALL ON SCHEMA public FROM PUBLIC");
            jdbc.execute("GRANT USAGE ON SCHEMA public TO flowyard_app");
            jdbc.execute("ALTER DEFAULT PRIVILEGES FOR ROLE flowyard_owner IN SCHEMA public "
                    + "GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO flowyard_app");
            jdbc.execute("ALTER DEFAULT PRIVILEGES FOR ROLE flowyard_owner IN SCHEMA public "
                    + "GRANT USAGE ON SEQUENCES TO flowyard_app");
        }
        var flyway = Flyway.configure().dataSource(url, "flowyard_owner", OWNER_PASSWORD)
                .locations("classpath:db/migration");
        if (target != null) {
            flyway.target(target);
        }
        flyway.load().migrate();
        return new HistoryDb(name, url);
    }

    /** Runs the remaining migrations as the owner. */
    public void migrate() {
        Flyway.configure().dataSource(url, "flowyard_owner", OWNER_PASSWORD).locations("classpath:db/migration")
                .load().migrate();
    }

    /** A superuser template on this database (fixtures that need it, catalog checks). */
    public JdbcTemplate admin() {
        HikariDataSource ds = pool(url, POSTGRES.getUsername(), POSTGRES.getPassword(), 2);
        closing.add(ds);
        return new JdbcTemplate(ds);
    }

    /** A new connection as the runtime role (sequencer connections, hand-driven transactions). */
    public Connection connect() throws java.sql.SQLException {
        Properties props = new Properties();
        props.setProperty("user", "flowyard_app");
        props.setProperty("password", APP_PASSWORD);
        props.setProperty("ApplicationName", HistorySequencer.APPLICATION_NAME);
        return DriverManager.getConnection(url, props);
    }

    public HistoryProperties properties(int batchRows, long maxEntries, int maxUnits) {
        HistoryProperties d = HistoryProperties.defaults();
        return new HistoryProperties(d.sequencerInterval(), d.sequencerBatchRuns(), batchRows, maxUnits, maxEntries,
                d.retention(), d.pruneInterval(), d.pruneBatch(), d.pageMax());
    }

    public HistorySequencer sequencer() {
        return sequencer(HistoryProperties.defaults());
    }

    public HistorySequencer sequencer(HistoryProperties properties) {
        HistorySequencer sequencer = new HistorySequencer(this::connect, properties,
                new HistoryMetrics(new SimpleMeterRegistry()));
        closing.add(sequencer::close);
        return sequencer;
    }

    public void settle() {
        try {
            sequencer().settle(Duration.ofSeconds(60));
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    public RunCreator creator() {
        return creator(HistoryProperties.defaults());
    }

    public RunCreator creator(HistoryProperties properties) {
        return new RunCreator(new WorkflowRepository(client), new RunRepository(client, jdbc), json, limits,
                new CreationHistory(client, properties));
    }

    public WorkflowService workflows() {
        return new WorkflowService(new WorkflowValidator(BuiltInHandlers.NAMES, limits.workflowLimits()),
                new WorkflowRepository(client), json, limits, new DataSourceTransactionManager(app));
    }

    public RunService runService() {
        return new RunService(creator(), new RunRepository(client, jdbc), json, new RunCancellation(client));
    }

    public HistoryService historyService() {
        JdbcTemplate streaming = new JdbcTemplate(app);
        streaming.setFetchSize(500);
        TransactionTemplate readOnly = new TransactionTemplate(new DataSourceTransactionManager(app));
        readOnly.setReadOnly(true);
        return new HistoryService(client, streaming, readOnly, runService(), HistoryProperties.defaults(),
                new ObjectMapper().findAndRegisterModules());
    }

    /** Registers a workflow from its JSON definition and returns its name. */
    public String register(String definitionJson) {
        return workflows().register(json.readStored(definitionJson,
                dev.flowyard.common.workflow.WorkflowDefinition.class)).workflow().name();
    }

    /** Creates a run (API origin) in its own transaction. */
    public UUID start(String workflow) {
        RunCreator creator = creator();
        return tx.execute(s -> creator.create(workflow, null, null));
    }

    /** Inserts a bare recorded run (meta row only, no tasks) and returns its id. */
    public UUID bareRun(long maxEntries) {
        UUID wf = jdbc.queryForObject("INSERT INTO workflow_def (name, version, definition) VALUES (?, 1, '{}') "
                + "RETURNING id", UUID.class, "bare-" + UUID.randomUUID());
        UUID run = jdbc.queryForObject("INSERT INTO run (workflow_def_id, state) VALUES (?, 'RUNNING') RETURNING id",
                UUID.class, wf);
        jdbc.update("INSERT INTO run_history_meta (run_id, max_entries) VALUES (?, ?)", run, maxEntries);
        return run;
    }

    /** Appends one entry for {@code run} in the caller's transaction on {@code c}; returns its inbox id. */
    public static long append(Connection c, UUID run, String marker) throws java.sql.SQLException {
        try (var ps = c.prepareStatement("SELECT flowyard_history_append(?, 'RUN_STATE', NULL, NULL, clock_timestamp(), "
                + "jsonb_build_object('marker', ?::text))")) {
            ps.setObject(1, run);
            ps.setString(2, marker);
            ps.execute();
        }
        try (var ps = c.prepareStatement("SELECT max(id) FROM run_history_inbox WHERE run_id = ? "
                + "AND xid = pg_current_xact_id()")) {
            ps.setObject(1, run);
            try (var rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    /** Markers of the stored history in seq order, as "tx:marker". */
    public List<String> markers(UUID run) {
        return jdbc.queryForList("SELECT tx || ':' || (data ->> 'marker') FROM run_history WHERE run_id = ? "
                + "ORDER BY seq", String.class, run);
    }

    static HikariDataSource pool(String url, String user, String password, int size) {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(user);
        config.setPassword(password);
        config.setMaximumPoolSize(size);
        config.setMinimumIdle(0);
        return new HikariDataSource(config);
    }

    @Override
    public void close() {
        for (int i = closing.size() - 1; i >= 0; i--) {
            try {
                closing.get(i).close();
            } catch (Exception e) {
                // best effort
            }
        }
        // Keep the shared cluster small (a hot standby test copies all of it).
        try (HikariDataSource admin = pool(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(), 1)) {
            new JdbcTemplate(admin).execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
        } catch (RuntimeException e) {
            // best effort
        }
    }
}
