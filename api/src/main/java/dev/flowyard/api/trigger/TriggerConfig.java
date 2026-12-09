package dev.flowyard.api.trigger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.flowyard.api.events.EventHub;
import dev.flowyard.api.leader.LeaderProperties;
import dev.flowyard.api.run.RunCreator;
import dev.flowyard.api.security.SecurityProperties;
import dev.flowyard.api.web.JsonSupport;
import dev.flowyard.api.workflow.LimitsProperties;
import dev.flowyard.api.workflow.WorkflowRepository;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;

/** Cron and webhook triggers (ADR 0008). */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(TriggerProperties.class)
public class TriggerConfig {

    private static final Logger log = LoggerFactory.getLogger(TriggerConfig.class);

    /** Order of the webhook ingress: after the token filter, before {@code RequestSizeFilter}. */
    public static final int INGRESS_ORDER = Ordered.HIGHEST_PRECEDENCE + 5;

    /** Whether {@code /hooks/*} is open: triggers enabled, operator authentication enforced and a secret key set. */
    public record WebhookAvailability(boolean available) {
    }

    @Bean
    WebhookAvailability webhookAvailability(TriggerProperties properties, LeaderProperties leader,
            LimitsProperties limits, SecurityProperties security) {
        properties.validate(leader, limits);
        boolean available = properties.enabled() && security.enforced() && properties.hasSecretKey();
        if (properties.enabled() && !available) {
            log.info("Webhook triggers are unavailable: they need operator authentication and "
                    + "FLOWYARD_TRIGGERS_SECRET_KEY (cron triggers work)");
        }
        return new WebhookAvailability(available);
    }

    @Bean
    TriggerMetrics triggerMetrics(MeterRegistry registry) {
        return new TriggerMetrics(registry);
    }

    @Bean
    SecretBox secretBox(TriggerProperties properties) {
        return new SecretBox(properties.secretKey(), properties.secretKeyPrevious());
    }

    @Bean
    CronSchedules cronSchedules() {
        return new CronSchedules();
    }

    @Bean
    TriggerFiring triggerFiring(TriggerRepository triggers, RunCreator runs, CronSchedules schedules,
            SecretBox secrets, JsonSupport json, TriggerProperties properties, LimitsProperties limits,
            TriggerMetrics metrics, PlatformTransactionManager transactions,
            @Value("${flowyard.triggers.testing.hold-after-lock:0s}") Duration hold) {
        TriggerFiring firing = new TriggerFiring(triggers, runs, schedules, new SlotPlanner(), secrets, json,
                properties, limits, metrics, transactions);
        if (hold.isPositive()) {
            firing.setHooks(holdOnce(triggers, hold));
        }
        return firing;
    }

