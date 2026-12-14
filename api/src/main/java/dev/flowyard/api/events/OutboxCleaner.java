package dev.flowyard.api.events;

import dev.flowyard.api.leader.Leadership;
import dev.flowyard.api.leader.LoopPasses;
import dev.flowyard.api.leader.Term;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Deletes old rows from the event outbox every {@code flowyard.events.outbox-cleanup-interval} (10 s). Runs whether
 * or not this instance reads events: workers write the outbox regardless.
 *
 * <p>A row is deleted only when it is older than {@code outbox-retention} (30 s) <em>and</em> its transaction was
 * already completed in the snapshot this cleaner took on its previous pass, at least one interval ago. A reader that
 * polls at least every half interval has read such a row by then; a reader that did not tells its streams to resync
 * ({@link OutboxEventReader}). A transaction that commits long after it wrote its event is covered by the snapshot
 * condition, not by the age. The first pass after start only takes the snapshot.
 *
 * <p>The cleaner runs on its own thread ({@value #THREAD_NAME}), apart from the leader's loops
 * (lease reaper, sweep and others), and one pass deletes at most {@code outbox-cleanup-batch} x {@code outbox-cleanup-max-batches}
 * rows (100,000 by default); a larger backlog is finished by the following passes. A backlog therefore never
 * delays lease reaping.
 *
 * <p>Several API instances: each cleaner keeps its own snapshot and skips rows another one has locked, so the
 * guarantee holds for each separately, provided every instance uses the same {@code outbox-cleanup-interval}
 * (a reader's stall threshold is half of its own interval, the guarantee rests on the shortest cleaner interval).
 *
 * <p>Control-plane leader only (ADR 0007): the thread and its interval are the same on every replica, but the
 * snapshot and the deletes happen only while this replica's term is current, and a new term discards the kept
 * snapshot, so its first pass only takes one. The age of the oldest row ({@code flowyard_events_outbox_oldest_seconds})
 * is refreshed by every replica on every pass.
 */
@Component
public class OutboxCleaner implements SmartLifecycle {

    static final String THREAD_NAME = "outbox-cleaner";
    public static final String LOOP = "outbox-cleaner";

    private static final Logger log = LoggerFactory.getLogger(OutboxCleaner.class);

    static final String DELETE_BATCH = """
            DELETE FROM event_outbox WHERE id IN (
                SELECT id FROM event_outbox
                WHERE created_at < now() - ? * interval '1 millisecond'
                  AND pg_visible_in_snapshot(xid, ?::pg_snapshot)
                ORDER BY id LIMIT ? FOR UPDATE SKIP LOCKED)""";

    static final String OLDEST_AGE = """
            SELECT coalesce((SELECT extract(epoch FROM now() - created_at)::float8
                             FROM event_outbox ORDER BY id LIMIT 1), 0)""";

    private final JdbcTemplate jdbc;
    private final EventsProperties properties;
    private final Leadership leadership;
    private final LoopPasses passes;
    private final AtomicReference<Double> oldest = new AtomicReference<>(0.0);
    private String previous;
    private long previousEpoch = -1;
    private ScheduledExecutorService executor;

    /** A cleaner that always acts (no election): for tests and tools. */
    public OutboxCleaner(JdbcTemplate jdbc, EventsProperties properties, MeterRegistry registry) {
        this(jdbc, properties, registry, Leadership.ALWAYS, new LoopPasses(registry));
    }

    @Autowired
    public OutboxCleaner(JdbcTemplate jdbc, EventsProperties properties, MeterRegistry registry,
            Leadership leadership, LoopPasses passes) {
        this.jdbc = jdbc;
        this.properties = properties;
        this.leadership = leadership;
        this.passes = passes;
        Gauge.builder("flowyard.events.outbox.oldest", oldest, AtomicReference::get)
                .description("Age of the oldest event outbox row (refreshed by every cleaner pass)")
                .baseUnit("seconds")
                .register(registry);
    }

    @Override
    public synchronized void start() {
        if (executor != null) {
            return;
        }
        executor = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name(THREAD_NAME).daemon().factory());
        long interval = properties.outboxCleanupInterval().toMillis();
        executor.scheduleWithFixedDelay(this::scheduledPass, 0, interval, TimeUnit.MILLISECONDS);
    }

    @Override
    public synchronized void stop() {
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
    }

    @Override
    public synchronized boolean isRunning() {
        return executor != null;
    }

    void scheduledPass() {
        try {
            long deleted = pass();
            if (deleted > 0) {
                log.debug("Outbox cleaner deleted {} rows", deleted);
            }
        } catch (RuntimeException e) {
            log.warn("Outbox cleaner pass failed: {}", e.getMessage());
        }
    }

    /**
     * One pass: takes the snapshot for the next pass first, then deletes with the previous one, at most
     * {@code outbox-cleanup-max-batches} statements, each only while this replica's term is current. Without a
     * current term nothing is taken or deleted; a new term starts without a snapshot. Returns the number of rows
     * deleted.
     */
    synchronized long pass() {
        Term term = leadership.currentTerm();
        long deleted = 0;
        if (term == null) {
            previous = null;
            previousEpoch = -1;
        } else {
            if (term.epoch() != previousEpoch) {
                previous = null;
                previousEpoch = term.epoch();
            }
            String next = jdbc.queryForObject(OutboxCursor.SNAPSHOT, String.class);
            if (previous != null) {
                int batch = properties.outboxCleanupBatch();
                int n;
                int statements = 0;
                do {
                    if (!term.isCurrent()) {
                        break;
                    }
                    n = jdbc.update(DELETE_BATCH, properties.outboxRetention().toMillis(), previous, batch);
                    deleted += n;
                    statements++;
                } while (n == batch && statements < properties.outboxCleanupMaxBatches());
            }
            previous = next;
            if (term.isCurrent()) {
                passes.passed(LOOP);
            }
        }
        Double age = jdbc.queryForObject(OLDEST_AGE, Double.class);
        oldest.set(age == null ? 0.0 : age);
        return deleted;
    }
}
