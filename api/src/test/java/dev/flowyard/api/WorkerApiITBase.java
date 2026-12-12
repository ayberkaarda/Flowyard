package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.flowyard.api.workerapi.CredentialSnapshot;
import dev.flowyard.api.workerapi.WorkerPort;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * Base of the worker API integration tests (ADR 0012): its own database, so no other test's READY tasks can be
 * claimed, and one context with the worker API on, the polyglot handler set and short timings. Runs created by a
 * test are cancelled after it, so their tasks cannot be claimed by the next one.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {TestAuth.TOKEN_PROPERTY,
        "flowyard.worker-api.enabled=true", "flowyard.worker-api.port=0", "flowyard.worker-api.address=127.0.0.1",
        "flowyard.worker-api.lease-duration=6s", "flowyard.worker-api.heartbeat-interval=2s",
        "flowyard.worker-api.requests-per-second=5000",
        "flowyard.worker-api.bootstrap-token=" + WorkerApiITBase.BOOTSTRAP,
        "flowyard.handlers.known=echo,sleep,fail.randomly,collect",
        "flowyard.scheduler.reaper-interval=500ms", "flowyard.scheduler.sweep-interval=500ms"})
abstract class WorkerApiITBase {

    static final String BOOTSTRAP = "fyw_tests_0123456789abcdefghijklmnopqrstuvwxyzABCD";

    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    static {
        POSTGRES.start();
    }

    @Autowired
    protected TestRestTemplate http;

    @Autowired
    protected ObjectMapper mapper;

    @Autowired
    protected JdbcTemplate jdbc;

    @Autowired
    protected WorkerPort workerPort;

    @Autowired
    protected CredentialSnapshot credentials;

    private final List<UUID> runs = new ArrayList<>();

    @BeforeEach
    void sendOperatorToken() {
        TestAuth.authorize(http);
    }

    @AfterEach
    void cancelRuns() {
        for (UUID run : runs) {
            postJson("/runs/" + run + "/cancel", "{}");
        }
        runs.clear();
    }

    /** A client with the bootstrap credential. */
    protected WorkerClient client() {
        return new WorkerClient(workerPort.port(), BOOTSTRAP);
    }

    /** A new credential, visible to this replica at once (the snapshot is reloaded). */
    protected String newCredential(String prefix) {
        return newCredential(prefix, 256);
    }

    /** A new credential with a lease allowance. */
    protected String newCredential(String prefix, int maxLeases) {
        String name = prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
        ResponseEntity<String> created = postJson("/worker-credentials", "{\"name\":\"" + name
                + "\",\"maxLeases\":" + maxLeases + "}");
        assertThat(created.getStatusCode().value()).as(created.getBody()).isEqualTo(201);
        credentials.reload();
        return json(created).path("token").asText();
    }

    /** A registered client of a new credential. */
    protected WorkerClient registered(String prefix, int concurrency) {
        WorkerClient client = new WorkerClient(workerPort.port(), newCredential(prefix));
        assertThat(client.register("w1", UUID.randomUUID(), concurrency).status()).isEqualTo(201);
        return client;
    }

    /** Registers a workflow from JSON and starts a run of it; the run is cancelled after the test. */
    protected UUID startRun(String definitionJson) {
        JsonNode definition = read(definitionJson);
        ResponseEntity<String> registered = postJson("/workflows", definitionJson);
        assertThat(registered.getStatusCode().is2xxSuccessful()).as(registered.getBody()).isTrue();
        ResponseEntity<String> started = postJson("/workflows/" + definition.path("name").asText() + "/runs", "{}");
        assertThat(started.getStatusCode().value()).as(started.getBody()).isEqualTo(201);
        UUID run = UUID.fromString(json(started).path("id").asText());
        runs.add(run);
        return run;
    }

    /** A run of {@code n} independent echo tasks. */
    protected UUID startEchoTasks(int n) {
        StringBuilder tasks = new StringBuilder();
        for (int i = 0; i < n; i++) {
            tasks.append(i == 0 ? "" : ",").append("{\"key\":\"t").append(i)
                    .append("\",\"handler\":\"echo\",\"input\":1}");
        }
        return startRun("{\"name\":\"many-" + UUID.randomUUID().toString().substring(0, 8) + "\",\"tasks\":["
                + tasks + "]}");
    }

    /** A one-task workflow with a unique name. */
    protected UUID startOneTask(String handler, String inputJson, String extra) {
        String name = "wapi-" + UUID.randomUUID().toString().substring(0, 8);
        return startRun("{\"name\":\"" + name + "\",\"tasks\":[{\"key\":\"t\",\"handler\":\"" + handler
                + "\",\"input\":" + inputJson + (extra == null ? "" : "," + extra) + "}]}");
    }

    /** Claims until a task of {@code run} is returned (other tasks are completed as echo), within 10 s. */
    protected JsonNode claimTaskOf(WorkerClient client, UUID run) {
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (System.nanoTime() < deadline) {
            WorkerClient.Response claimed = client.claim(1);
            assertThat(claimed.status()).as(String.valueOf(claimed.body())).isEqualTo(200);
            for (JsonNode task : claimed.body().path("tasks")) {
                if (task.path("runId").asText().equals(run.toString())) {
                    return task;
                }
                client.complete(task, "null");
            }
            sleep(50);
        }
        throw new AssertionError("no task of run " + run + " could be claimed");
    }

    protected String state(String taskId) {
        return jdbc.queryForObject("SELECT state FROM task_instance WHERE id = ?::uuid", String.class, taskId);
    }

    protected ResponseEntity<String> postJson(String path, String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return http.postForEntity(path, new HttpEntity<>(body, headers), String.class);
    }

    protected JsonNode json(ResponseEntity<String> response) {
        return read(response.getBody());
    }

    protected JsonNode read(String text) {
        try {
            return mapper.readTree(text);
        } catch (Exception e) {
            throw new AssertionError("not JSON: " + text, e);
        }
    }

    protected static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
