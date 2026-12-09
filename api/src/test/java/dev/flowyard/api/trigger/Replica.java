package dev.flowyard.api.trigger;

import dev.flowyard.api.history.CreationHistory;
import dev.flowyard.api.history.HistoryProperties;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.flowyard.api.leader.TestDatabases.Db;
import dev.flowyard.api.run.RunCreator;
import dev.flowyard.api.run.RunRepository;
import dev.flowyard.api.trigger.TriggerService.CronInput;
import dev.flowyard.api.trigger.TriggerService.TriggerInput;
import dev.flowyard.api.trigger.TriggerService.WebhookInput;
import dev.flowyard.api.trigger.TriggerService.WorkflowInput;
import dev.flowyard.api.web.JsonSupport;
import dev.flowyard.api.workflow.LimitsProperties;
import dev.flowyard.api.workflow.WorkflowRepository;
import dev.flowyard.api.workflow.WorkflowService;
import dev.flowyard.common.workflow.BuiltInHandlers;
import dev.flowyard.common.workflow.WorkflowDefinition;
import dev.flowyard.common.workflow.WorkflowValidator;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

/**
 * One API "replica" of the trigger module built from plain objects on a test database (ADR 0008 tests: loops and
 * services can be created twice on one database). The webhook entry point skips the servlet filter and starts at
 * step 6 ({@link WebhookService#handle}).
 */
final class Replica {

    static final String KEY = Base64.getEncoder().encodeToString("0123456789abcdef0123456789abcdef".getBytes(
            StandardCharsets.US_ASCII));
    static final String OTHER_KEY = Base64.getEncoder().encodeToString("fedcba9876543210fedcba9876543210".getBytes(
            StandardCharsets.US_ASCII));

    final Db db;
    final DataSource dataSource;
    final TriggerProperties properties;
    final LimitsProperties limits;
    final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    final JsonSupport json = new JsonSupport(mapper);
    final JdbcTemplate jdbc;
    final TriggerRepository triggers;
    final WorkflowService workflows;
    final SecretBox secrets;
    final TriggerMetrics metrics = new TriggerMetrics(new SimpleMeterRegistry());
    final TriggerFiring firing;
    final WebhookSecretCache cache;
    final WebhookIngressFilter ingress;
    final WebhookService webhooks;
    final TriggerService service;
    final TriggerLoop loop;
    final TriggerHistoryLoop history;

    Replica(Db db) {
        this(db, TriggerProperties.defaults().withSecretKeys(KEY, null));
    }

    Replica(Db db, TriggerProperties properties) {
        this(db, properties, limits(), db.dataSource());
    }

    Replica(Db db, TriggerProperties properties, LimitsProperties limits, DataSource dataSource) {
        this.db = db;
        this.dataSource = dataSource;
        this.properties = properties;
        this.limits = limits;
        JdbcClient client = JdbcClient.create(dataSource);
        this.jdbc = new JdbcTemplate(dataSource);
        DataSourceTransactionManager transactions = new DataSourceTransactionManager(dataSource);
        WorkflowRepository workflowRepository = new WorkflowRepository(client);
        RunCreator runs = new RunCreator(workflowRepository, new RunRepository(client, jdbc), json, limits,
                new CreationHistory(client, HistoryProperties.defaults()));
        this.workflows = new WorkflowService(new WorkflowValidator(BuiltInHandlers.NAMES, limits.workflowLimits()),
                workflowRepository, json, limits, transactions);
        this.triggers = new TriggerRepository(client);
        this.secrets = new SecretBox(properties.secretKey(), properties.secretKeyPrevious());
        CronSchedules schedules = new CronSchedules();
        this.firing = new TriggerFiring(triggers, runs, schedules, new SlotPlanner(), secrets, json, properties,
                limits, metrics, transactions);
        boolean available = properties.hasSecretKey();
        this.cache = new WebhookSecretCache(triggers, secrets, properties.webhook().secretCacheTtl());
        this.ingress = new WebhookIngressFilter(available, new WebhookThrottle(
                properties.webhook().preauthPerSecond(), properties.webhook().preauthGlobalPerSecond()),
                properties.webhook(), metrics, mapper, Clock.systemUTC());
        this.webhooks = new WebhookService(cache, firing, metrics, ingress, mapper);
        this.service = new TriggerService(triggers, firing, workflowRepository, schedules, secrets, json, client,
                properties, limits, cache, available, transactions);
        this.loop = new TriggerLoop(triggers, firing, metrics, properties.pollInterval());
        this.history = new TriggerHistoryLoop(client, triggers, secrets, properties, metrics, transactions);
    }

