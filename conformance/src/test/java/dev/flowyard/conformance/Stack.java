package dev.flowyard.conformance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * One conformance stack (ADR 0012): PostgreSQL in a container and the API as a process (its boot jar) with the worker
 * API on, the polyglot handler set and the timings of a scenario group. Operator calls go over HTTP; assertions read
 * the database directly.
 */
final class Stack implements AutoCloseable {

    static final String OPERATOR_TOKEN = "conformance-operator-token-0123456789";
    static final String WORKER_TOKEN = "fyw_conformance_0123456789abcdefghijklmnopqrstuvwxyzAB";
    static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    /** Lease, heartbeat and loop intervals of a scenario group. */
    record Timings(Duration lease, Duration heartbeat, Duration reaper) {

        static final Timings FAULT = new Timings(Duration.ofSeconds(3), Duration.ofSeconds(1), Duration.ofMillis(500));
        static final Timings NORMAL = new Timings(Duration.ofSeconds(10), Duration.ofSeconds(2), Duration.ofSeconds(1));
    }

    final PostgreSQLContainer<?> postgres;
    final Timings timings;
    final int apiPort;
    final int workerPort;
    private final Process api;
    private final Path apiLog;
    private final List<UUID> runs = new ArrayList<>();

    Stack(Timings timings) throws Exception {
        this.timings = timings;
        this.postgres = new PostgreSQLContainer<>("postgres:16-alpine");
        postgres.start();
        this.apiPort = freePort();
        this.workerPort = freePort();
        this.apiLog = Files.createTempFile("conformance-api-", ".log");
        Map<String, String> env = new HashMap<>(Map.of(
                "PORT", Integer.toString(apiPort),
                "FLOWYARD_DB_URL", postgres.getJdbcUrl(),
                "FLOWYARD_DB_USER", postgres.getUsername(),
                "FLOWYARD_DB_PASSWORD", postgres.getPassword(),
                "FLOWYARD_API_TOKEN", OPERATOR_TOKEN,
                "FLOWYARD_MANAGEMENT_PORT", "-1",
                "FLOWYARD_WORKER_API_ENABLED", "true",
                "FLOWYARD_WORKER_API_PORT", Integer.toString(workerPort),
                "FLOWYARD_WORKER_API_ADDRESS", "127.0.0.1",
                "FLOWYARD_WORKER_API_BOOTSTRAP_TOKEN", WORKER_TOKEN));
        env.put("FLOWYARD_HANDLERS_KNOWN", "echo,sleep,fail.randomly,collect");
        env.put("FLOWYARD_WORKER_API_LEASE_DURATION", millis(timings.lease()));
        env.put("FLOWYARD_WORKER_API_HEARTBEAT_INTERVAL", millis(timings.heartbeat()));
        env.put("FLOWYARD_SCHEDULER_REAPER_INTERVAL", millis(timings.reaper()));
        env.put("FLOWYARD_SCHEDULER_SWEEP_INTERVAL", millis(timings.reaper()));
        ProcessBuilder builder = new ProcessBuilder(java(), "-jar", System.getProperty("flowyard.api-jar"))
                .redirectErrorStream(true).redirectOutput(apiLog.toFile());
        builder.environment().putAll(env);
        this.api = builder.start();
        awaitHealthy();
    }

    static String millis(Duration d) {
        return d.toMillis() + "ms";
    }

    static String java() {
        return Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }

    static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private void awaitHealthy() throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(120).toNanos();
        while (System.nanoTime() < deadline) {
            if (!api.isAlive()) {
                throw new IllegalStateException("the API exited:\n" + Files.readString(apiLog));
            }
            try {
                HttpResponse<String> health = HTTP.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + apiPort + "/actuator/health")).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                if (health.statusCode() == 200) {
                    return;
                }
            } catch (IOException e) {
                // Not up yet.
            }
            Thread.sleep(500);
        }
        throw new IllegalStateException("the API did not become healthy:\n" + Files.readString(apiLog));
    }

    // ---- Operator API ----

    JsonNode operator(String method, String path, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + apiPort + path))
                .header("Authorization", "Bearer " + OPERATOR_TOKEN).header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(30));
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body));
        HttpResponse<String> response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() >= 300) {
            throw new IllegalStateException(method + " " + path + ": " + response.statusCode() + " " + response.body());
        }
        return response.body().isEmpty() ? MAPPER.nullNode() : MAPPER.readTree(response.body());
    }

    /** Registers a definition (its name made unique) and starts a run; returns the run id. */
    UUID startRun(JsonNode definition) throws Exception {
        String name = definition.path("name").asText() + "-" + UUID.randomUUID().toString().substring(0, 8);
        ((com.fasterxml.jackson.databind.node.ObjectNode) definition).put("name", name);
        ((com.fasterxml.jackson.databind.node.ObjectNode) definition).remove("$schema");
        operator("POST", "/workflows", definition.toString());
        UUID run = UUID.fromString(operator("POST", "/workflows/" + name + "/runs", "{}").path("id").asText());
        runs.add(run);
        return run;
    }

    void cancel(UUID run) {
        try {
            operator("POST", "/runs/" + run + "/cancel", "{}");
        } catch (Exception ignored) {
            // Already finished.
        }
    }

    /** Cancels every run of the scenario, so its tasks cannot be claimed by the next one. */
    void cancelAll() {
        runs.forEach(this::cancel);
        runs.clear();
    }

    /** Waits until the run is no longer RUNNING; returns its state. */
    String awaitRun(UUID run, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            String state = scalar("SELECT state FROM run WHERE id = ?", run);
            if (!"RUNNING".equals(state) && !"PENDING".equals(state)) {
                return state;
            }
            Thread.sleep(200);
        }
        return scalar("SELECT state FROM run WHERE id = ?", run);
    }

    // ---- Database ----

    Connection connect() throws SQLException {
        return DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    }

    @SuppressWarnings("unchecked")
    <T> T scalar(String sql, Object... args) throws SQLException {
        List<Map<String, Object>> rows = rows(sql, args);
        return rows.isEmpty() ? null : (T) rows.getFirst().values().iterator().next();
    }

    List<Map<String, Object>> rows(String sql, Object... args) throws SQLException {
        try (Connection c = connect(); PreparedStatement s = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                s.setObject(i + 1, args[i]);
            }
            try (ResultSet rs = s.executeQuery()) {
                List<Map<String, Object>> out = new ArrayList<>();
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) {
                        row.put(rs.getMetaData().getColumnLabel(i), rs.getObject(i));
                    }
                    out.add(row);
                }
                return out;
            }
        }
    }

    /** The tasks of a run by key: state, attempt, output (text), worker id, release count. */
    Map<String, Map<String, Object>> tasks(UUID run) throws SQLException {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (Map<String, Object> row : rows("SELECT task_key, state, attempt, output::text AS output, worker_id, "
                + "release_count, error, id FROM task_instance WHERE run_id = ? ORDER BY task_key", run)) {
            out.put((String) row.get("task_key"), row);
        }
        return out;
    }

    String apiLog() throws IOException {
        return Files.readString(apiLog);
    }

    @Override
    public void close() {
        api.destroy();
        try {
            if (!api.waitFor(20, java.util.concurrent.TimeUnit.SECONDS)) {
                api.destroyForcibly();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        postgres.stop();
    }
}
