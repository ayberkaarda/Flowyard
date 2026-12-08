package dev.flowyard.worker;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import dev.flowyard.common.execution.AttemptFailures;
import dev.flowyard.worker.exec.ClaimLoop;
import dev.flowyard.worker.exec.TaskRunner;
import dev.flowyard.worker.exec.TaskStore;
import dev.flowyard.worker.handler.Handler;
import dev.flowyard.worker.handler.HandlerRegistry;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Random;
import java.util.random.RandomGenerator;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/** Wires the handler registry and the claim loop. */
@Configuration(proxyBeanMethods = false)
class WorkerConfig {

    private static final Logger log = LoggerFactory.getLogger(WorkerConfig.class);

    /**
     * Fails fast when the connection pool is too small for the concurrency (heartbeats would queue behind log
     * writes) and warns when database timeouts exceed the lease.
     */
    static void checkPool(DataSource dataSource, WorkerProperties properties) {
        if (!(dataSource instanceof HikariDataSource hikari)) {
            return;
        }
        if (hikari.getMaximumPoolSize() < properties.requiredPoolSize()) {
            throw new IllegalStateException("spring.datasource.hikari.maximum-pool-size (FLOWYARD_DB_POOL_SIZE) is "
                    + hikari.getMaximumPoolSize() + " but flowyard.worker.concurrency " + properties.concurrency()
                    + " needs at least " + properties.requiredPoolSize() + " (2 x concurrency + 1)");
        }
        long leaseMillis = properties.leaseDuration().toMillis();
        if (hikari.getConnectionTimeout() >= leaseMillis) {
            log.warn("Connection timeout {} ms is not shorter than the lease ({} ms)", hikari.getConnectionTimeout(),
                    leaseMillis);
        }
        String socketTimeout = hikari.getDataSourceProperties().getProperty("socketTimeout");
        if (socketTimeout == null || socketTimeout.isBlank() || "0".equals(socketTimeout.strip())) {
            log.warn("No database socketTimeout configured: a hung connection blocks a worker thread until the OS "
                    + "gives up (heartbeat supervision still gives the lease up in time)");
        } else if (Long.parseLong(socketTimeout.strip()) * 1000 >= leaseMillis) {
            log.warn("Database socketTimeout {} s is not shorter than the lease ({} ms)", socketTimeout, leaseMillis);
        }
    }

    @Bean
    HandlerRegistry handlerRegistry(List<Handler> handlers) {
        return new HandlerRegistry(handlers);
    }

    /** Random source of {@code fail.randomly}; seeded when {@code flowyard.worker.random-seed} is set. */
    @Bean
    RandomGenerator taskRandom(WorkerProperties properties) {
        return properties.randomSeed() == null ? new Random() : new Random(properties.randomSeed());
    }

    @Bean
    HttpClient taskHttpClient() {
        return HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    /** The shared retry policy; its jitter source is separate from {@code taskRandom} so seeding stays useful. */
    @Bean
    TaskStore taskStore(JdbcClient jdbc, TransactionTemplate tx) {
        return new TaskStore(jdbc, tx, new AttemptFailures(jdbc, new Random()));
    }

    @Bean
    TaskRunner taskRunner(TaskStore store, HandlerRegistry registry, ObjectMapper mapper, WorkerIdentity identity,
            WorkerProperties properties) {
        return new TaskRunner(store, registry, mapper, identity.id(), properties.leaseDuration(),
                properties.heartbeatInterval());
    }

    @Bean
    ClaimLoop claimLoop(TaskStore store, TaskRunner runner, WorkerIdentity identity, WorkerProperties properties,
            DataSource dataSource) {
        checkPool(dataSource, properties);
        return new ClaimLoop(store, runner, identity.id(), new ClaimLoop.Settings(properties.concurrency(),
                properties.pollInterval(), properties.maxPollInterval(), properties.leaseDuration(),
                properties.shutdownGrace()));
    }
}
