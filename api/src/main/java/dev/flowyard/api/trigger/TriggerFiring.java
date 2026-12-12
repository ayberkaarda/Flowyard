package dev.flowyard.api.trigger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.flowyard.api.run.RunCreator;
import dev.flowyard.api.trigger.SlotPlanner.Decision;
import dev.flowyard.api.trigger.SlotPlanner.Policy;
import dev.flowyard.api.trigger.TriggerRepository.FiringRow;
import dev.flowyard.api.trigger.TriggerRepository.NewFiring;
import dev.flowyard.api.trigger.TriggerRepository.TriggerRow;
import dev.flowyard.api.web.BadRequestException;
import dev.flowyard.api.web.ConflictException;
import dev.flowyard.api.web.HttpProblemException;
import dev.flowyard.api.web.InvalidWorkflowException;
import dev.flowyard.api.web.JsonSupport;
import dev.flowyard.api.web.NotFoundException;
import dev.flowyard.api.workflow.LimitsProperties;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Every firing of a trigger (ADR 0008, "Firing"): the leader's schedule units, fire-now and webhook deliveries. One
 * transaction per firing locks the trigger row first, takes the final decision under the lock with the database
 * clock, creates the run inside one JDBC savepoint ({@link RunCreator}, no transactional proxy inside it), moves the
 * cursor (scheduled firings only) and inserts the firing row with its final values. A run-creation failure rolls back
 * to the savepoint and commits a {@code FAILED} row in the same transaction, without giving up the lock; any other
 * error rolls the whole unit back. The unique keys of {@code trigger_firing} are the backstop when the lock is not
 * honoured.
 */
public class TriggerFiring {

    private static final Logger log = LoggerFactory.getLogger(TriggerFiring.class);

    /** Test hooks; every method is a no-op in production. */
    public interface Hooks {

        Hooks NONE = new Hooks() {
        };

        /** {@code false} bypasses the row lock (plain {@code SELECT}): only the unique keys remain. */
        default boolean lockRows() {
            return true;
        }

        /** Inside the transaction, before the row is locked. */
        default void beforeLock(UUID triggerId, String source) {
        }

        /** Right after the row was locked. */
        default void afterLock(UUID triggerId, String source) {
        }

        /** A webhook delivery was looked up by its deduplication key (under the lock, unless it is bypassed). */
        default void afterDuplicateCheck(UUID triggerId) {
        }

        /** After the run creation (or its failure), still inside the outer transaction. */
        default void afterRunCreation(UUID triggerId, TransactionStatus outer) {
        }
    }

    /** What a schedule unit did. */
    public enum UnitOutcome {
        /** Another transaction holds the row ({@code SKIP LOCKED}); retried by a later pass. */
        LOCKED_ELSEWHERE,
        /** Nothing was due (or the trigger is gone, paused or changed). */
        NOTHING,
        /** A row was written: a run started or failed, or slots were skipped. */
        WRITTEN
    }

    public record UnitResult(UnitOutcome outcome, int catchUpLimit, FiringRow firing) {
    }

    /** A manual firing: the row and the run ({@code null} when run creation failed). */
    public record ManualResult(FiringRow firing, UUID runId) {
    }

