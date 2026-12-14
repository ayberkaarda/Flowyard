package dev.flowyard.api.trigger;

import dev.flowyard.api.leader.LeaderTask;
import dev.flowyard.api.leader.Term;
import dev.flowyard.api.trigger.SecretBox.Sealed;
import dev.flowyard.api.trigger.TriggerRepository.TriggerRow;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The leader's history loop {@value #LOOP} (ADR 0008, "Housekeeping"), every {@code history-cleanup-interval}:
 *
 * <ul>
 *   <li>prunes firing rows older than {@code history-retention} or beyond the newest {@code history-max-per-trigger}
 *       of their trigger, but never a row inside the protected window ({@code 2 x timestamp-tolerance + 1 min}): a
 *       deduplication receipt or a rate-limit entry a decision still depends on. Batches of 1,000 rows, {@code proceed}
 *       checked between batches; runs are never touched;</li>
 *   <li>re-wraps every webhook ciphertext stored under an old key id with the current key (one trigger per
 *       transaction, under its row lock, revision unchanged) and refreshes {@code flowyard_trigger_secrets_stale}.</li>
 * </ul>
 * Two replicas doing this at once is harmless (deletes of the same rows; re-wraps under the row lock).
 */
public class TriggerHistoryLoop implements LeaderTask {

    public static final String LOOP = "trigger-history";
    static final int BATCH = 1_000;

    private static final Logger log = LoggerFactory.getLogger(TriggerHistoryLoop.class);

    static final String PRUNE = """
            DELETE FROM trigger_firing WHERE id IN (
                SELECT id FROM (
                    SELECT id, fired_at, row_number() OVER (PARTITION BY trigger_id ORDER BY id DESC) AS rn
                    FROM trigger_firing) f
                WHERE f.fired_at < clock_timestamp() - :protectedMillis * interval '1 millisecond'
                  AND (f.fired_at < clock_timestamp() - :retentionMillis * interval '1 millisecond' OR f.rn > :max)
                LIMIT :batch)""";

    private final JdbcClient jdbc;
    private final TriggerRepository triggers;
    private final SecretBox secrets;
    private final TriggerProperties properties;
    private final TriggerMetrics metrics;
    private final TransactionTemplate tx;
    private volatile Term term;

    public TriggerHistoryLoop(JdbcClient jdbc, TriggerRepository triggers, SecretBox secrets,
            TriggerProperties properties, TriggerMetrics metrics, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.triggers = triggers;
        this.secrets = secrets;
        this.properties = properties;
        this.metrics = metrics;
        this.tx = new TransactionTemplate(transactions);
    }

    @Override
    public String loopName() {
        return LOOP;
    }

    @Override
    public Duration interval() {
        return properties.historyCleanupInterval();
    }

    @Override
    public synchronized void termStarted(Term term) {
        this.term = term;
        metrics.registerHistoryGauges();
    }

    @Override
    public synchronized void termEnded(Term term, Executor worker) {
        this.term = null;
        metrics.removeHistoryGauges();
    }

    @Override
    public void pass(BooleanSupplier proceed) {
        Term sampledTerm = term;
        // Counted first, so the gauge leaves "unknown" before the (possibly long) pruning, and again after re-wrapping.
        if (proceed.getAsBoolean()) {
            publishStaleCount(sampledTerm, staleCiphertexts());
        }
        long pruned = prune(proceed);
        if (pruned > 0) {
            log.debug("Pruned {} trigger firing rows", pruned);
        }
        if (proceed.getAsBoolean()) {
            rewrap(proceed);
        }
        if (proceed.getAsBoolean()) {
            publishStaleCount(sampledTerm, staleCiphertexts());
        }
    }

    private synchronized void publishStaleCount(Term sampledTerm, long count) {
        if (sampledTerm == term) {
            metrics.secretsStale(count);
        }
    }

