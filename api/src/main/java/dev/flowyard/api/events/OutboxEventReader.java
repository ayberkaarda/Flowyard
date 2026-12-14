package dev.flowyard.api.events;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.jdbc.JdbcConnectionDetails;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * Reads the event outbox (migration V9) on one dedicated PostgreSQL connection outside the pool and hands every
 * event to the {@link EventHub}. The position is an {@link OutboxCursor}, a snapshot rather than an id.
 *
 * <ul>
 *   <li>While at least one stream is open the outbox is polled every {@code poll-interval} (20 ms). Without
 *       streams the reader only moves its snapshot every {@code idle-poll-interval} (500 ms) and reads nothing.
 *       The subscriber count is checked every {@code poll-interval}, so a stream that opens is noticed within one
 *       {@code poll-interval}; its first poll starts at the last idle snapshot, so the stream may also receive
 *       what completed up to one idle interval before it opened, as one contiguous stretch in order, never with a
 *       gap. Older rows are skipped: nothing is owed to a stream for the time before it existed.</li>
 *   <li>A broken connection is re-opened with a doubling backoff and the cursor starts again at the current
 *       snapshot. Rows completed while no connection was open are lost, so after a reconnect every stream gets
 *       {@code stream.resync}. A database crash empties the unlogged outbox and breaks the connection: the same
 *       path. Streams already open when the first connection succeeds (it was slow or failed) get it too.</li>
 *   <li>If two successful polls start further apart than half of {@code outbox-cleanup-interval}, the cleaner may
 *       have deleted rows this reader never saw: {@code stream.resync} after that batch.</li>
 * </ul>
 */
