package dev.flowyard.api.trigger;

import dev.flowyard.api.trigger.TriggerRepository.TriggerRow;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.LongSupplier;

/**
 * Per-replica cache of decrypted webhook secrets (ADR 0008, step 6): an entry lives {@code secret-cache-ttl} and is
 * dropped on a local change and on {@code trigger.changed} for its id. Only an optimisation: the final credential
 * check runs under the row lock against the stored secrets.
 */
public class WebhookSecretCache {

    private static final int MAX_ENTRIES = 10_000;

    /**
     * A trigger as the ingress sees it. {@code exists} false for an unknown id; {@code current} null when the
     * ciphertext cannot be decrypted (unknown key id); {@code previous} only while its grace has not ended by this
     * replica's clock (the binding check is by the database clock, under the lock).
     */
    public record Entry(long loadedNanos, boolean exists, String kind, boolean enabled, int revision, byte[] current,
            byte[] previous, java.time.Instant previousUntil) {

        boolean webhook() {
            return exists && "WEBHOOK".equals(kind);
        }
    }

    private final TriggerRepository triggers;
    private final SecretBox secrets;
    private final long ttlNanos;
    private final LongSupplier nanoClock;
    private final Map<UUID, Entry> entries = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<UUID, Entry> eldest) {
            return size() > MAX_ENTRIES;
        }
    };

    public WebhookSecretCache(TriggerRepository triggers, SecretBox secrets, Duration ttl) {
        this(triggers, secrets, ttl, System::nanoTime);
    }

    WebhookSecretCache(TriggerRepository triggers, SecretBox secrets, Duration ttl, LongSupplier nanoClock) {
        this.triggers = triggers;
        this.secrets = secrets;
        this.ttlNanos = ttl.toNanos();
        this.nanoClock = nanoClock;
    }

    public Entry get(UUID id) {
        Entry entry;
        synchronized (entries) {
            entry = entries.get(id);
        }
        if (entry != null && nanoClock.getAsLong() - entry.loadedNanos() < ttlNanos) {
            return entry;
        }
        return reload(id);
    }

    /** Age of the entry in nanoseconds. */
    public long age(Entry entry) {
        return nanoClock.getAsLong() - entry.loadedNanos();
    }

    public Entry reload(UUID id) {
        Optional<TriggerRow> found = triggers.find(id);
        Entry entry = found.map(this::entry).orElseGet(() -> new Entry(nanoClock.getAsLong(), false, null, false, 0,
                null, null, null));
        synchronized (entries) {
            entries.put(id, entry);
        }
        return entry;
    }

    /**
     * Reloads after a signature mismatch, unless another request already reloaded the entry since {@code seen} was
     * read (then that newer entry is used: concurrent mismatches cost one query). The pre-body throttle bounds how
     * often this can happen per trigger.
     */
    public Entry reloadNewerThan(UUID id, Entry seen) {
        Entry latest;
        synchronized (entries) {
            latest = entries.get(id);
        }
        if (latest != null && latest.loadedNanos() - seen.loadedNanos() > 0) {
            return latest;
        }
        return reload(id);
    }

    public void invalidate(UUID id) {
        synchronized (entries) {
            entries.remove(id);
        }
    }

    private Entry entry(TriggerRow row) {
        if (!row.isWebhook()) {
            return new Entry(nanoClock.getAsLong(), true, row.kind(), row.enabled(), row.secretRevision(), null, null,
                    null);
        }
        String current = secrets.open(row.id(), row.secretRevision(), row.secretEnc(), row.secretKeyId());
        // The previous secret is kept only with its deadline, and only while that has not passed.
        boolean previousValid = row.previousSecretEnc() != null && row.previousSecretUntil() != null
                && row.previousSecretUntil().toInstant().isAfter(java.time.Instant.now());
        String previous = !previousValid ? null
                : secrets.open(row.id(), row.secretRevision() - 1, row.previousSecretEnc(), row.previousSecretKeyId());
        return new Entry(nanoClock.getAsLong(), true, row.kind(), row.enabled(), row.secretRevision(),
                current == null ? null : current.getBytes(StandardCharsets.UTF_8),
                previous == null ? null : previous.getBytes(StandardCharsets.UTF_8),
                previous == null ? null : row.previousSecretUntil().toInstant());
    }
}
