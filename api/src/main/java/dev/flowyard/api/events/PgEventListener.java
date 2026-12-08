package dev.flowyard.api.events;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import org.postgresql.PGConnection;
import org.postgresql.PGNotification;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.jdbc.JdbcConnectionDetails;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * Holds one dedicated PostgreSQL connection (outside the pool) that {@code LISTEN}s on {@value #CHANNEL} and hands
 * every notification to the {@link EventHub}. The database triggers of migration V4 produce the notifications.
 *
 * <p>A broken connection is re-opened with a doubling backoff and the channel listened to again. Notifications sent
 * while no connection listened are lost, so after a reconnect every stream gets a {@code stream.resync} event telling
 * clients to reload what they show. An idle connection is probed with {@code SELECT 1}, because waiting for
 * notifications alone would not notice a dead peer.
 */
@Component
public class PgEventListener implements SmartLifecycle {

    public static final String CHANNEL = "flowyard_events";

    private static final Logger log = LoggerFactory.getLogger(PgEventListener.class);
    private static final Set<String> TERMINAL_RUN_STATES = Set.of("SUCCEEDED", "FAILED", "CANCELLED");
    private static final int WAIT_MILLIS = 500;
    /** Same form as the database's event timestamps: UTC with milliseconds. */
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'")
            .withZone(ZoneOffset.UTC);

    private final JdbcConnectionDetails database;
    private final EventHub hub;
    private final ObjectMapper mapper;
    private final EventsProperties properties;

    private volatile boolean running;
    private volatile boolean listening;
    private volatile Thread thread;
    private volatile Connection connection;

    public PgEventListener(JdbcConnectionDetails database, EventHub hub, ObjectMapper mapper,
            EventsProperties properties) {
        this.database = database;
        this.hub = hub;
        this.mapper = mapper;
        this.properties = properties;
    }

    /** True while the connection is open and listening. */
    public boolean isListening() {
        return listening;
    }

    @Override
    public synchronized void start() {
        if (running || !properties.enabled()) {
            return;
        }
        running = true;
        thread = Thread.ofPlatform().name("pg-event-listener").daemon().start(this::loop);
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
            try (Connection c = connect(); Statement statement = c.createStatement()) {
                connection = c;
                statement.execute("LISTEN " + CHANNEL);
                listening = true;
                backoff = properties.reconnectMinBackoff().toMillis();
                if (connectedBefore) {
                    log.info("Event listener reconnected; streams are told to resync");
                    hub.publish("stream.resync", null, "{\"ts\":\"" + TS.format(Instant.now()) + "\"}");
                } else {
                    log.info("Event listener is listening on {}", CHANNEL);
                }
                connectedBefore = true;
                receive(c.unwrap(PGConnection.class), statement);
            } catch (SQLException | RuntimeException e) {
                listening = false;
                if (!running) {
                    break;
                }
                log.warn("Event listener connection failed ({}); reconnecting in {} ms", e.getMessage(), backoff);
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

    private void receive(PGConnection pg, Statement statement) throws SQLException {
        long checkNanos = properties.checkInterval().toNanos();
        long lastCheck = System.nanoTime();
        while (running) {
            PGNotification[] notifications = pg.getNotifications(WAIT_MILLIS);
            if (notifications != null) {
                for (PGNotification notification : notifications) {
                    dispatch(notification.getParameter());
                }
            }
            if (System.nanoTime() - lastCheck >= checkNanos) {
                statement.execute("SELECT 1");
                lastCheck = System.nanoTime();
            }
        }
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
        // Bounds the SELECT 1 probe; waiting for notifications sets its own timeout.
        props.setProperty("socketTimeout", "30");
        Connection c = DriverManager.getConnection(database.getJdbcUrl(), props);
        c.setAutoCommit(true);
        return c;
    }

    /** Turns one notification payload into stream events. Malformed payloads are logged and skipped. */
    void dispatch(String payload) {
        try {
            JsonNode tree = mapper.readTree(payload);
            if (!(tree instanceof ObjectNode node) || !node.hasNonNull("type")) {
                log.warn("Ignoring notification without a type: {}", payload);
                return;
            }
            String type = node.remove("type").asText();
            UUID runId = node.hasNonNull("runId") ? UUID.fromString(node.get("runId").asText()) : null;
            hub.publish(type, runId, mapper.writeValueAsString(node));
            if ("run.state_changed".equals(type) && TERMINAL_RUN_STATES.contains(node.path("state").asText())) {
                ObjectNode finished = mapper.createObjectNode();
                finished.set("runId", node.get("runId"));
                finished.set("state", node.get("state"));
                finished.set("ts", node.get("ts"));
                hub.publish("run.finished", runId, mapper.writeValueAsString(finished));
            }
        } catch (Exception e) {
            log.warn("Ignoring unreadable notification {}: {}", payload, e.getMessage());
        }
    }

    private static void closeQuietly(Connection c) {
        if (c != null) {
            try {
                c.close();
            } catch (SQLException ignored) {
                // Closing only interrupts the listener's wait.
            }
        }
    }
}
