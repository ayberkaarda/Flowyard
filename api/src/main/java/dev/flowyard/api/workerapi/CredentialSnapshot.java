package dev.flowyard.api.workerapi;

import dev.flowyard.api.workerapi.CredentialRepository.Credential;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Every worker credential of the database in memory, reloaded every {@link #RELOAD} (ADR 0012): authenticating a
 * call is a map lookup and a SHA-256, never a query, so random tokens cost no database work and nothing grows.
 * Revocation reaches every replica within one reload; expiry is compared with the clock on every call.
 */
public class CredentialSnapshot {

    public static final Duration RELOAD = Duration.ofSeconds(5);
    private static final Duration TOUCH_EVERY = Duration.ofMinutes(1);
    private static final Logger log = LoggerFactory.getLogger(CredentialSnapshot.class);

    private final CredentialRepository repository;
    private final Clock clock;
    private volatile Map<String, Credential> byName = Map.of();
    private volatile boolean loaded;
    private volatile Thread reloader;
    private final Map<String, Long> touchedAt = new ConcurrentHashMap<>();

    public CredentialSnapshot(CredentialRepository repository, Clock clock) {
        this.repository = repository;
        this.clock = clock;
    }

    /** Reloads the snapshot; on failure the previous one stays (logged). */
    public void reload() {
        try {
            byName = repository.all().stream()
                    .collect(Collectors.toUnmodifiableMap(Credential::name, Function.identity()));
            loaded = true;
        } catch (RuntimeException e) {
            log.warn("Could not reload the worker credentials (keeping the previous snapshot): {}", e.getMessage());
        }
    }

    /** Starts reloading every {@link #RELOAD} on a daemon thread of its own. */
    public void start() {
        Thread thread = Thread.ofPlatform().name("worker-credentials").daemon().unstarted(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(RELOAD);
                } catch (InterruptedException e) {
                    return;
                }
                reload();
            }
        });
        reloader = thread;
        thread.start();
    }

    /** Stops reloading. */
    public void close() {
        Thread thread = reloader;
        if (thread != null) {
            thread.interrupt();
        }
    }

    public boolean loaded() {
        return loaded;
    }

    /** The credential {@code token} proves, or null: unknown name, wrong secret, revoked or expired. */
    public Credential authenticate(String token) {
        WorkerTokens.Parsed parsed = WorkerTokens.parse(token);
        if (parsed == null) {
            return null;
        }
        Credential credential = byName.get(parsed.name());
        byte[] digest = WorkerTokens.digest(parsed.secret());
        if (credential == null || !MessageDigest.isEqual(credential.secretDigest(), digest)) {
            return null;
        }
        OffsetDateTime now = OffsetDateTime.now(clock);
        if (credential.revokedAt() != null || credential.expiresAt() != null && !now.isBefore(credential.expiresAt())) {
            return null;
        }
        touch(credential.name());
        return credential;
    }

    /** Writes {@code last_used_at} at most once per minute per credential and replica, off the request thread. */
    private void touch(String name) {
        long now = System.nanoTime();
        Long last = touchedAt.get(name);
        if (last != null && now - last < TOUCH_EVERY.toNanos()) {
            return;
        }
        touchedAt.put(name, now);
        Thread.ofVirtual().name("credential-touch").start(() -> {
            try {
                repository.touch(name);
            } catch (RuntimeException e) {
                log.debug("Could not record the use of credential {}: {}", name, e.getMessage());
            }
        });
    }
}
