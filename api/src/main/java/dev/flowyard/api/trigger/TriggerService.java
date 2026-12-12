package dev.flowyard.api.trigger;

import com.fasterxml.jackson.core.JsonPointer;
import com.fasterxml.jackson.databind.JsonNode;
import dev.flowyard.common.workflow.Scheduling;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.flowyard.api.trigger.SecretBox.Sealed;
import dev.flowyard.api.trigger.TriggerRepository.FiringRow;
import dev.flowyard.api.trigger.TriggerRepository.TriggerRow;
import dev.flowyard.api.web.BadRequestException;
import dev.flowyard.api.web.ConflictException;
import dev.flowyard.api.web.JsonSupport;
import dev.flowyard.api.web.NotFoundException;
import dev.flowyard.api.web.NulCharacters;
import dev.flowyard.api.workflow.LimitsProperties;
import dev.flowyard.api.workflow.WorkflowRepository;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Trigger management (ADR 0008, "Contract"): validation, CRUD, pause and resume, fire-now, secret rotation, history
 * and preview. Every change runs in one transaction under the trigger's row lock (503 after
 * {@code firing-lock-timeout}); {@code next_fire_at} is recomputed only when the schedule really changes (creation,
 * expression or time zone, a disabled to enabled transition), and {@code updated_at} only moves when a stored value
 * changes, so a repeated resume emits no {@code trigger.changed}.
 */
public class TriggerService {

    public static final String WEBHOOKS_UNAVAILABLE =
            "webhook triggers need operator authentication and FLOWYARD_TRIGGERS_SECRET_KEY";

