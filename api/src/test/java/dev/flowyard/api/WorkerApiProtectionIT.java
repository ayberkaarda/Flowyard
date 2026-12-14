package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import dev.flowyard.api.WorkerClient.Response;
import dev.flowyard.api.workerapi.WorkerApiDatabase;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

/**
 * ADR 0012 tests 2 and 13 that need tight limits: the failure throttle never delays a valid credential, concurrent
 * large bodies are bounded, the task log line rate, and the bulkhead: with the worker API's pool exhausted a worker
 * call fails within about 2 s while operator routes answer and a revocation still lands within 5 s.
 */
@TestPropertySource(properties = {"flowyard.worker-api.max-auth-failures-per-second=5",
        "flowyard.worker-api.max-auth-delayed=3", "flowyard.worker-api.max-large-bodies=2",
        "flowyard.worker-api.max-log-lines-per-second=5", "flowyard.worker-api.db-pool-size=2"})
class WorkerApiProtectionIT extends WorkerApiITBase {

    private static final HttpClient RAW = HttpClient.newHttpClient();

    @Autowired
    WorkerApiDatabase database;

    @Test
    void aFloodOfBadTokensNeverDelaysAValidCredential() throws Exception {
        List<CompletableFuture<HttpResponse<String>>> flood = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            flood.add(RAW.sendAsync(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + workerPort.port()
                            + "/worker/v1/claims")).header("Authorization", "Bearer fyw_bad_" + "z".repeat(40))
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("{}"))
                    .build(), HttpResponse.BodyHandlers.ofString()));
        }
        Thread.sleep(200);
        WorkerClient valid = client();
        long started = System.nanoTime();
        Response answer = valid.register("flood", UUID.randomUUID(), 1);
        long millis = (System.nanoTime() - started) / 1_000_000;
        assertThat(answer.status()).isEqualTo(201);
        assertThat(millis).as("a valid credential is answered at once").isLessThan(800);
        List<Integer> statuses = new ArrayList<>();
        for (CompletableFuture<HttpResponse<String>> f : flood) {
            statuses.add(f.get().statusCode());
        }
        assertThat(statuses).contains(401, 429).doesNotContain(200);
    }

    @Test
    void concurrentLargeBodiesBeyondTheBoundAreRefusedWith429() throws Exception {
        String path = "/worker/v1/tasks/" + UUID.randomUUID() + "/complete";
        List<Socket> held = new ArrayList<>();
        try {
            for (int i = 0; i < 2; i++) {
                Socket socket = new Socket("127.0.0.1", workerPort.port());
                OutputStream out = socket.getOutputStream();
                out.write(("POST " + path + " HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer " + BOOTSTRAP
                        + "\r\nContent-Type: application/json\r\nContent-Length: 3000000\r\n\r\n{\"output\":\"")
                        .getBytes(StandardCharsets.US_ASCII));
                out.flush();
                held.add(socket);
            }
            Thread.sleep(500);
            WorkerClient client = client();
            client.validate = false;
            String big = "{\"leaseToken\":\"" + UUID.randomUUID() + "\",\"attempt\":1,\"output\":\"" + "x".repeat(100_000)
                    + "\"}";
            Response refused = client.post(path, big);
            assertThat(refused.status()).isEqualTo(429);
            assertThat(refused.code()).isEqualTo("RATE_LIMITED");
            Response small = client.post(path, "{\"leaseToken\":\"" + UUID.randomUUID() + "\",\"attempt\":1}");
            assertThat(small.status()).as("small bodies are not bounded").isNotEqualTo(429);
        } finally {
            for (Socket socket : held) {
                socket.close();
            }
        }
        Thread.sleep(500);
        WorkerClient client = client();
        client.validate = false;
        Response after = client.post(path, "{\"leaseToken\":\"" + UUID.randomUUID() + "\",\"attempt\":1,\"output\":\""
                + "x".repeat(100_000) + "\"}");
        assertThat(after.status()).as("the permits are given back").isNotEqualTo(429);
    }

    @Autowired
    org.springframework.context.ApplicationContext context;

    @Test
    void fanInReadsBeyondTheBoundAreRefusedWith429() throws Exception {
        Object controller = context.getBean(Class.forName("dev.flowyard.api.workerapi.WorkerApiController"));
        java.lang.reflect.Field field = controller.getClass().getDeclaredField("largeFanIns");
        field.setAccessible(true);
        java.util.concurrent.Semaphore permits = (java.util.concurrent.Semaphore) field.get(controller);
        WorkerClient client = registered("fanin", 1);
        JsonNode task = Stack.task();
        permits.acquire(2);
        try {
            Response refused = client.fanIn(task);
            assertThat(refused.status()).isEqualTo(429);
            assertThat(refused.code()).isEqualTo("RATE_LIMITED");
        } finally {
            permits.release(2);
        }
        assertThat(client.fanIn(task).status()).isEqualTo(200);
    }

    /** A made-up task: a fan-in read of it answers lease_lost once a permit is free. */
    private static final class Stack {
        static JsonNode task() {
            com.fasterxml.jackson.databind.node.ObjectNode node = WorkerClient.MAPPER.createObjectNode();
            node.put("taskId", UUID.randomUUID().toString());
            node.put("leaseToken", UUID.randomUUID().toString());
            node.put("attempt", 1);
            return node;
        }
    }

    @Test
    void theTaskLogLineRateIsPerCredential() {
        WorkerClient client = registered("lines", 1);
        JsonNode task = claimTaskOf(client, startOneTask("echo", "1", null));
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            lines.add("line " + i);
        }
        // The first 10 lines of an attempt are free; the other 20 are over the burst of 10.
        assertThat(client.logs(task, lines.subList(0, 10)).result()).isEqualTo("written");
        Response limited = client.logs(task, lines.subList(10, 30));
        assertThat(limited.status()).isEqualTo(429);
        assertThat(limited.headers().firstValue("Retry-After")).isPresent();
    }

    /** A repeated batch writes nothing, so it must not use up the rate of the credential's other tasks. */
    @Test
    void aReplayedBatchGivesItsLinesBackToTheLineRate() {
        WorkerClient client = registered("again", 1);
        JsonNode task = claimTaskOf(client, startOneTask("echo", "1", null));
        assertThat(client.logs(task, 1, java.util.Collections.nCopies(10, "free")).result()).isEqualTo("written");
        List<String> four = java.util.Collections.nCopies(4, "charged");
        assertThat(client.logs(task, 2, four).result()).isEqualTo("written");
        // 6 of the burst of 10 are left, and 5 per second come back: without a refund the rate refuses a few of these.
        for (int i = 0; i < 20; i++) {
            Response again = client.logs(task, 2, four);
            assertThat(again.status()).isEqualTo(200);
            assertThat(again.body().path("replayed").asBoolean()).isTrue();
        }
    }

    /** Calls at the same time share the attempt's 10 free lines; they do not get 10 each. */
    @Test
    void parallelLogCallsOfOneAttemptShareItsFreeLines() throws Exception {
        WorkerClient client = registered("burst", 1);
        List<String> ten = java.util.Collections.nCopies(10, "parallel");
        long started = System.nanoTime();
        int attempts = 5;
        for (int i = 0; i < attempts; i++) {
            JsonNode task = claimTaskOf(client, startOneTask("echo", "1", null));
            List<CompletableFuture<Response>> calls = new ArrayList<>();
            for (int c = 0; c < 8; c++) {
                calls.add(CompletableFuture.supplyAsync(() -> client.logs(task, ten),
                        runnable -> Thread.ofVirtual().start(runnable)));
            }
            for (CompletableFuture<Response> call : calls) {
                assertThat(call.get().status()).isIn(200, 429);
            }
            assertThat(client.complete(task, "1").result()).isEqualTo("succeeded");
        }
        double seconds = (System.nanoTime() - started) / 1e9;
        Integer written = jdbc.queryForObject("SELECT count(*) FROM task_log WHERE message = 'parallel'",
                Integer.class);
        // The free lines of every attempt, the credential's burst of 10 and its 5 lines per second.
        assertThat(written).isGreaterThanOrEqualTo(attempts * 10)
                .isLessThanOrEqualTo((int) (attempts * 10 + 10 + 5 * seconds));
    }

    /** Every outcome carries a line at a rate of 5 lines per second: the line rate does not hold the tasks back. */
    @Test
    void theLinesOfShortTasksDoNotCountAgainstTheLineRate() {
        WorkerClient client = registered("short", 10);
        startEchoTasks(30);
        for (int done = 0; done < 30;) {
            Response claimed = client.claim(10);
            assertThat(claimed.status()).isEqualTo(200);
            for (JsonNode task : claimed.body().path("tasks")) {
                Response completed = client.post("/worker/v1/tasks/" + task.path("taskId").asText() + "/complete",
                        "{\"leaseToken\":\"" + task.path("leaseToken").asText() + "\",\"attempt\":1,\"output\":1,"
                                + "\"logs\":[{\"level\":\"INFO\",\"message\":\"echo\"}]}");
                assertThat(completed.status()).isEqualTo(200);
                done++;
            }
        }
    }

    @Test
    void anExhaustedWorkerPoolFailsWorkerCallsFastWhileOperatorRoutesAnswerAndRevocationLands() throws Exception {
        WorkerClient revoked = registered("revk", 1);
        String name = revoked.token.substring(4, revoked.token.indexOf('_', 4));
        List<Connection> held = new ArrayList<>();
        try {
            for (int i = 0; i < 2; i++) {
                held.add(database.pool().getConnection());
            }
            long started = System.nanoTime();
            Response unavailable = client().register("bulkhead", UUID.randomUUID(), 1);
            long millis = (System.nanoTime() - started) / 1_000_000;
            assertThat(unavailable.status()).isEqualTo(503);
            assertThat(unavailable.code()).isEqualTo("UNAVAILABLE");
            assertThat(millis).isBetween(1500L, 4000L);
            started = System.nanoTime();
            assertThat(http.getForEntity("/runs?size=1", String.class).getStatusCode().value()).isEqualTo(200);
            assertThat((System.nanoTime() - started) / 1_000_000).isLessThan(1000);
            postJson("/worker-credentials/" + name + "/revoke", "");
            // A call that passes authentication waits 2 s for the pool, so one started just before the reload ends
            // after the deadline with 503: the call that decides is the first one started after it.
            long deadline = System.nanoTime() + 6_000_000_000L;
            int status = 0;
            boolean afterDeadline = false;
            while (status != 401 && !afterDeadline) {
                afterDeadline = System.nanoTime() >= deadline;
                status = revoked.claim(1).status();
                Thread.sleep(250);
            }
            assertThat(status).as("the revocation reached this replica within 5 s").isEqualTo(401);
        } finally {
            for (Connection connection : held) {
                connection.close();
            }
        }
    }
}