    static LimitsProperties limits() {
        return new LimitsProperties(1_048_576, 10_000, 100, 50_000, 65_536, 1_000, 10_000, 1_048_576);
    }

    /** Settings with the given secret keys and a short secret cache, for webhook tests. */
    static TriggerProperties webhookProperties(String key, String previous, Duration tolerance) {
        TriggerProperties d = TriggerProperties.defaults();
        TriggerProperties.Webhook w = d.webhook();
        return new TriggerProperties(d.enabled(), d.pollInterval(), d.misfireThreshold(), d.minCronInterval(),
                d.firingStatementTimeout(), d.firingIdleTimeout(), d.firingLockTimeout(), d.maxTriggers(),
                d.historyRetention(), d.historyMaxPerTrigger(), d.historyCleanupInterval(), key, previous,
                new TriggerProperties.Webhook(w.maxBodyBytes(), tolerance, w.defaultRateLimitPerMinute(),
                        w.preauthPerSecond(), w.preauthGlobalPerSecond(), w.secretRotationGrace(),
                        w.secretCacheTtl()));
    }

    // ---- Fixtures ----

    /** Registers a one-task echo workflow and returns its name. */
    String workflow(String name) {
        workflows.register(json.readStored("""
                {"name": "%s", "tasks": [{"key": "a", "handler": "echo"}]}""".formatted(name),
                WorkflowDefinition.class));
        return name;
    }

    UUID cron(String name, String workflow, String expression, String policy, Integer catchUpLimit) {
        Map<String, Object> created = service.create(new TriggerInput(name, "CRON", true, null,
                new WorkflowInput(workflow, null), null, new CronInput(expression, "UTC", policy, catchUpLimit),
                null)).trigger();
        return (UUID) created.get("id");
    }

    /** A webhook trigger; returns its id and secret. */
    Map.Entry<UUID, String> webhook(String name, String workflow, JsonNode mappings, Integer rateLimit) {
        TriggerService.Created created = service.create(new TriggerInput(name, "WEBHOOK", true, null,
                new WorkflowInput(workflow, null), null, null, new WebhookInput(null, mappings, rateLimit)));
        return Map.entry((UUID) created.trigger().get("id"), created.secret());
    }

    /** Sets the cursor of a trigger (simulated time). */
    void cursor(UUID id, Instant next) {
        jdbc.update("UPDATE trigger_def SET next_fire_at = ? WHERE id = ?",
                next == null ? null : java.sql.Timestamp.from(next), id);
    }

    Instant cursor(UUID id) {
        java.sql.Timestamp t = jdbc.queryForObject("SELECT next_fire_at FROM trigger_def WHERE id = ?",
                java.sql.Timestamp.class, id);
        return t == null ? null : t.toInstant();
    }

    Instant dbNow() {
        return triggers.now();
    }

    List<Map<String, Object>> firings(UUID id) {
        return jdbc.queryForList("SELECT * FROM trigger_firing WHERE trigger_id = ? ORDER BY id", id);
    }

    long runs() {
        return jdbc.queryForObject("SELECT count(*) FROM run", Long.class);
    }

    long tasks() {
        return jdbc.queryForObject("SELECT count(*) FROM task_instance", Long.class);
    }

    long events(String type, UUID triggerId) {
        return jdbc.queryForObject("SELECT count(*) FROM event_outbox WHERE payload::jsonb ->> 'type' = ? "
                + "AND payload::jsonb ->> 'triggerId' = ?", Long.class, type, triggerId.toString());
    }

    // ---- Webhook requests ----

    static String sign(String secret, String timestamp, String body) {
        return "v1=" + HexFormat.of().formatHex(SecretBox.hmac(secret.getBytes(StandardCharsets.UTF_8),
                (timestamp + "." + body).getBytes(StandardCharsets.UTF_8)));
    }

    /** A request signed with every given secret, at step 6 (after the ingress filter). */
    ResponseEntity<Object> deliver(UUID id, long timestamp, String body, String... secrets) {
        String ts = Long.toString(timestamp);
        List<byte[]> macs = new ArrayList<>();
        for (String secret : secrets) {
            macs.add(HexFormat.of().parseHex(sign(secret, ts, body).substring(3)));
        }
        return webhooks.handle(id, ts, macs, body.getBytes(StandardCharsets.UTF_8), "application/json",
                "127.0.0.1");
    }

    long epochNow() {
        return dbNow().getEpochSecond();
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> body(ResponseEntity<Object> response) {
        return response.getBody() instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }
}
