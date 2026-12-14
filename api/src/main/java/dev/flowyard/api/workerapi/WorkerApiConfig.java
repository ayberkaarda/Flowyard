package dev.flowyard.api.workerapi;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import dev.flowyard.api.workflow.HandlerProperties;
import dev.flowyard.worker.exec.WorkerTelemetry;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.DispatcherType;
import java.time.Clock;
import java.util.EnumSet;
import org.apache.catalina.connector.Connector;
import org.apache.coyote.AbstractProtocol;
import org.apache.coyote.http11.AbstractHttp11Protocol;
import org.apache.tomcat.util.threads.VirtualThreadExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.jdbc.JdbcConnectionDetails;
import org.springframework.boot.autoconfigure.web.ServerProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

/**
 * The worker API (ADR 0012): its connector, filters, pool, credentials, sessions and service. Nothing here exists
 * unless {@code flowyard.worker-api.enabled=true}; the operator routes for credentials and the leader's cleanup of
 * lease receipts always do.
 */
@Configuration
@EnableConfigurationProperties(WorkerApiProperties.class)
class WorkerApiConfig {

    private static final Logger log = LoggerFactory.getLogger(WorkerApiConfig.class);

    /**
     * Order of the port filter: right after the operator token filter ({@code HIGHEST_PRECEDENCE}), which skips every
     * request of the worker port by its port, so nothing reads a worker request before this filter.
     */
    static final int PORT_FILTER_ORDER = Ordered.HIGHEST_PRECEDENCE + 2;
    /** Order of the worker authentication filter: after the port filter, before the size filter (+ 10). */
    static final int AUTH_FILTER_ORDER = Ordered.HIGHEST_PRECEDENCE + 3;

    /** The strict reader and exact writer of the worker API, kept out of the application's ObjectMapper bean. */
    record WorkerApiJson(ObjectMapper mapper) {
    }

    /** On every replica: the leader cleans up after the replicas that serve the worker API. */
    @Bean
    LeaseReceiptCleaner leaseReceiptCleaner(org.springframework.jdbc.core.simple.JdbcClient operatorJdbc,
            WorkerApiProperties properties) {
        return new LeaseReceiptCleaner(operatorJdbc, properties.leaseDuration());
    }

    @Configuration
    @ConditionalOnProperty(name = "flowyard.worker-api.enabled", havingValue = "true")
    static class Enabled {

        @Bean
        WorkerApiJson workerApiJson(ObjectMapper springMapper) {
            ObjectMapper copy = springMapper.copy();
            copy.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
            copy.enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
            copy.setNodeFactory(JsonNodeFactory.withExactBigDecimals(true));
            // Bounded nesting and number length: a body is untrusted input (its size is bounded by the controller).
            copy.getFactory().setStreamReadConstraints(com.fasterxml.jackson.core.StreamReadConstraints.builder()
                    .maxNestingDepth(64).maxNumberLength(1000).build());
            return new WorkerApiJson(copy);
        }

        /** The worker connector: its own port and bind address, virtual threads, the main connector's limits. */
        @Bean
        WorkerPort workerPort(WorkerApiProperties properties, ServerProperties server) {
            Connector connector = new Connector(TomcatServletWebServerFactory.DEFAULT_PROTOCOL);
            connector.setPort(properties.port());
            connector.setProperty("address", properties.address());
            if (connector.getProtocolHandler() instanceof AbstractProtocol<?> protocol) {
                protocol.setExecutor(new VirtualThreadExecutor("worker-api-"));
                // Fewer than the operator connector's: every worker connection is an authenticated client.
                protocol.setMaxConnections(properties.maxConnections());
                if (server.getTomcat().getConnectionTimeout() != null) {
                    protocol.setConnectionTimeout((int) server.getTomcat().getConnectionTimeout().toMillis());
                }
            }
            if (connector.getProtocolHandler() instanceof AbstractHttp11Protocol<?> http) {
                http.setMaxSwallowSize((int) server.getTomcat().getMaxSwallowSize().toBytes());
                http.setMaxHttpRequestHeaderSize((int) server.getMaxHttpRequestHeaderSize().toBytes());
            }
            return new WorkerPort(connector);
        }

        @Bean
        WebServerFactoryCustomizer<TomcatServletWebServerFactory> workerConnector(WorkerPort port) {
            return factory -> factory.addAdditionalTomcatConnectors(port.connector());
        }

        @Bean
        WorkerApiDatabase workerApiDatabase(JdbcConnectionDetails connection, javax.sql.DataSource operatorPool,
                WorkerApiProperties properties, MeterRegistry registry) {
            return new WorkerApiDatabase(connection, operatorPool, properties, registry);
        }