    /** A signed webhook request that passed the ingress checks. */
    public record Delivery(String timestamp, List<byte[]> signatures, byte[] body, JsonNode parsedBody,
            byte[] dedupeKey) {

        /** {@code SHA-256("v1" || 0x00 || timestamp || "." || body)}: the signed bytes, whichever secret signed them. */
        public static byte[] dedupeKey(String timestamp, byte[] body) {
            try {
                MessageDigest sha = MessageDigest.getInstance("SHA-256");
                sha.update("v1".getBytes(StandardCharsets.US_ASCII));
                sha.update((byte) 0);
                sha.update(timestamp.getBytes(StandardCharsets.US_ASCII));
                sha.update((byte) '.');
                sha.update(body);
                return sha.digest();
            } catch (java.security.NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }

        /** The bytes the sender signed: {@code timestamp + "." + body}. */
        public byte[] signedBytes() {
            byte[] prefix = (timestamp + ".").getBytes(StandardCharsets.US_ASCII);
            byte[] signed = new byte[prefix.length + body.length];
            System.arraycopy(prefix, 0, signed, 0, prefix.length);
            System.arraycopy(body, 0, signed, prefix.length, body.length);
            return signed;
        }
    }

    public enum WebhookStatus { STARTED, FAILED, DUPLICATE, UNAUTHORIZED, KEY_MISMATCH, STALE, PAUSED, RATE_LIMITED }

    /** The final answer to a webhook delivery; {@code firing} for STARTED, FAILED and DUPLICATE. */
    public record WebhookAnswer(WebhookStatus status, FiringRow firing, long retryAfterSeconds) {
    }

    private final TriggerRepository triggers;
    private final RunCreator runs;
    private final CronSchedules schedules;
    private final SlotPlanner planner;
    private final SecretBox secrets;
    private final JsonSupport json;
    private final TriggerProperties properties;
    private final LimitsProperties limits;
    private final TriggerMetrics metrics;
    private final TransactionTemplate outer;
    private final TransactionTemplate nested;
    private volatile Hooks hooks = Hooks.NONE;

    public TriggerFiring(TriggerRepository triggers, RunCreator runs, CronSchedules schedules, SlotPlanner planner,
            SecretBox secrets, JsonSupport json, TriggerProperties properties, LimitsProperties limits,
            TriggerMetrics metrics, PlatformTransactionManager transactions) {
        this.triggers = triggers;
        this.runs = runs;
        this.schedules = schedules;
        this.planner = planner;
        this.secrets = secrets;
        this.json = json;
        this.properties = properties;
        this.limits = limits;
        this.metrics = metrics;
        this.outer = new TransactionTemplate(transactions);
        this.outer.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
        this.outer.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.nested = new TransactionTemplate(transactions);
        this.nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
    }

    public void setHooks(Hooks hooks) {
        this.hooks = hooks == null ? Hooks.NONE : hooks;
    }

    // ---- Schedule (leader loop) ----

    /** One slot decision of one trigger, in one transaction; {@code epoch} is the current term's. */
    public UnitResult scheduleUnit(UUID id, long epoch) {
        Outcome<UnitResult> result = inTransaction(null, status -> {
            hooks.beforeLock(id, "SCHEDULE");
            Optional<TriggerRow> locked = triggers.lock(id, true, hooks.lockRows());
            if (locked.isEmpty()) {
                return new Outcome<>(new UnitResult(UnitOutcome.LOCKED_ELSEWHERE, 0, null), null);
            }
            hooks.afterLock(id, "SCHEDULE");
            TriggerRow row = locked.get();
            Instant now = triggers.now();
            int limit = row.catchUpLimit() == null ? 1 : row.catchUpLimit();
            if (!row.enabled() || !row.isCron() || row.nextFireAt() == null
                    || row.nextFireAt().toInstant().isAfter(now)) {
                return new Outcome<>(new UnitResult(UnitOutcome.NOTHING, limit, null), null);
            }
            CronSchedule schedule = schedules.get(row.cronExpression(), row.timezone());
            Policy policy = Policy.valueOf(row.missedRunPolicy());
            Decision decision = planner.plan(schedule::next, row.nextFireAt().toInstant(), now,
                    properties.misfireThreshold(), policy, limit);
            if (decision.reason() != null && decision.reason().equals(SlotPlanner.REASON_BACKLOG)) {
                log.warn("Trigger {} ({}): the backlog of missed slots is too large to walk; skipping it up to now",
                        row.name(), row.id());
            }
            FiringRow firing;
            if (decision.action() == SlotPlanner.Action.SKIP) {
                triggers.moveCursor(id, decision.nextFireAt());
                firing = triggers.insertFiring(new NewFiring(id, "CATCH_UP", decision.scheduledFor(), null, "SKIPPED", decision.reason(),
                        decision.missedCount(), decision.capped(), null, epoch));
            } else {
                Created created = createRun(row, staticParams(row), true, decision.source());
                hooks.afterRunCreation(id, status);
                triggers.moveCursor(id, decision.nextFireAt());
                firing = triggers.insertFiring(new NewFiring(id, decision.source(), decision.scheduledFor(), null,
                        created.outcome(), created.reason(), decision.missedCount(), decision.capped(),
                        created.runId(), epoch));
            }
            return new Outcome<>(new UnitResult(UnitOutcome.WRITTEN, limit, firing), policy.name() + "/"
                    + (decision.missedCount() == null ? 0 : decision.missedCount()));
        });
        if (result.value().outcome() == UnitOutcome.WRITTEN) {
            FiringRow firing = result.value().firing();
            metrics.firing("CRON", firing.source(), firing.outcome());
            if (firing.missedCount() != null) {
                String[] missed = result.note().split("/");
                metrics.missedSlots(missed[0], Integer.parseInt(missed[1]));
            }
            if ("SCHEDULE".equals(firing.source()) && firing.scheduledFor() != null) {
                metrics.fireDelay(Duration.between(firing.scheduledFor(), firing.firedAt()));
            }
        }
        return result.value();
    }

    // ---- Fire now ----

    /**
     * A {@code MANUAL} firing: works while paused, never reads or moves {@code next_fire_at}. {@code extraParams}
     * (an object or null) is merged over the static params. 413 when the merged params are too large, 409 for a
     * webhook trigger when webhooks are unavailable, 503 on lock timeout; nothing is recorded then.
     */
    public ManualResult fireNow(UUID id, JsonNode extraParams, boolean webhooksAvailable) {
        Outcome<ManualResult> result = inTransaction(properties.firingLockTimeout(), status -> {
            hooks.beforeLock(id, "MANUAL");
            TriggerRow row = triggers.lock(id, false, hooks.lockRows())
                    .orElseThrow(() -> new NotFoundException("trigger " + id + " not found"));
            hooks.afterLock(id, "MANUAL");
            if (row.isWebhook() && !webhooksAvailable) {
                throw new ConflictException(TriggerService.WEBHOOKS_UNAVAILABLE);
            }
            ObjectNode params = staticParams(row);
            if (extraParams != null && extraParams.isObject()) {
                params.setAll((ObjectNode) extraParams);
            }
            checkSize(params);
            Created created = createRun(row, params, false, "MANUAL");
            hooks.afterRunCreation(id, status);
            FiringRow firing = triggers.insertFiring(new NewFiring(id, "MANUAL", null, null, created.outcome(),
                    created.reason(), null, false, created.runId(), null));
            return new Outcome<>(new ManualResult(firing, created.runId()), row.kind());
        });
        metrics.firing(result.note(), "MANUAL", result.value().firing().outcome());
        return result.value();
    }

    // ---- Webhook ----

    /**
     * The final decision on a webhook delivery under the row lock (ADR 0008, step 9): a known delivery answers its
     * stored result; then freshness by the database clock, the credential against the locked row's secrets,
     * paused, the cluster-wide rate limit; otherwise the run is created. Rejections write nothing.
     */
    public WebhookAnswer webhook(UUID id, Delivery delivery) {
        Outcome<WebhookAnswer> result = inTransaction(properties.firingLockTimeout(), status -> {
            hooks.beforeLock(id, "WEBHOOK");
            Optional<TriggerRow> locked = triggers.lock(id, false, hooks.lockRows());
            if (locked.isEmpty() || !locked.get().isWebhook()) {
                return answer(WebhookStatus.UNAUTHORIZED);
            }
            hooks.afterLock(id, "WEBHOOK");
            TriggerRow row = locked.get();
            Instant now = triggers.now();
            // The credential first: a receipt (firing, run, reason) is only disclosed to a valid signature.
            WebhookStatus credential = verify(row, delivery, now);
            if (credential != null) {
                return answer(credential);
            }
            Optional<FiringRow> known = triggers.findByDedupeKey(id, delivery.dedupeKey());
            hooks.afterDuplicateCheck(id);
            if (known.isPresent()) {
                return new Outcome<>(new WebhookAnswer(WebhookStatus.DUPLICATE, known.get(), 0), null);
            }
            long timestamp = Long.parseLong(delivery.timestamp());
            // In milliseconds: whole seconds would stretch the window by up to one second.
            if (Math.abs(now.toEpochMilli() - timestamp * 1000) > properties.webhook().timestampTolerance().toMillis()) {
                return answer(WebhookStatus.STALE);
            }
            if (!row.enabled()) {
                return answer(WebhookStatus.PAUSED);
            }
            TriggerRepository.RecentFirings recent = triggers.recentRateLimited(id, now);
            int limit = row.rateLimitPerMinute() == null ? properties.webhook().defaultRateLimitPerMinute()
                    : row.rateLimitPerMinute();
            if (recent.count() >= limit) {
                long wait = recent.oldest() == null ? 1 : (long) Math.ceil(Duration.between(now,
                        recent.oldest().toInstant().plusSeconds(60)).toMillis() / 1000.0);
                return new Outcome<>(new WebhookAnswer(WebhookStatus.RATE_LIMITED, null, Math.max(1, wait)), null);
            }
            ObjectNode params = PayloadMapping.apply(staticParams(row), delivery.parsedBody(), row.bodyParam(),
                    json.tree(row.mappings()));
            checkSize(params);
            Created created = createRun(row, params, false, "WEBHOOK");
            hooks.afterRunCreation(id, status);
            FiringRow firing = triggers.insertFiring(new NewFiring(id, "WEBHOOK", null, delivery.dedupeKey(),
                    created.outcome(), created.reason(), null, false, created.runId(), null));
            return new Outcome<>(new WebhookAnswer(created.runId() != null ? WebhookStatus.STARTED
                    : WebhookStatus.FAILED, firing, 0), null);
        });
        FiringRow firing = result.value().firing();
        if (firing != null && result.value().status() != WebhookStatus.DUPLICATE) {
            metrics.firing("WEBHOOK", "WEBHOOK", firing.outcome());
        }
        return result.value();
    }

    /**
     * Null when one of the signatures matches the current secret, or the previous one within its grace by the
     * database clock. An unreadable current secret is a key mismatch, also when the previous one still decrypts.
     * Every candidate is compared, so the time taken does not tell which one matched.
     */
    private WebhookStatus verify(TriggerRow row, Delivery delivery, Instant now) {
        String current = secrets.open(row.id(), row.secretRevision(), row.secretEnc(), row.secretKeyId());
        if (current == null) {
            return WebhookStatus.KEY_MISMATCH;
        }
        String previous = null;
        if (row.previousSecretEnc() != null && row.previousSecretUntil() != null
                && row.previousSecretUntil().toInstant().isAfter(now)) {
            previous = secrets.open(row.id(), row.secretRevision() - 1, row.previousSecretEnc(),
                    row.previousSecretKeyId());
        }
        byte[] signed = delivery.signedBytes();
        boolean match = false;
        for (String secret : new String[] {current, previous}) {
            if (secret == null) {
                continue;
            }
            byte[] expected = SecretBox.hmac(secret.getBytes(StandardCharsets.UTF_8), signed);
            for (byte[] signature : delivery.signatures()) {
                match |= MessageDigest.isEqual(expected, signature);
            }
        }
        return match ? null : WebhookStatus.UNAUTHORIZED;
    }

    private static Outcome<WebhookAnswer> answer(WebhookStatus status) {
        return new Outcome<>(new WebhookAnswer(status, null, 0), null);
    }

    // ---- Shared ----

    private record Outcome<T>(T value, String note) {
    }

    private record Created(UUID runId, String reason) {

        String outcome() {
            return runId != null ? "STARTED" : "FAILED";
        }
    }

    /**
     * Runs {@code work} in the outer transaction with the firing timeouts; {@code lockTimeout} null for the loop
     * (it uses {@code SKIP LOCKED}). A lock or statement timeout is a 503 with {@code Retry-After: 1}.
     */
    private <T> Outcome<T> inTransaction(Duration lockTimeout, Function<TransactionStatus, Outcome<T>> work) {
        try {
            return outer.execute(status -> {
                triggers.setLocalTimeouts(properties.firingStatementTimeout().toMillis(),
                        properties.firingIdleTimeout().toMillis(), lockTimeout == null ? null : lockTimeout.toMillis());
                return work.apply(status);
            });
        } catch (DuplicateKeyException e) {
            throw e;
        } catch (DataAccessException e) {
            if (isTimeout(e)) {
                throw new TriggerBusyException();
            }
            throw e;
        }
    }

    /** {@code lock_not_available} (lock_timeout) or {@code query_canceled} (statement_timeout). */
    static boolean isTimeout(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql && ("55P03".equals(sql.getSQLState())
                    || "57014".equals(sql.getSQLState()))) {
                return true;
            }
        }
        return false;
    }

    /** The trigger row is held by another transaction longer than {@code firing-lock-timeout}. */
    public static final class TriggerBusyException extends HttpProblemException {

        public TriggerBusyException() {
            super(HttpStatus.SERVICE_UNAVAILABLE, "Service unavailable",
                    "the trigger is busy (another firing or change holds it); retry the request",
                    Map.of("Retry-After", "1"));
        }
    }

    private ObjectNode staticParams(TriggerRow row) {
        JsonNode params = json.tree(row.params());
        return params instanceof ObjectNode object ? object : json.tree("{}").deepCopy();
    }

    private void checkSize(ObjectNode params) {
        int size = json.write(params).getBytes(StandardCharsets.UTF_8).length;
        if (size > limits.maxInputBytes()) {
            throw new HttpProblemException(HttpStatus.PAYLOAD_TOO_LARGE, "Payload too large",
                    "the run params are " + size + " bytes; the limit (max-input-bytes) is " + limits.maxInputBytes());
        }
    }

    /**
     * Creates the run inside one savepoint. Only {@link RunCreator} runs inside it; its refusal leaves the nested
     * template (which rolls back to the savepoint) and is caught here, outside the nested boundary.
     */
    private Created createRun(TriggerRow row, ObjectNode params, boolean scheduled, String source) {
        try {
            UUID runId = nested.execute(status -> {
                if (scheduled && json.write(params).getBytes(StandardCharsets.UTF_8).length > limits.maxInputBytes()) {
                    throw new BadRequestException("params too large");
                }
                return runs.create(row.workflowName(), row.workflowVersion(), params,
                        RunCreator.Origin.trigger(row.id(), source),
                        row.tenant() == null && row.priority() == null ? null
                                : new dev.flowyard.common.workflow.Scheduling(row.tenant(), row.priority()));
            });
            return new Created(runId, null);
        } catch (BadRequestException | NotFoundException | InvalidWorkflowException
                | dev.flowyard.api.web.HandlerUnavailableException e) {
            String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            return new Created(null, reason.length() > 1000 ? reason.substring(0, 997) + "..." : reason);
        }
    }
}
