package dev.flowyard.api.workerapi;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.metrics.micrometer.MicrometerMetricsTrackerFactory;
import dev.flowyard.common.execution.IsolationGuard;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.autoconfigure.jdbc.JdbcConnectionDetails;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The worker API's own connection pool (ADR 0012, N1): a bulkhead between remote workers and the operator API, the
 * event reader and the leader's loops. Deliberately not a {@code DataSource} bean, so Spring Boot's datasource
 * auto-configuration and its {@code JdbcConnectionDetails} stay exactly as they are; this holder owns its pool, a
 * {@link JdbcClient} and a {@link TransactionTemplate}. A connection that cannot be had within
 * {@code connection-timeout} fails the call ({@code 503}) instead of queueing it.
 */
public class WorkerApiDatabase implements DisposableBean {

    private final HikariDataSource pool;
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;

    public WorkerApiDatabase(JdbcConnectionDetails connection, javax.sql.DataSource operatorPool,
            WorkerApiProperties properties, MeterRegistry registry) {
        HikariConfig config = new HikariConfig();
        config.setPoolName("worker-api");
        // Spring Boot binds meters to DataSource beans only; waits for this pool must be visible too.
        config.setMetricsTrackerFactory(new MicrometerMetricsTrackerFactory(registry));
        config.setJdbcUrl(connection.getJdbcUrl());
        config.setUsername(connection.getUsername());
        config.setPassword(connection.getPassword());
        if (connection.getDriverClassName() != null) {
            config.setDriverClassName(connection.getDriverClassName());
        }
        // The operator pool's driver properties (ssl, options, timeouts set through
        // spring.datasource.hikari.data-source-properties) apply to this pool too.
        if (operatorPool instanceof HikariDataSource hikari) {
            config.setDataSourceProperties(hikari.getDataSourceProperties());
        }
        config.setMaximumPoolSize(properties.dbPoolSize());
        config.setMinimumIdle(Math.min(2, properties.dbPoolSize()));
        config.setConnectionTimeout(Math.max(250, properties.connectionTimeout().toMillis()));
        this.pool = new HikariDataSource(config);
        this.jdbc = JdbcClient.create(pool);
        this.tx = new TransactionTemplate(new DataSourceTransactionManager(pool));
        // ADR 0004: completion without the run lock needs READ COMMITTED on every connection that writes it.
        IsolationGuard.verifyAtStartup(jdbc);
    }

    public JdbcClient jdbc() {
        return jdbc;
    }

    public TransactionTemplate tx() {
        return tx;
    }

    public HikariDataSource pool() {
        return pool;
    }

    @Override
    public void destroy() {
        pool.close();
    }
}