        @Bean
        WorkerApiMetrics workerApiMetrics(MeterRegistry registry) {
            return new WorkerApiMetrics(registry);
        }

        /**
         * The credentials in memory, after the bootstrap credential (if any) was inserted; reloaded every 5 s on the
         * snapshot's own daemon thread (not a ScheduledExecutorService bean, which would replace Spring's scheduler).
         */
        @Bean(destroyMethod = "close")
        CredentialSnapshot credentialSnapshot(javax.sql.DataSource operatorPool, WorkerApiProperties properties) {
            // From the main pool, not the worker API's: workers saturating their own pool must not hold off the
            // reload, which is how a revocation reaches this replica. A 2 s query timeout: a stalled database must not
            // hold it either (the previous snapshot stays).
            org.springframework.jdbc.core.JdbcTemplate timed =
                    new org.springframework.jdbc.core.JdbcTemplate(operatorPool);
            timed.setQueryTimeout(2);
            CredentialRepository repository = new CredentialRepository(
                    org.springframework.jdbc.core.simple.JdbcClient.create(timed));
            Bootstrap.insert(repository, properties);
            if (properties.claimSettingsDiffer()) {
                log.warn("flowyard.worker-api claim settings differ from the Java workers' defaults; one fleet "
                        + "should have one fair order (ADR 0012)");
            }
            CredentialSnapshot snapshot = new CredentialSnapshot(repository, Clock.systemUTC());
            snapshot.reload();
            snapshot.start();
            return snapshot;
        }

        @Bean
        SessionService sessionService(WorkerApiDatabase database, WorkerApiProperties properties,
                HandlerProperties handlers) {
            return new SessionService(database, properties, handlers.effective());
        }

        @Bean
        WorkerApiService workerApiService(WorkerApiDatabase database, WorkerApiProperties properties,
                WorkerApiJson json, WorkerApiMetrics metrics) {
            return new WorkerApiService(database, properties, json.mapper(), WorkerTelemetry.noop(), metrics);
        }

        @Bean
        FilterRegistrationBean<PortRouteFilter> portRouteFilter(WorkerPort port, ObjectMapper mapper) {
            FilterRegistrationBean<PortRouteFilter> registration =
                    new FilterRegistrationBean<>(new PortRouteFilter(port, mapper));
            registration.setOrder(PORT_FILTER_ORDER);
            registration.setDispatcherTypes(EnumSet.of(DispatcherType.REQUEST, DispatcherType.ERROR));
            return registration;
        }

        @Bean
        FilterRegistrationBean<WorkerAuthFilter> workerAuthFilter(CredentialSnapshot snapshot,
                WorkerApiProperties properties, WorkerApiMetrics metrics, ObjectMapper mapper) {
            FilterRegistrationBean<WorkerAuthFilter> registration =
                    new FilterRegistrationBean<>(new WorkerAuthFilter(snapshot, properties, metrics, mapper));
            registration.setOrder(AUTH_FILTER_ORDER);
            return registration;
        }
    }

    /** The bootstrap credential: inserted when its name is free, never overwriting or un-revoking a stored row. */
    static final class Bootstrap {

        private Bootstrap() {
        }

        static void insert(CredentialRepository repository, WorkerApiProperties properties) {
            String token = properties.bootstrapToken();
            if (token == null || token.isBlank()) {
                return;
            }
            WorkerTokens.Parsed parsed = WorkerTokens.parse(token.strip());
            if (parsed == null) {
                throw new IllegalStateException("FLOWYARD_WORKER_API_BOOTSTRAP_TOKEN must have the form "
                        + "fyw_<name>_<secret> (name " + WorkerTokens.NAME.pattern() + ", secret "
                        + WorkerTokens.SECRET.pattern() + ")");
            }
            byte[] digest = WorkerTokens.digest(parsed.secret());
            if (!repository.insert(parsed.name(), digest, 256, "bootstrap", null)) {
                repository.find(parsed.name()).ifPresent(stored -> {
                    if (!java.security.MessageDigest.isEqual(stored.secretDigest(), digest)) {
                        log.warn("Worker credential '{}' exists with another secret; the bootstrap token does not "
                                + "replace it (rotation is a revoke plus a new name)", parsed.name());
                    }
                });
            }
            if (properties.usesDefaultBootstrapToken()) {
                log.warn("""

                        ******************************************************************************
                        * The default worker credential from docker-compose.yml is in use. It is     *
                        * public knowledge: anyone who can reach the worker port can claim tasks.    *
                        * Set FLOWYARD_WORKER_API_BOOTSTRAP_TOKEN or create credentials and revoke   *
                        * 'compose' before the worker port is reachable by anyone else.              *
                        ******************************************************************************""");
            }
        }
    }
}
