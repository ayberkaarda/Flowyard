package dev.flowyard.common.telemetry;

import java.net.InetAddress;
import java.net.URI;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Predicate;
import org.apache.commons.logging.Log;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.boot.logging.DeferredLogFactory;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

/**
 * Turns trace export on only when {@code OTEL_EXPORTER_OTLP_ENDPOINT} is set, the standard OpenTelemetry variable.
 *
 * <ul>
 *   <li>Set: spans are sampled ({@code OTEL_TRACES_SAMPLER_ARG}, default 1.0) and exported over OTLP to that
 *       endpoint ({@code OTEL_EXPORTER_OTLP_PROTOCOL}: {@code grpc}, the default, or {@code http/protobuf}).</li>
 *   <li>Unset: tracing is disabled and nothing is sampled, so no span is recorded, exported or stored with a
 *       task.</li>
 * </ul>
 *
 * <p>With {@code FLOWYARD_TRACING_OPTIONAL_COLLECTOR=true} the collector is optional: when the endpoint's host does
 * not resolve at startup, tracing stays off as if the endpoint were unset. Docker compose uses this, so one service
 * definition works with and without the {@code observability} profile (whose collector is the endpoint).
 *
 * <p>The properties are added with the lowest precedence: anything set explicitly ({@code management.tracing.*},
 * {@code management.otlp.tracing.*}, test properties) wins.
 */
public class TracingEnvironment implements EnvironmentPostProcessor {

    static final String SOURCE = "flowyardTracing";

    private final Log log;

    public TracingEnvironment(DeferredLogFactory logs) {
        this.log = logs.getLog(TracingEnvironment.class);
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        String endpoint = environment.getProperty("OTEL_EXPORTER_OTLP_ENDPOINT");
        if (endpoint != null && !endpoint.isBlank()
                && environment.getProperty("FLOWYARD_TRACING_OPTIONAL_COLLECTOR", Boolean.class, false)
                && !hostResolves(endpoint, TracingEnvironment::resolves)) {
            log.info("Tracing off: the optional trace collector " + endpoint + " is not reachable by name");
            endpoint = null;
        } else if (endpoint != null && !endpoint.isBlank()) {
            log.info("Tracing on: exporting spans over OTLP to " + endpoint);
        }
        environment.getPropertySources().addLast(new MapPropertySource(SOURCE, properties(endpoint,
                environment.getProperty("OTEL_EXPORTER_OTLP_PROTOCOL"),
                environment.getProperty("OTEL_TRACES_SAMPLER_ARG"))));
    }

    static boolean hostResolves(String endpoint, Predicate<String> resolver) {
        String host;
        try {
            host = URI.create(endpoint.strip()).getHost();
        } catch (IllegalArgumentException e) {
            return false;
        }
        return host != null && resolver.test(host);
    }

    private static boolean resolves(String host) {
        try {
            InetAddress.getByName(host);
            return true;
        } catch (java.io.IOException e) {
            return false;
        }
    }

    static Map<String, Object> properties(String endpoint, String protocol, String samplerArg) {
        Map<String, Object> properties = new HashMap<>();
        if (endpoint == null || endpoint.isBlank()) {
            properties.put("management.tracing.enabled", "false");
            properties.put("management.tracing.sampling.probability", "0.0");
            return properties;
        }
        boolean http = protocol != null && protocol.strip().toLowerCase().startsWith("http");
        String base = endpoint.strip().replaceAll("/+$", "");
        properties.put("management.tracing.enabled", "true");
        properties.put("management.tracing.sampling.probability",
                samplerArg == null || samplerArg.isBlank() ? "1.0" : samplerArg.strip());
        properties.put("management.otlp.tracing.transport", http ? "http" : "grpc");
        // The HTTP exporter posts to the signal path; the gRPC exporter takes the bare endpoint.
        properties.put("management.otlp.tracing.endpoint", http && !base.endsWith("/v1/traces")
                ? base + "/v1/traces" : base);
        return properties;
    }
}
