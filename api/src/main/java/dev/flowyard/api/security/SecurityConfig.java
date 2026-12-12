package dev.flowyard.api.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Operator authentication. Fails closed: the API does not start without a token of at least 24 characters unless
 * {@code flowyard.security.allow-anonymous=true} is set and no token is configured.
 */
@Configuration
@EnableConfigurationProperties(SecurityProperties.class)
class SecurityConfig {

    private static final Logger log = LoggerFactory.getLogger(SecurityConfig.class);

    private final SecurityProperties properties;

    SecurityConfig(SecurityProperties properties) {
        properties.validate();
        this.properties = properties;
        if (!properties.enforced()) {
            log.warn("""

                    ******************************************************************************
                    * AUTHENTICATION IS DISABLED (flowyard.security.allow-anonymous=true).       *
                    * Every route, including run creation, cancel and requeue, is open to anyone *
                    * who can reach this port. Set FLOWYARD_API_TOKEN for any shared network.    *
                    ******************************************************************************""");
        } else if (properties.usesDefaultToken()) {
            log.warn("""

                    ******************************************************************************
                    * The default operator token from docker-compose.yml is in use. It is public *
                    * knowledge: anyone who can reach this port can use the API. Set             *
                    * FLOWYARD_API_TOKEN to a random value before sharing access.                *
                    ******************************************************************************""");
        }
        if (properties.enforced() && properties.allowAnonymous()) {
            log.warn("flowyard.security.allow-anonymous=true is ignored because an operator token is configured");
        }
    }

    /** Tickets are shared by every replica through the database; the MAC key derives from the operator token. */
    @Bean
    EventTickets eventTickets(JdbcTemplate jdbc) {
        return new EventTickets(properties.enforced() ? properties.apiToken() : null, properties.ticketTtl(), jdbc);
    }

    /**
     * Runs first, before any other filter reads or buffers the request. Requests that arrived on the worker API's port
     * skip it: the worker API's own filters authenticate them (ADR 0012).
     */
    @Bean
    FilterRegistrationBean<ApiTokenFilter> apiTokenFilter(EventTickets tickets, ObjectMapper mapper,
            org.springframework.beans.factory.ObjectProvider<dev.flowyard.api.workerapi.WorkerPort> workerPort) {
        FilterRegistrationBean<ApiTokenFilter> registration = new FilterRegistrationBean<>(
                new ApiTokenFilter(properties.enforced() ? properties.apiToken() : "", tickets, mapper, request -> {
                    dev.flowyard.api.workerapi.WorkerPort port = workerPort.getIfAvailable();
                    return port != null && port.isWorkerRequest(request);
                }));
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
        registration.setEnabled(properties.enforced());
        return registration;
    }
}
