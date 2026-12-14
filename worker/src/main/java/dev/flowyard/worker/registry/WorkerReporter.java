package dev.flowyard.worker.registry;

import dev.flowyard.common.execution.LogText;
import java.time.Duration;
import java.util.Collection;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Tells the worker registry that this process exists (ADR 0012, "Worker registry"): one daemon thread upserts the
 * process's row in {@code worker_process} at start and every report interval, and marks it ended when the worker has
 * drained.
 *
 * <p>The registry is for people to look at; running tasks never depends on it. Every failure (no table because the
 * schema is older than this worker, no database, no free connection) is logged at most once a minute and the next
 * report tries again. Nothing waits for a report except {@link #stop()}, for at most {@link #STOP_WAIT}.
 *
 * <p>A report borrows one pool connection for one statement. A server that answers ends it after
 * {@link #STATEMENT_TIMEOUT_SECONDS} at the latest, sooner than the pool's default connection timeout (5 s), so a task
 * that waits for that connection still gets it. The limit is a cancel request: when the network is gone it does not
 * arrive, and the connection is held until the driver's socket timeout (10 s), like every other one in use then.
 */
public final class WorkerReporter implements SmartLifecycle {

    /** What the process says about itself; {@code version} is {@code null} when it is not known. */
    public record Process(String workerId, String version, Collection<String> handlers, int concurrency) {
    }

    static final Duration MIN_INTERVAL = Duration.ofMillis(100);
    static final Duration MAX_INTERVAL = Duration.ofHours(1);
    static final int STATEMENT_TIMEOUT_SECONDS = 2;
    /** With the claim loop's grace and release time this still fits into the 35 s a container gets to stop. */
    static final Duration STOP_WAIT = Duration.ofSeconds(2);
    /** The longest version the table takes. */
    private static final int MAX_VERSION = 40;
    private static final long LOG_EVERY_NANOS = Duration.ofMinutes(1).toNanos();

    private static final Logger log = LoggerFactory.getLogger(WorkerReporter.class);

    /**
     * The whole row every time: the table is unlogged and may be emptied under a running worker. All times come from
     * the database clock; the worker sends how long ago it started. An ended row stays as it is: a report the client
     * gave up on may still be waiting in the server and commit after the goodbye.
     */
    static final String REPORT = """
            INSERT INTO worker_process (incarnation, worker_id, kind, version, handlers, concurrency, report_millis,
                                        started_at, last_seen, ended_at)
            VALUES (?, ?, 'java', ?, ?, ?, ?, now() - ? * interval '1 millisecond', now(),
                    CASE WHEN ? THEN now() END)
            ON CONFLICT (incarnation) DO UPDATE SET last_seen = EXCLUDED.last_seen, ended_at = EXCLUDED.ended_at
            WHERE worker_process.ended_at IS NULL""";

    private final UUID incarnation = UUID.randomUUID();
    private final long startedAt = System.nanoTime();
    private final JdbcTemplate jdbc;
    private final Process process;
    private final Duration interval;
    private final boolean enabled;

    private CountDownLatch stopSignal;
    private Thread thread;
    private boolean errorLogged;
    private long lastErrorLog;

    public WorkerReporter(DataSource dataSource, Process process, Duration interval, boolean enabled) {
        if (interval.compareTo(MIN_INTERVAL) < 0 || interval.compareTo(MAX_INTERVAL) > 0) {
            throw new IllegalArgumentException("flowyard.worker.report-interval must be between " + MIN_INTERVAL
                    + " and " + MAX_INTERVAL + ", not " + interval);
        }
        this.jdbc = new JdbcTemplate(dataSource);
        this.jdbc.setQueryTimeout(STATEMENT_TIMEOUT_SECONDS);
        this.process = process;
        this.interval = interval;
        this.enabled = enabled;
    }

    /** Random id of this process, drawn once: two processes with one worker id have a row each. */
    UUID incarnation() {
        return incarnation;
    }

    @Override
    public synchronized void start() {
        if (thread != null) {
            return;
        }
        CountDownLatch signal = new CountDownLatch(1);
        stopSignal = signal;
        thread = Thread.ofPlatform().name("worker-reporter").daemon().start(() -> loop(signal));
    }

    /** Lets the reporter say goodbye; a database that does not answer in time gets none and sees a lost worker. */
    @Override
    public synchronized void stop() {
        if (thread == null) {
            return;
        }
        stopSignal.countDown();
        try {
            thread.join(STOP_WAIT);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        thread = null;
    }

    @Override
    public synchronized boolean isRunning() {
        return thread != null;
    }

    /** A worker that runs no tasks ({@code flowyard.worker.enabled=false}) is not in the registry. */
    @Override
    public boolean isAutoStartup() {
        return enabled;
    }

    /**
     * One below the claim loop's phase. Higher phases stop first, and stopping the claim loop returns when the last
     * task is done: a draining worker keeps reporting and ends only then, with the connection pool still open.
     */
    @Override
    public int getPhase() {
        return Integer.MAX_VALUE - 2;
    }

    private void loop(CountDownLatch stopped) {
        try {
            do {
                report(false);
            } while (!stopped.await(interval.toMillis(), TimeUnit.MILLISECONDS));
            report(true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void report(boolean ended) {
        try {
            jdbc.update(REPORT, incarnation, process.workerId(), shortVersion(),
                    process.handlers().toArray(String[]::new), process.concurrency(), Math.toIntExact(interval.toMillis()),
                    Duration.ofNanos(System.nanoTime() - startedAt).toMillis(), ended);
        } catch (RuntimeException e) {
            long now = System.nanoTime();
            if (!errorLogged || now - lastErrorLog >= LOG_EVERY_NANOS) {
                errorLogged = true;
                lastErrorLog = now;
                log.warn("Worker {} could not report itself to the worker registry (its tasks are not affected): {}",
                        process.workerId(), LogText.clean(e.getMessage()));
            }
        }
    }

    private String shortVersion() {
        String version = process.version();
        return version == null || version.length() <= MAX_VERSION ? version : version.substring(0, MAX_VERSION);
    }
}