    /** Deletes prunable rows in batches; returns how many. */
    public long prune(BooleanSupplier proceed) {
        long deleted = 0;
        int n;
        do {
            if (!proceed.getAsBoolean()) {
                break;
            }
            n = jdbc.sql(PRUNE)
                    .param("protectedMillis", properties.protectedWindow().toMillis())
                    .param("retentionMillis", properties.historyRetention().toMillis())
                    .param("max", properties.historyMaxPerTrigger())
                    .param("batch", BATCH)
                    .update();
            deleted += n;
        } while (n == BATCH);
        return deleted;
    }

    /** Re-wraps ciphertexts under an old key id with the current key; returns how many triggers were changed. */
    public int rewrap(BooleanSupplier proceed) {
        if (!secrets.available()) {
            return 0;
        }
        byte[] current = secrets.currentKeyId();
        List<UUID> stale = jdbc.sql("""
                        SELECT id FROM trigger_def WHERE kind = 'WEBHOOK' AND (secret_key_id <> :key
                            OR (previous_secret_enc IS NOT NULL AND previous_secret_key_id <> :key)) ORDER BY id""")
                .param("key", current).query(UUID.class).list();
        int changed = 0;
        for (UUID id : stale) {
            if (!proceed.getAsBoolean()) {
                break;
            }
            try {
                Boolean done = tx.execute(status -> rewrapOne(id));
                changed += Boolean.TRUE.equals(done) ? 1 : 0;
            } catch (RuntimeException e) {
                log.warn("Trigger {}: secret re-wrap failed, retried next pass: {}", id, e.getMessage());
            }
        }
        return changed;
    }

    private boolean rewrapOne(UUID id) {
        triggers.setLocalTimeouts(properties.firingStatementTimeout().toMillis(),
                properties.firingIdleTimeout().toMillis(), properties.firingLockTimeout().toMillis());
        Optional<TriggerRow> locked = triggers.lock(id, false, true);
        if (locked.isEmpty() || !locked.get().isWebhook()) {
            return false;
        }
        TriggerRow row = locked.get();
        boolean changed = false;
        if (!secrets.isCurrent(row.secretKeyId())) {
            String secret = secrets.open(id, row.secretRevision(), row.secretEnc(), row.secretKeyId());
            if (secret != null) {
                Sealed sealed = secrets.seal(id, row.secretRevision(), secret);
                jdbc.sql("UPDATE trigger_def SET secret_enc = :enc, secret_key_id = :keyId WHERE id = :id")
                        .param("enc", sealed.ciphertext()).param("keyId", sealed.keyId()).param("id", id).update();
                changed = true;
            }
        }
        if (row.previousSecretEnc() != null && !secrets.isCurrent(row.previousSecretKeyId())) {
            String previous = secrets.open(id, row.secretRevision() - 1, row.previousSecretEnc(),
                    row.previousSecretKeyId());
            if (previous != null) {
                Sealed sealed = secrets.seal(id, row.secretRevision() - 1, previous);
                jdbc.sql("UPDATE trigger_def SET previous_secret_enc = :enc, previous_secret_key_id = :keyId "
                                + "WHERE id = :id")
                        .param("enc", sealed.ciphertext()).param("keyId", sealed.keyId()).param("id", id).update();
                changed = true;
            }
        }
        return changed;
    }

    /** Webhook ciphertexts (current and previous) under a key id other than the current key's. */
    public long staleCiphertexts() {
        byte[] current = secrets.available() ? secrets.currentKeyId() : new byte[8];
        Long count = jdbc.sql("""
                        SELECT count(*) FILTER (WHERE secret_key_id <> :key)
                             + count(*) FILTER (WHERE previous_secret_enc IS NOT NULL AND previous_secret_key_id <> :key)
                        FROM trigger_def WHERE kind = 'WEBHOOK'""")
                .param("key", current).query(Long.class).single();
        return count == null ? 0 : count;
    }
}
