package dev.flowyard.api.observability;

import dev.flowyard.api.events.EventHub;
import dev.flowyard.common.telemetry.ManagementPort;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.ObservationPredicate;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.autoconfigure.metrics.MeterRegistryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.server.observation.ServerRequestObservationContext;
import org.springframework.scheduling.support.ScheduledTaskObservationContext;

/**
 * Metrics and tracing wiring of the API: the Prometheus scrape on the management port
 * ({@code flowyard.management.port}, default 9464; negative disables it), the event stream meters and the tracing
 * helper. The database gauges live in {@link StateGauges}.
 */
@Configuration(proxyBeanMethods = false)
class ObservabilityConfig {

    @Bean
    ManagementPort managementPort(ObjectProvider<PrometheusMeterRegistry> registry,
            @Value("${flowyard.management.port:9464}") int port) {
        // No Prometheus registry (metrics export disabled, as in most tests): nothing to serve.
        PrometheusMeterRegistry prometheus = registry.getIfAvailable();
        return prometheus == null ? new ManagementPort(-1, () -> "") : new ManagementPort(port, prometheus::scrape);
    }

    /**
     * Health probes run every few seconds and the scheduler loops (reaper, sweep, gauges) every few seconds too;
     * as traces they would bury the requests that matter.
     */
    @Bean
    ObservationPredicate noProbeOrLoopObservations() {
        return (name, context) -> !(context instanceof ServerRequestObservationContext request
                && request.getCarrier().getRequestURI().startsWith("/actuator"))
                && !(context instanceof ScheduledTaskObservationContext);
    }

    @Bean
    MeterRegistryCustomizer<MeterRegistry> eventStreamMeters(ObjectProvider<EventHub> hub) {
        return registry -> hub.ifAvailable(events -> {
            Gauge.builder("flowyard.sse.subscribers", events, EventHub::subscriberCount)
                    .description("Open event streams (GET /events)")
                    .register(registry);
            FunctionCounter.builder("flowyard.events.published", events, EventHub::publishedCount)
                    .description("Events handed to the event stream fan-out")
                    .register(registry);
        });
    }

    @Bean
    Tracing tracing(ObjectProvider<OpenTelemetry> openTelemetry) {
        return new Tracing(openTelemetry.getIfAvailable(OpenTelemetry::noop));
    }
}