@Component
public class OutboxEventReader implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(OutboxEventReader.class);
    private static final Set<String> TERMINAL_RUN_STATES = Set.of("SUCCEEDED", "FAILED", "CANCELLED");
    /** Same form as the database's event timestamps: UTC with milliseconds. */
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'")
            .withZone(ZoneOffset.UTC);

    private final JdbcConnectionDetails database;
    private final EventHub hub;
    private final ObjectMapper mapper;
    private final EventsProperties properties;
    private final Timer pollTimer;
    private final DistributionSummary batchSize;
    private final Counter resyncs;

    private volatile boolean running;
    private volatile boolean listening;
    private volatile Thread thread;
    private volatile Connection connection;

    public OutboxEventReader(JdbcConnectionDetails database, EventHub hub, ObjectMapper mapper,
            EventsProperties properties, MeterRegistry registry) {
        this.database = database;
        this.hub = hub;
        this.mapper = mapper;
        this.properties = properties;
        this.pollTimer = Timer.builder("flowyard.events.poll")
                .description("Duration of one event outbox poll (only while streams are open)")
                .publishPercentileHistogram()
                .register(registry);
        this.batchSize = DistributionSummary.builder("flowyard.events.batch.size")
                .description("Outbox rows delivered by one poll")
                .publishPercentileHistogram()
                .minimumExpectedValue(1.0)
                .maximumExpectedValue(10_000.0)
                .register(registry);
        this.resyncs = Counter.builder("flowyard.events.resync")
                .description("stream.resync events published (reader reconnected, stalled, or first connected while "
                        + "streams were open)")
                .register(registry);
    }

    /** True while the reader's connection is open and its cursor positioned. */
    public boolean isListening() {
        return listening;
    }

    @Override
    public synchronized void start() {
        if (running || !properties.enabled()) {
            return;
        }
        running = true;
        thread = Thread.ofPlatform().name("outbox-event-reader").daemon().start(this::loop);
    }

    @Override
    public synchronized void stop() {
        running = false;
        Thread t = thread;
        if (t != null) {
            t.interrupt();
            closeQuietly(connection);
            try {
                t.join(2_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        thread = null;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    private void loop() {
        long backoff = properties.reconnectMinBackoff().toMillis();
        boolean connectedBefore = false;
        while (running) {
            try (Connection c = connect()) {
                connection = c;
                OutboxCursor cursor = OutboxCursor.open(c);
                listening = true;
                backoff = properties.reconnectMinBackoff().toMillis();
                log.info("Event reader {} the outbox", connectedBefore ? "reconnected to" : "is reading");
                // Counted after the cursor was positioned: a stream that opens later misses nothing.
                if (connectedBefore || hub.subscriberCount() > 0) {
                    log.info("Streams may have missed events while the reader was not connected; told to resync");
                    resync();
                }
                connectedBefore = true;
                read(cursor);
            } catch (SQLException | RuntimeException e) {
                listening = false;
                if (!running) {
                    break;
                }
                log.warn("Event reader connection failed ({}); reconnecting in {} ms", e.getMessage(), backoff);
                try {
                    Thread.sleep(backoff);
                } catch (InterruptedException interrupted) {
                    break;
                }
                backoff = Math.min(backoff * 2, properties.reconnectMaxBackoff().toMillis());
            } finally {
                listening = false;
                connection = null;
            }
        }
    }

    private void read(OutboxCursor cursor) throws SQLException {
        long pollNanos = properties.pollInterval().toNanos();
        long idleNanos = properties.idlePollInterval().toNanos();
        long stallNanos = properties.stallThreshold().toNanos();
        long lastStart = System.nanoTime();
        while (running) {
            long start = System.nanoTime();
            boolean active = hub.subscriberCount() > 0;
            if (active || start - lastStart >= idleNanos) {
                if (active) {
                    List<OutboxCursor.Row> rows = cursor.poll();
                    pollTimer.record(System.nanoTime() - start, TimeUnit.NANOSECONDS);
                    batchSize.record(rows.size());
                    for (OutboxCursor.Row row : rows) {
                        dispatch(row.payload());
                    }
                } else if (!cursor.skip(() -> hub.subscriberCount() == 0)) {
                    // A stream opened during the query: poll from the old position at once.
                    continue;
                }
                // Idle otherwise: only the snapshot moved; rows completed in between are skipped unread.
                if (start - lastStart > stallNanos) {
                    log.warn("Event reader did not poll for {} ms; streams are told to resync",
                            (start - lastStart) / 1_000_000);
                    resync();
                }
                lastStart = start;
            }
            try {
                Thread.sleep(Duration.ofNanos(pollNanos));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void resync() {
        resyncs.increment();
        hub.publish("stream.resync", null, "{\"ts\":\"" + TS.format(Instant.now()) + "\"}");
    }

    private Connection connect() throws SQLException {
        Properties props = new Properties();
        if (database.getUsername() != null) {
            props.setProperty("user", database.getUsername());
        }
        if (database.getPassword() != null) {
            props.setProperty("password", database.getPassword());
        }
        props.setProperty("ApplicationName", "flowyard-events");
        props.setProperty("tcpKeepAlive", "true");
        props.setProperty("connectTimeout", "5");
        // Bounds every poll; a stuck one ends in a reconnect and stream.resync.
        props.setProperty("socketTimeout", "30");
        Connection c = DriverManager.getConnection(database.getJdbcUrl(), props);
        c.setAutoCommit(true);
        c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        return c;
    }

    /** Turns one outbox payload into stream events. Malformed payloads are logged and skipped. */
    void dispatch(String payload) {
        try {
            JsonNode tree = mapper.readTree(payload);
            if (!(tree instanceof ObjectNode node) || !node.hasNonNull("type")) {
                log.warn("Ignoring event without a type: {}", payload);
                return;
            }
            String type = node.remove("type").asText();
            UUID runId = node.hasNonNull("runId") ? UUID.fromString(node.get("runId").asText()) : null;
            UUID sourceRunId = "run.rerun_created".equals(type) && node.hasNonNull("sourceRunId")
                    ? UUID.fromString(node.get("sourceRunId").asText()) : null;
            hub.publish(type, runId, mapper.writeValueAsString(node), sourceRunId);
            if ("run.state_changed".equals(type) && TERMINAL_RUN_STATES.contains(node.path("state").asText())) {
                ObjectNode finished = mapper.createObjectNode();
                finished.set("runId", node.get("runId"));
                finished.set("state", node.get("state"));
                finished.set("ts", node.get("ts"));
                hub.publish("run.finished", runId, mapper.writeValueAsString(finished));
            }
        } catch (Exception e) {
            log.warn("Ignoring unreadable event {}: {}", payload, e.getMessage());
        }
    }

    private static void closeQuietly(Connection c) {
        if (c != null) {
            try {
                c.close();
            } catch (SQLException ignored) {
                // Closing only interrupts the reader's wait.
            }
        }
    }
}