    /**
     * Test hook for the failover container test (ADR 0008, test 20): the first scheduled unit of a trigger whose name
     * starts with {@code hold-} waits {@code hold} after locking the row, once per process. Never set in production.
     */
    private static TriggerFiring.Hooks holdOnce(TriggerRepository triggers, Duration hold) {
        log.warn("flowyard.triggers.testing.hold-after-lock is set: a test hook delays one firing unit");
        AtomicBoolean done = new AtomicBoolean();
        return new TriggerFiring.Hooks() {
            @Override
            public void afterLock(UUID triggerId, String source) {
                if (!"SCHEDULE".equals(source) || done.get()) {
                    return;
                }
                boolean held = triggers.find(triggerId).map(t -> t.name().startsWith("hold-")).orElse(false);
                if (held && done.compareAndSet(false, true)) {
                    log.warn("Test hook: holding trigger {} after the row lock for {} ms", triggerId, hold.toMillis());
                    try {
                        Thread.sleep(hold.toMillis());
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        };
    }

    @Bean
    WebhookSecretCache webhookSecretCache(TriggerRepository triggers, SecretBox secrets,
            TriggerProperties properties, EventHub hub, ObjectMapper mapper) {
        WebhookSecretCache cache = new WebhookSecretCache(triggers, secrets, properties.webhook().secretCacheTtl());
        hub.addListener((name, data) -> {
            if ("trigger.changed".equals(name)) {
                try {
                    JsonNode id = mapper.readTree(data).path("triggerId");
                    if (id.isTextual()) {
                        cache.invalidate(UUID.fromString(id.asText()));
                    }
                } catch (Exception e) {
                    // The entry still expires after secret-cache-ttl.
                }
            }
        });
        return cache;
    }

    @Bean
    WebhookIngressFilter webhookIngressFilter(WebhookAvailability availability, TriggerProperties properties,
            TriggerMetrics metrics, ObjectMapper mapper) {
        return new WebhookIngressFilter(availability.available(), new WebhookThrottle(
                properties.webhook().preauthPerSecond(), properties.webhook().preauthGlobalPerSecond()),
                properties.webhook(), metrics, mapper, Clock.systemUTC());
    }

    /** Registered in every mode: without webhooks it answers 404 for everything below {@code /hooks}. */
    @Bean
    FilterRegistrationBean<WebhookIngressFilter> webhookIngressFilterRegistration(WebhookIngressFilter filter) {
        FilterRegistrationBean<WebhookIngressFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setOrder(INGRESS_ORDER);
        return registration;
    }

    @Bean
    WebhookService webhookService(WebhookSecretCache cache, TriggerFiring firing, TriggerMetrics metrics,
            WebhookIngressFilter ingress, ObjectMapper mapper) {
        return new WebhookService(cache, firing, metrics, ingress, mapper);
    }

    @Bean
    TriggerService triggerService(TriggerRepository triggers, TriggerFiring firing, WorkflowRepository workflows,
            CronSchedules schedules, SecretBox secrets, JsonSupport json, JdbcClient jdbc,
            TriggerProperties properties, LimitsProperties limits, WebhookSecretCache cache,
            WebhookAvailability availability, PlatformTransactionManager transactions) {
        return new TriggerService(triggers, firing, workflows, schedules, secrets, json, jdbc, properties, limits,
                cache, availability.available(), transactions);
    }

    @Bean
    @ConditionalOnProperty(prefix = "flowyard.triggers", name = "enabled", havingValue = "true", matchIfMissing = true)
    TriggerLoop triggerLoop(TriggerRepository triggers, TriggerFiring firing, TriggerMetrics metrics,
            TriggerProperties properties) {
        return new TriggerLoop(triggers, firing, metrics, properties.pollInterval());
    }

    @Bean
    @ConditionalOnProperty(prefix = "flowyard.triggers", name = "enabled", havingValue = "true", matchIfMissing = true)
    TriggerHistoryLoop triggerHistoryLoop(JdbcClient jdbc, TriggerRepository triggers, SecretBox secrets,
            TriggerProperties properties, TriggerMetrics metrics, PlatformTransactionManager transactions) {
        return new TriggerHistoryLoop(jdbc, triggers, secrets, properties, metrics, transactions);
    }

    /** Logs webhook triggers whose secret no configured key can decrypt: they need a recovery rotation. */
    @Bean
    ApplicationRunner unreadableSecretsReport(JdbcClient jdbc, SecretBox secrets) {
        return args -> {
            try {
                long total = jdbc.sql("SELECT count(*) FROM trigger_def WHERE kind = 'WEBHOOK'").query(Long.class)
                        .single();
                if (total == 0) {
                    return;
                }
                long unreadable = jdbc.sql("SELECT id, secret_revision, secret_enc, secret_key_id FROM trigger_def "
                                + "WHERE kind = 'WEBHOOK'")
                        .query((rs, n) -> secrets.open(rs.getObject(1, UUID.class), rs.getInt(2), rs.getBytes(3),
                                rs.getBytes(4)) == null ? 1 : 0)
                        .list().stream().mapToLong(Integer::longValue).sum();
                if (unreadable > 0) {
                    log.warn("{} webhook trigger(s) have a secret no configured key can decrypt "
                            + "(FLOWYARD_TRIGGERS_SECRET_KEY changed?): they answer 401 until their secret is rotated",
                            unreadable);
                }
            } catch (RuntimeException e) {
                log.debug("Webhook secret check skipped: {}", e.getMessage());
            }
        };
    }
}
