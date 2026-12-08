package dev.flowyard.worker.chaos;

import dev.flowyard.worker.WorkerIdentity;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.Properties;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.jdbc.JdbcConnectionDetails;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Starts the {@link ChaosCommandPoller} only when {@code flowyard.chaos.enabled=true} ({@code FLOWYARD_CHAOS_ENABLED});
 * otherwise the worker never reads the chaos tables.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "flowyard.chaos.enabled", havingValue = "true")
class ChaosConfig {

    @Bean
    ChaosCommandPoller chaosCommandPoller(WorkerIdentity identity, JdbcConnectionDetails database,
            @Value("${flowyard.chaos.poll-interval:500ms}") Duration pollInterval,
            @Value("${flowyard.chaos.report-interval:5s}") Duration reportInterval) {
        ChaosCommandPoller.ConnectionFactory connections = () -> {
            Properties props = new Properties();
            if (database.getUsername() != null) {
                props.setProperty("user", database.getUsername());
            }
            if (database.getPassword() != null) {
                props.setProperty("password", database.getPassword());
            }
            // The prefix matches the API's stall, which terminates worker connections.
            props.setProperty("ApplicationName", "flowyard-worker-chaos");
            props.setProperty("connectTimeout", "5");
            props.setProperty("socketTimeout", "10");
            return DriverManager.getConnection(database.getJdbcUrl(), props);
        };
        return new ChaosCommandPoller(identity.id(), connections, status -> Runtime.getRuntime().halt(status),
                pollInterval, reportInterval);
    }

    @Bean
    SmartLifecycle chaosCommandPollerLifecycle(ChaosCommandPoller poller) {
        return new SmartLifecycle() {
            private volatile boolean running;

            @Override
            public void start() {
                poller.start();
                running = true;
            }

            @Override
            public void stop() {
                poller.stop();
                running = false;
            }

            @Override
            public boolean isRunning() {
                return running;
            }
        };
    }
}
