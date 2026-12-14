package dev.flowyard.worker.registry;

import dev.flowyard.worker.FlowyardWorkerApplication;
import dev.flowyard.worker.WorkerIdentity;
import dev.flowyard.worker.WorkerProperties;
import dev.flowyard.worker.handler.HandlerRegistry;
import java.time.Duration;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Wires the {@link WorkerReporter}, which lists this process in {@code GET /workers}. */
@Configuration(proxyBeanMethods = false)
class RegistryConfig {

    @Bean
    WorkerReporter workerReporter(DataSource dataSource, WorkerIdentity identity, HandlerRegistry handlers,
            WorkerProperties properties, @Value("${flowyard.worker.report-interval:10s}") Duration interval) {
        // From the boot jar's manifest; a worker started from its classes has no version.
        String version = FlowyardWorkerApplication.class.getPackage().getImplementationVersion();
        return new WorkerReporter(dataSource, new WorkerReporter.Process(identity.id(), version, handlers.names(),
                properties.concurrency()), interval, properties.enabled());
    }
}