    static final Pattern NAME = Pattern.compile("^[a-z0-9][a-z0-9._-]{0,62}$");
    static final Pattern PARAM = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]{0,63}$");
    static final int MAX_MAPPINGS = 50;
    /** Mapping names refused (ADR 0010): an outside caller does not choose its share of the pool. */
    static final java.util.Set<String> RESERVED_MAPPINGS = java.util.Set.of("tenant", "priority");
    static final int MAX_POINTER = 500;
    static final int UPCOMING = 5;
    static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'")
            .withZone(ZoneOffset.UTC);

    // ---- Input ----

    public record WorkflowInput(String name, Integer version) {
    }

    public record CronInput(String expression, String timezone, String missedRunPolicy, Integer catchUpLimit) {
    }

    /** {@code bodyParam}: absent means the default {@code payload}, an explicit null means none. */
    public record WebhookInput(JsonNode bodyParam, JsonNode mappings, Integer rateLimitPerMinute) {
    }

    /**
     * {@code tenant} and {@code priority}: optional overrides for every run the trigger starts (ADR 0010; null falls
     * back to the definition's {@code scheduling} block).
     */
    public record TriggerInput(String name, String kind, Boolean enabled, String description, WorkflowInput workflow,
            JsonNode params, CronInput cron, WebhookInput webhook, String tenant,
            @com.fasterxml.jackson.databind.annotation.JsonDeserialize(using = dev.flowyard.api.web.StrictInteger.class)
            Integer priority) {

        public TriggerInput(String name, String kind, Boolean enabled, String description, WorkflowInput workflow,
                JsonNode params, CronInput cron, WebhookInput webhook) {
            this(name, kind, enabled, description, workflow, params, cron, webhook, null, null);
        }
    }

    public record PreviewInput(String expression, String timezone, Integer count) {
    }

    public record FireInput(JsonNode params) {
    }

    /** A validated input. */
    private record Valid(String name, String kind, boolean enabled, String description, String workflowName,
            Integer workflowVersion, String paramsJson, CronSchedule schedule, String policy, Integer catchUpLimit,
            String bodyParam, String mappingsJson, Integer rateLimit, String tenant, Integer priority) {
    }

    /** A created trigger and, for a webhook, its secret (shown once). */
    public record Created(Map<String, Object> trigger, String secret) {
    }

    private final TriggerRepository triggers;
    private final TriggerFiring firing;
    private final WorkflowRepository workflows;
    private final CronSchedules schedules;
    private final SecretBox secrets;
    private final JsonSupport json;
    private final JdbcClient jdbc;
    private final TriggerProperties properties;
    private final LimitsProperties limits;
    private final WebhookSecretCache cache;
    private final boolean webhooksAvailable;
    private final TransactionTemplate tx;

    public TriggerService(TriggerRepository triggers, TriggerFiring firing, WorkflowRepository workflows,
            CronSchedules schedules, SecretBox secrets, JsonSupport json, JdbcClient jdbc,
            TriggerProperties properties, LimitsProperties limits, WebhookSecretCache cache,
            boolean webhooksAvailable, PlatformTransactionManager transactions) {
        this.triggers = triggers;
        this.firing = firing;
        this.workflows = workflows;
        this.schedules = schedules;
        this.secrets = secrets;
        this.json = json;
        this.jdbc = jdbc;
        this.properties = properties;
        this.limits = limits;
        this.cache = cache;
        this.webhooksAvailable = webhooksAvailable;
        this.tx = new TransactionTemplate(transactions);
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public boolean webhooksAvailable() {
        return webhooksAvailable;
    }

    // ---- Reads ----

    public List<Map<String, Object>> list(String kind, String workflow) {
        if (kind != null && !kind.equals("CRON") && !kind.equals("WEBHOOK")) {
            throw new BadRequestException("kind must be CRON or WEBHOOK");
        }
        List<TriggerRow> rows = triggers.list(kind, workflow, properties.maxTriggers());
        Map<UUID, FiringRow> last = new HashMap<>();
        triggers.lastFirings(rows.stream().map(TriggerRow::id).toList()).forEach(f -> last.put(f.triggerId(), f));
        Instant now = triggers.now();
        return rows.stream().map(row -> view(row, last.get(row.id()), now, false)).toList();
    }

    /** The trigger with {@code upcoming} (the detail view). */
    public Map<String, Object> get(UUID id) {
        return get(id, true);
    }

    /** The trigger object; {@code upcoming} only for the detail view. */
    public Map<String, Object> get(UUID id, boolean withUpcoming) {
        TriggerRow row = triggers.find(id).orElseThrow(() -> notFound(id));
        return view(row, lastFiring(id), triggers.now(), withUpcoming);
    }

    public Map<String, Object> firings(UUID id, Long beforeId, int limit) {
        if (limit < 1 || limit > 200) {
            throw new BadRequestException("limit must be between 1 and 200");
        }
        triggers.find(id).orElseThrow(() -> notFound(id));
        List<FiringRow> rows = triggers.firings(id, beforeId, limit + 1);
        boolean more = rows.size() > limit;
        List<FiringRow> page = more ? rows.subList(0, limit) : rows;
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", page.stream().map(TriggerService::firingView).toList());
        result.put("nextBeforeId", more ? page.getLast().id() : null);
        return result;
    }

    public Map<String, Object> preview(PreviewInput input) {
        if (input == null) {
            throw new BadRequestException("body is required");
        }
        int count = input.count() == null ? UPCOMING : input.count();
        if (count < 1 || count > 20) {
            throw new BadRequestException("count: must be between 1 and 20");
        }
        CronSchedule schedule = schedule(input.expression(), input.timezone(), "");
        Instant now = triggers.now();
        CronSchedule.MinInterval interval = checkSchedule(schedule, now, "");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("normalized", schedule.normalized());
        result.put("minIntervalSeconds", interval.seconds());
        result.put("nextFireTimes", schedule.upcoming(now, count).stream().map(ISO::format).toList());
        return result;
    }

    // ---- Changes ----

    public Created create(TriggerInput input) {
        Valid v = validate(input, null);
        UUID id = UUID.randomUUID();
        String secret = v.kind().equals("WEBHOOK") ? SecretBox.generateSecret() : null;
        try {
            tx.execute(status -> {
                triggers.lockCreation();
                if (triggers.count() >= properties.maxTriggers()) {
                    throw new ConflictException("at most " + properties.maxTriggers() + " triggers can exist "
                            + "(flowyard.triggers.max-triggers)");
                }
                Instant now = triggers.now();
                Instant next = v.schedule() == null ? null : v.schedule().next(now);
                Sealed sealed = secret == null ? null : secrets.seal(id, 1, secret);
                jdbc.sql("""
                                INSERT INTO trigger_def (id, name, kind, workflow_name, workflow_version, params, enabled,
                                    description, cron_expression, timezone, missed_run_policy, catch_up_limit,
                                    next_fire_at, secret_enc, secret_key_id, secret_hint, secret_revision,
                                    secret_rotated_at, body_param, mappings, rate_limit_per_minute, tenant, priority)
                                VALUES (:id, :name, :kind, :workflowName, :workflowVersion, CAST(:params AS jsonb),
                                    :enabled, :description, :cron, :timezone, :policy, :catchUpLimit, :next, :secretEnc,
                                    :secretKeyId, :secretHint, :revision, NULL, :bodyParam, CAST(:mappings AS jsonb),
                                    :rateLimit, :tenant, CAST(:priority AS smallint))""")
                        .param("id", id).param("name", v.name()).param("kind", v.kind())
                        .param("workflowName", v.workflowName()).param("workflowVersion", v.workflowVersion())
                        .param("params", v.paramsJson()).param("enabled", v.enabled())
                        .param("description", v.description())
                        .param("cron", v.schedule() == null ? null : v.schedule().expression())
                        .param("timezone", v.schedule() == null ? null : v.schedule().zone().getId())
                        .param("policy", v.policy()).param("catchUpLimit", v.catchUpLimit())
                        .param("next", utc(next))
                        .param("secretEnc", sealed == null ? null : sealed.ciphertext())
                        .param("secretKeyId", sealed == null ? null : sealed.keyId())
                        .param("secretHint", secret == null ? null : hint(secret))
                        .param("revision", secret == null ? 0 : 1)
                        .param("bodyParam", v.bodyParam()).param("mappings", v.mappingsJson())
                        .param("rateLimit", v.rateLimit())
                        .param("tenant", v.tenant()).param("priority", v.priority())
                        .update();
                return null;
            });
        } catch (DuplicateKeyException e) {
            throw new ConflictException("name '" + v.name() + "' is already taken");
        }
        return new Created(get(id, false), secret);
    }

    public Map<String, Object> update(UUID id, TriggerInput input) {
        Valid v = validate(input, id);
        try {
            locked(id, row -> {
                if (!row.kind().equals(v.kind())) {
                    throw new BadRequestException("kind: cannot be changed (the trigger is " + row.kind() + ")");
                }
                Instant now = triggers.now();
                OffsetDateTime next = row.nextFireAt();
                if (row.isCron()) {
                    CronSchedule old = schedules.get(row.cronExpression(), row.timezone());
                    boolean scheduleChanged = !old.normalized().equals(v.schedule().normalized())
                            || !old.zone().equals(v.schedule().zone());
                    if (scheduleChanged || (!row.enabled() && v.enabled())) {
                        next = utc(v.schedule().next(now));
                    }
                }
                boolean changed = !row.name().equals(v.name())
                        || !Objects.equals(row.description(), v.description())
                        || !row.workflowName().equals(v.workflowName())
                        || !Objects.equals(row.workflowVersion(), v.workflowVersion())
                        || !json.tree(row.params()).equals(json.tree(v.paramsJson()))
                        || !Objects.equals(row.tenant(), v.tenant())
                        || !Objects.equals(row.priority(), v.priority())
                        || row.enabled() != v.enabled()
                        || !Objects.equals(row.nextFireAt(), next)
                        || (row.isCron() && (!row.cronExpression().equals(v.schedule().expression())
                                || !row.timezone().equals(v.schedule().zone().getId())
                                || !row.missedRunPolicy().equals(v.policy())
                                || !row.catchUpLimit().equals(v.catchUpLimit())))
                        || (row.isWebhook() && (!Objects.equals(row.bodyParam(), v.bodyParam())
                                || !json.tree(row.mappings()).equals(json.tree(v.mappingsJson()))
                                || !Objects.equals(row.rateLimitPerMinute(), v.rateLimit())));
                if (!changed) {
                    return;
                }
                jdbc.sql("""
                                UPDATE trigger_def SET name = :name, description = :description,
                                    workflow_name = :workflowName, workflow_version = :workflowVersion,
                                    params = CAST(:params AS jsonb), enabled = :enabled, cron_expression = :cron,
                                    timezone = :timezone, missed_run_policy = :policy, catch_up_limit = :catchUpLimit,
                                    next_fire_at = :next, body_param = :bodyParam, mappings = CAST(:mappings AS jsonb),
                                    rate_limit_per_minute = :rateLimit, tenant = :tenant,
                                    priority = CAST(:priority AS smallint), updated_at = clock_timestamp()
                                WHERE id = :id""")
                        .param("id", id).param("name", v.name()).param("description", v.description())
                        .param("workflowName", v.workflowName()).param("workflowVersion", v.workflowVersion())
                        .param("params", v.paramsJson()).param("enabled", v.enabled())
                        .param("cron", v.schedule() == null ? null : v.schedule().expression())
                        .param("timezone", v.schedule() == null ? null : v.schedule().zone().getId())
                        .param("policy", v.policy()).param("catchUpLimit", v.catchUpLimit())
                        .param("next", next).param("bodyParam", v.bodyParam()).param("mappings", v.mappingsJson())
                        .param("rateLimit", v.rateLimit())
                        .param("tenant", v.tenant()).param("priority", v.priority())
                        .update();
            });
        } catch (DuplicateKeyException e) {
            throw new ConflictException("name '" + v.name() + "' is already taken");
        }
        cache.invalidate(id);
        return get(id, false);
    }

    public void delete(UUID id) {
        int deleted = jdbc.sql("DELETE FROM trigger_def WHERE id = :id").param("id", id).update();
        if (deleted == 0) {
            throw notFound(id);
        }
        cache.invalidate(id);
    }

    public Map<String, Object> pause(UUID id) {
        locked(id, row -> {
            if (row.enabled()) {
                jdbc.sql("UPDATE trigger_def SET enabled = false, updated_at = clock_timestamp() WHERE id = :id")
                        .param("id", id).update();
            }
        });
        cache.invalidate(id);
        return get(id, false);
    }

    /** Paused time is never caught up: a real false to true transition starts from the next slot after now. */
    public Map<String, Object> resume(UUID id) {
        locked(id, row -> {
            if (!row.enabled()) {
                Instant next = row.isCron() ? schedules.get(row.cronExpression(), row.timezone()).next(triggers.now())
                        : null;
                jdbc.sql("UPDATE trigger_def SET enabled = true, next_fire_at = :next, updated_at = clock_timestamp() "
                                + "WHERE id = :id")
                        .param("next", utc(next)).param("id", id).update();
            }
        });
        cache.invalidate(id);
        return get(id, false);
    }

    public Map<String, Object> fire(UUID id, FireInput input) {
        JsonNode params = input == null ? null : input.params();
        if (params != null && !params.isNull()) {
            if (!params.isObject()) {
                throw new BadRequestException("params: must be a JSON object");
            }
            List<String> nul = NulCharacters.find(params, "params");
            if (!nul.isEmpty()) {
                throw new BadRequestException(String.join(", ", nul)
                        + ": contains the character U+0000, which cannot be stored");
            }
        }
        TriggerFiring.ManualResult result = firing.fireNow(id, params, webhooksAvailable);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("firing", firingView(result.firing()));
        if (result.runId() == null) {
            body.put("run", null);
        } else {
            Map<String, Object> run = new LinkedHashMap<>();
            run.put("id", result.runId());
            run.put("state", "RUNNING");
            body.put("run", run);
        }
        return body;
    }

    /**
     * A new secret, revision + 1; the old one stays valid for {@code secret-rotation-grace}. A current ciphertext
     * that cannot be decrypted (unknown key) is discarded instead: a recovery rotation without a previous secret.
     */
    public Map<String, Object> rotate(UUID id) {
        String secret = SecretBox.generateSecret();
        Map<String, Object> result = new LinkedHashMap<>();
        locked(id, row -> {
            if (!row.isWebhook()) {
                throw new ConflictException("only webhook triggers have a secret");
            }
            if (!webhooksAvailable) {
                throw new ConflictException(WEBHOOKS_UNAVAILABLE);
            }
            Instant now = triggers.now();
            int revision = row.secretRevision() + 1;
            boolean readable = secrets.open(id, row.secretRevision(), row.secretEnc(), row.secretKeyId()) != null;
            Sealed sealed = secrets.seal(id, revision, secret);
            Instant until = readable ? now.plus(properties.webhook().secretRotationGrace()) : null;
            jdbc.sql("""
                            UPDATE trigger_def SET secret_enc = :enc, secret_key_id = :keyId, secret_hint = :hint,
                                secret_revision = :revision, secret_rotated_at = clock_timestamp(),
                                previous_secret_enc = :previousEnc, previous_secret_key_id = :previousKeyId,
                                previous_secret_until = :until, updated_at = clock_timestamp()
                            WHERE id = :id""")
                    .param("enc", sealed.ciphertext()).param("keyId", sealed.keyId()).param("hint", hint(secret))
                    .param("revision", revision)
                    .param("previousEnc", readable ? row.secretEnc() : null)
                    .param("previousKeyId", readable ? row.secretKeyId() : null)
                    .param("until", utc(until)).param("id", id).update();
            result.put("secret", secret);
            result.put("secretHint", hint(secret));
            result.put("secretRevision", revision);
            result.put("previousSecretValidUntil", until == null ? null : ISO.format(until));
        });
        cache.invalidate(id);
        return result;
    }

    // ---- Helpers ----

    private interface RowWork {
        void apply(TriggerRow row);
    }

    /** {@code work} under the row lock, with the firing timeouts; 404 for an unknown id, 503 on lock timeout. */
    private void locked(UUID id, RowWork work) {
        try {
            tx.execute(status -> {
                triggers.setLocalTimeouts(properties.firingStatementTimeout().toMillis(),
                        properties.firingIdleTimeout().toMillis(), properties.firingLockTimeout().toMillis());
                TriggerRow row = triggers.lock(id, false, true).orElseThrow(() -> notFound(id));
                work.apply(row);
                return null;
            });
        } catch (DuplicateKeyException e) {
            throw e;
        } catch (DataAccessException e) {
            if (TriggerFiring.isTimeout(e)) {
                throw new TriggerFiring.TriggerBusyException();
            }
            throw e;
        }
    }

    private FiringRow lastFiring(UUID id) {
        List<FiringRow> rows = triggers.firings(id, null, 1);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    static NotFoundException notFound(UUID id) {
        return new NotFoundException("trigger " + id + " not found");
    }

    private static String hint(String secret) {
        return secret.substring(secret.length() - 4);
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    static String iso(OffsetDateTime time) {
        return time == null ? null : ISO.format(time.toInstant());
    }

    private CronSchedule schedule(String expression, String timezone, String prefix) {
        String normalized;
        try {
            normalized = CronSchedule.normalize(expression);
        } catch (CronSchedule.InvalidCronException e) {
            throw new BadRequestException(prefix + "expression: " + e.getMessage());
        }
        try {
            CronSchedule.zone(timezone);
        } catch (CronSchedule.InvalidCronException e) {
            throw new BadRequestException(prefix + "timezone: " + e.getMessage());
        }
        return CronSchedule.parse(expression.strip(), timezone);
    }

    /** The minimum interval and "fires at least once"; 400 naming the field otherwise. */
    private CronSchedule.MinInterval checkSchedule(CronSchedule schedule, Instant now, String prefix) {
        CronSchedule.MinInterval interval = schedule.minInterval();
        long min = properties.minCronInterval().toSeconds();
        if (interval.seconds() < min) {
            throw new BadRequestException(prefix + "expression: fires more often than every " + min + " s ("
                    + interval.describe() + ")");
        }
        if (schedule.next(now) == null) {
            throw new BadRequestException(prefix + "expression: never fires");
        }
        return interval;
    }

    private Valid validate(TriggerInput in, UUID existing) {
        if (in == null) {
            throw new BadRequestException("body is required");
        }
        if (in.name() == null || !NAME.matcher(in.name()).matches()) {
            throw new BadRequestException("name: must be 1 to 63 of [a-z0-9._-], starting with a letter or digit");
        }
        if (!"CRON".equals(in.kind()) && !"WEBHOOK".equals(in.kind())) {
            throw new BadRequestException("kind: must be CRON or WEBHOOK");
        }
        if (in.description() != null && in.description().length() > 500) {
            throw new BadRequestException("description: must be at most 500 characters");
        }
        if (in.description() != null && in.description().indexOf('\0') >= 0) {
            throw new BadRequestException("description: contains the character U+0000, which cannot be stored");
        }
        if (in.workflow() == null || in.workflow().name() == null || in.workflow().name().isEmpty()
                || in.workflow().name().length() > 200) {
            throw new BadRequestException("workflow.name: is required (1 to 200 characters)");
        }
        Integer version = in.workflow().version();
        if (version != null && version < 1) {
            throw new BadRequestException("workflow.version: must be at least 1");
        }
        if ((version == null ? workflows.findLatest(in.workflow().name())
                : workflows.find(in.workflow().name(), version)).isEmpty()) {
            throw new BadRequestException(version == null
                    ? "workflow.name: workflow '" + in.workflow().name() + "' not found"
                    : "workflow.version: workflow '" + in.workflow().name() + "' has no version " + version);
        }
        String paramsJson = paramsJson(in.params());
        if (in.tenant() != null && !Scheduling.validTenant(in.tenant())) {
            throw new BadRequestException("tenant: must match " + Scheduling.TENANT_PATTERN.pattern());
        }
        if (in.priority() != null && !Scheduling.validPriority(in.priority())) {
            throw new BadRequestException("priority: must be between 0 and 9");
        }
        boolean enabled = in.enabled() == null || in.enabled();
        if (in.kind().equals("CRON")) {
            if (in.webhook() != null) {
                throw new BadRequestException("webhook: must be absent for a CRON trigger");
            }
            if (in.cron() == null) {
                throw new BadRequestException("cron: is required for a CRON trigger");
            }
            CronSchedule schedule = schedule(in.cron().expression(), in.cron().timezone(), "cron.");
            checkSchedule(schedule, triggers.now(), "cron.");
            String policy = in.cron().missedRunPolicy() == null ? "RUN_ONCE" : in.cron().missedRunPolicy();
            if (!List.of("SKIP", "RUN_ONCE", "RUN_ALL").contains(policy)) {
                throw new BadRequestException("cron.missedRunPolicy: must be SKIP, RUN_ONCE or RUN_ALL");
            }
            int limit = in.cron().catchUpLimit() == null ? 10 : in.cron().catchUpLimit();
            if (limit < 1 || limit > 100) {
                throw new BadRequestException("cron.catchUpLimit: must be between 1 and 100");
            }
            return new Valid(in.name(), in.kind(), enabled, in.description(), in.workflow().name(), version,
                    paramsJson, schedule, policy, limit, null, "{}", null, in.tenant(), in.priority());
        }
        if (in.cron() != null) {
            throw new BadRequestException("cron: must be absent for a WEBHOOK trigger");
        }
        if (existing == null && !webhooksAvailable) {
            throw new BadRequestException(WEBHOOKS_UNAVAILABLE);
        }
        WebhookInput w = in.webhook() == null ? new WebhookInput(null, null, null) : in.webhook();
        String bodyParam = "payload";
        if (w.bodyParam() != null) {
            if (w.bodyParam().isNull()) {
                bodyParam = null;
            } else if (!w.bodyParam().isTextual() || !PARAM.matcher(w.bodyParam().textValue()).matches()) {
                throw new BadRequestException("webhook.bodyParam: must match [A-Za-z_][A-Za-z0-9_]{0,63} or be null");
            } else {
                bodyParam = w.bodyParam().textValue();
            }
        }
        String mappings = mappingsJson(w.mappings());
        int rate = w.rateLimitPerMinute() == null ? properties.webhook().defaultRateLimitPerMinute()
                : w.rateLimitPerMinute();
        if (rate < 1 || rate > 600) {
            throw new BadRequestException("webhook.rateLimitPerMinute: must be between 1 and 600");
        }
        return new Valid(in.name(), in.kind(), enabled, in.description(), in.workflow().name(), version, paramsJson,
                null, null, null, bodyParam, mappings, rate, in.tenant(), in.priority());
    }

    private String paramsJson(JsonNode params) {
        if (params == null || params.isNull()) {
            return "{}";
        }
        if (!params.isObject()) {
            throw new BadRequestException("params: must be a JSON object");
        }
        List<String> nul = NulCharacters.find(params, "params");
        if (!nul.isEmpty()) {
            throw new BadRequestException(String.join(", ", nul)
                    + ": contains the character U+0000, which cannot be stored");
        }
        String text = json.write(params);
        int size = text.getBytes(StandardCharsets.UTF_8).length;
        if (size > limits.maxInputBytes()) {
            throw new BadRequestException("params: is " + size + " bytes; the limit (max-input-bytes) is "
                    + limits.maxInputBytes());
        }
        return text;
    }

    private String mappingsJson(JsonNode mappings) {
        if (mappings == null || mappings.isNull()) {
            return "{}";
        }
        if (!mappings.isObject()) {
            throw new BadRequestException("webhook.mappings: must be an object of param name to JSON Pointer");
        }
        if (mappings.size() > MAX_MAPPINGS) {
            throw new BadRequestException("webhook.mappings: at most " + MAX_MAPPINGS + " entries");
        }
        for (Iterator<Map.Entry<String, JsonNode>> it = mappings.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> entry = it.next();
            String field = "webhook.mappings." + entry.getKey();
            if (RESERVED_MAPPINGS.contains(entry.getKey())) {
                throw new BadRequestException("webhook.mappings: '" + entry.getKey() + "' cannot be mapped: a webhook "
                        + "caller does not choose the run's tenant or priority; set them on the trigger");
            }
            if (!PARAM.matcher(entry.getKey()).matches()) {
                throw new BadRequestException("webhook.mappings: param name '"
                        + (entry.getKey().length() > 64 ? entry.getKey().substring(0, 64) + "..." : entry.getKey())
                        + "' must match [A-Za-z_][A-Za-z0-9_]{0,63}");
            }
            JsonNode pointer = entry.getValue();
            if (!pointer.isTextual() || pointer.textValue().length() > MAX_POINTER
                    || pointer.textValue().indexOf('\0') >= 0) {
                throw new BadRequestException(field + ": must be a JSON Pointer of at most " + MAX_POINTER
                        + " characters");
            }
            try {
                JsonPointer.compile(pointer.textValue());
            } catch (IllegalArgumentException e) {
                throw new BadRequestException(field + ": is not a JSON Pointer (RFC 6901), e.g. /ref");
            }
        }
        return json.write(mappings);
    }

    // ---- Views (ADR 0008, "Trigger object" and "Firing object") ----

    Map<String, Object> view(TriggerRow row, FiringRow last, Instant now, boolean withUpcoming) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", row.id());
        view.put("name", row.name());
        view.put("kind", row.kind());
        view.put("enabled", row.enabled());
        view.put("description", row.description());
        Map<String, Object> workflow = new LinkedHashMap<>();
        workflow.put("name", row.workflowName());
        workflow.put("version", row.workflowVersion());
        view.put("workflow", workflow);
        view.put("params", json.tree(row.params()));
        view.put("tenant", row.tenant());
        view.put("priority", row.priority());
        CronSchedule schedule = null;
        if (row.isCron()) {
            schedule = schedules.get(row.cronExpression(), row.timezone());
            Map<String, Object> cron = new LinkedHashMap<>();
            cron.put("expression", row.cronExpression());
            cron.put("normalized", schedule.normalized());
            cron.put("timezone", row.timezone());
            cron.put("missedRunPolicy", row.missedRunPolicy());
            cron.put("catchUpLimit", row.catchUpLimit());
            cron.put("nextFireAt", iso(row.nextFireAt()));
            view.put("cron", cron);
            view.put("webhook", null);
        } else {
            view.put("cron", null);
            Map<String, Object> webhook = new LinkedHashMap<>();
            webhook.put("path", "/hooks/" + row.id());
            webhook.put("available", webhooksAvailable);
            webhook.put("secretReadable",
                    secrets.open(row.id(), row.secretRevision(), row.secretEnc(), row.secretKeyId()) != null);
            webhook.put("bodyParam", row.bodyParam());
            webhook.put("mappings", json.tree(row.mappings()));
            webhook.put("rateLimitPerMinute", row.rateLimitPerMinute());
            webhook.put("secretHint", row.secretHint());
            webhook.put("secretRevision", row.secretRevision());
            webhook.put("secretRotatedAt", iso(row.secretRotatedAt()));
            webhook.put("previousSecretValidUntil", row.previousSecretEnc() == null ? null
                    : iso(row.previousSecretUntil()));
            view.put("webhook", webhook);
        }
        view.put("lastFiring", last == null ? null : firingView(last));
        view.put("createdAt", iso(row.createdAt()));
        view.put("updatedAt", iso(row.updatedAt()));
        if (withUpcoming) {
            List<String> upcoming = new ArrayList<>();
            if (schedule != null && row.enabled()) {
                schedule.upcoming(now, UPCOMING).forEach(t -> upcoming.add(ISO.format(t)));
            }
            view.put("upcoming", upcoming);
        }
        return view;
    }

    static Map<String, Object> firingView(FiringRow f) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", f.id());
        view.put("triggerId", f.triggerId());
        view.put("source", f.source());
        view.put("scheduledFor", iso(f.scheduledFor()));
        view.put("firedAt", iso(f.firedAt()));
        view.put("outcome", f.outcome());
        view.put("reason", f.reason());
        view.put("runId", f.runId());
        view.put("missedCount", f.missedCount());
        view.put("missedCountCapped", f.missedCountCapped());
        view.put("leaderEpoch", f.leaderEpoch());
        return view;
    }

    /** A JSON object for the given params, for callers outside this package. */
    public ObjectNode emptyObject() {
        return (ObjectNode) json.tree("{}");
    }
}
