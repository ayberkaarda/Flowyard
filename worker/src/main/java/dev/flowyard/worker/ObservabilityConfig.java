package dev.flowyard.worker;

import dev.flowyard.common.telemetry.ManagementPort;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.ObservationPredicate;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.autoconfigure.metrics.MeterRegistryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.server.observation.ServerRequestObservationContext;

/**
 * Metrics and tracing wiring of the worker: the {@code worker_id} and {@code worker_kind} tags on every meter, the Prometheus scrape on the
 * management port ({@code flowyard.management.port}, default 9465; negative disables it) and no traces for probes.
 */
@Configuration(proxyBeanMethods = false)
class ObservabilityConfig {

    @Bean
    MeterRegistryCustomizer<MeterRegistry> workerIdTag(WorkerIdentity identity) {
        // worker_kind tells the Java worker's meters from a remote worker's of the same names (ADR 0012).
        return registry -> registry.config().commonTags("worker_id", identity.id(), "worker_kind", "java");
    }

    /** Health probes run every few seconds; they would bury the real traces. */
    @Bean
    ObservationPredicate noProbeObservations() {
        return (name, context) -> !(context instanceof ServerRequestObservationContext request
                && request.getCarrier().getRequestURI().startsWith("/actuator"));
    }

    @Bean
    ManagementPort managementPort(ObjectProvider<PrometheusMeterRegistry> registry,
            @Value("${flowyard.management.port:9465}") int port) {
        // No Prometheus registry (metrics export disabled, as in most tests): nothing to serve.
        PrometheusMeterRegistry prometheus = registry.getIfAvailable();
        return prometheus == null ? new ManagementPort(-1, () -> "") : new ManagementPort(port, prometheus::scrape);
    }
}
