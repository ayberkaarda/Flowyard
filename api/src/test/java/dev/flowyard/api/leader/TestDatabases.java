package dev.flowyard.api.leader;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.flywaydb.core.Flyway;
import org.springframework.boot.autoconfigure.jdbc.JdbcConnectionDetails;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * Fresh, migrated databases on one PostgreSQL 16 container, one per test: advisory locks and sessions are per
 * database, so electors, ticket stores and chaos services created in a test ("replicas") see only each other.
 */
public final class TestDatabases {

    public static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withCommand("postgres", "-c", "max_connections=300");

    static {
        POSTGRES.start();
    }

    /** One test database with a small pool. */
    public record Db(String name, String url, HikariDataSource dataSource) implements AutoCloseable {

        public JdbcTemplate jdbc() {
            return new JdbcTemplate(dataSource);
        }

        public JdbcClient client() {
            return JdbcClient.create(dataSource);
        }

        public TransactionTemplate tx() {
            return new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        }

        public JdbcConnectionDetails details() {
            return new JdbcConnectionDetails() {
                @Override
                public String getUsername() {
                    return POSTGRES.getUsername();
                }

                @Override
                public String getPassword() {
                    return POSTGRES.getPassword();
                }

                @Override
                public String getJdbcUrl() {
                    return url;
                }
            };
        }

        /** Spring properties that point an application at this database. */
        public List<String> springProperties() {
            return List.of("spring.datasource.url=" + url, "spring.datasource.username=" + POSTGRES.getUsername(),
                    "spring.datasource.password=" + POSTGRES.getPassword());
        }

        /** Sessions of election connections of this database, by instance id. */
        public List<String> electionSessions() {
            return jdbc().queryForList("""
                    SELECT substr(application_name, 18) FROM pg_stat_activity
                    WHERE datname = ? AND starts_with(application_name, 'flowyard-control/') ORDER BY 1""",
                    String.class, name);
        }

        /** Instance ids whose session holds the leader lock in this database (at most one). */
        public List<String> lockHolders() {
            return jdbc().queryForList("""
                    SELECT substr(a.application_name, 18) FROM pg_locks l JOIN pg_stat_activity a ON a.pid = l.pid
                    WHERE l.locktype = 'advisory' AND l.classid = 1179408708 AND l.objid = 1 AND l.objsubid = 2
                      AND l.granted AND a.datname = ?""", String.class, name);
        }

        public long epoch() {
            return jdbc().queryForObject("SELECT epoch FROM control_plane_leader WHERE id = 1", Long.class);
        }

        /** Terminates the election session of one instance (what a proxy reset or an operator would do). */
        public int terminate(String instanceId) {
            return jdbc().queryForObject("""
                    SELECT count(*) FILTER (WHERE pg_terminate_backend(pid))::int FROM pg_stat_activity
                    WHERE datname = ? AND application_name = ?""", Integer.class, name,
                    LeaderElector.APPLICATION_PREFIX + instanceId);
        }

        @Override
        public void close() {
            dataSource.close();
        }
    }

    private TestDatabases() {
    }

    public static Db create() {
        String name = "t_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        try (HikariDataSource admin = pool(POSTGRES.getJdbcUrl(), 1)) {
            new JdbcTemplate(admin).execute("CREATE DATABASE " + name);
        }
        String url = POSTGRES.getJdbcUrl().replace("/" + POSTGRES.getDatabaseName(), "/" + name);
        Flyway.configure().dataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration").load().migrate();
        return new Db(name, url, pool(url, 8));
    }

    private static HikariDataSource pool(String url, int size) {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(POSTGRES.getUsername());
        config.setPassword(POSTGRES.getPassword());
        config.setMaximumPoolSize(size);
        config.setMinimumIdle(0);
        return new HikariDataSource(config);
    }

    /** Polls until {@code condition} holds; fails after {@code timeout}. Returns the time it took. */
    public static Duration await(String what, Duration timeout, BooleanSupplier condition) {
        long start = System.nanoTime();
        long deadline = start + timeout.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() - deadline > 0) {
                throw new AssertionError("timed out after " + timeout + " waiting for " + what);
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted waiting for " + what);
            }
        }
        return Duration.ofNanos(System.nanoTime() - start);
    }
}
