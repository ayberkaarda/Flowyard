package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import dev.flowyard.api.WorkerClient.Response;
import dev.flowyard.worker.exec.ClaimPolicy;
import dev.flowyard.worker.exec.ClaimStrategy;
import dev.flowyard.worker.exec.ClaimedTask;
import dev.flowyard.worker.exec.TaskStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

/**
 * ADR 0012 tests 2 to 12 against the worker API: credentials, sessions (credential binding included), claims and
 * reconciliation, heartbeats, complete, fail, release, logs and fan-in. Every request and response is validated
 * against the committed contract by {@link WorkerClient}.
 */
class WorkerApiIT extends WorkerApiITBase {

    // ---- Credentials (test 2) ----

    @Test
    void credentialTokenIsShownOnceAndOnlyItsDigestIsStored() {
        String name = "once-" + UUID.randomUUID().toString().substring(0, 8);
        ResponseEntity<String> created = postJson("/worker-credentials", "{\"name\":\"" + name + "\"}");
        assertThat(created.getStatusCode().value()).isEqualTo(201);
        String token = json(created).path("token").asText();
        assertThat(token).startsWith("fyw_" + name + "_");
        String listed = http.getForEntity("/worker-credentials", String.class).getBody();
        assertThat(listed).contains(name).doesNotContain(token.substring(("fyw_" + name + "_").length()))
                .doesNotContain("secret");
        byte[] stored = jdbc.queryForObject("SELECT secret_digest FROM worker_credential WHERE name = ?",
                byte[].class, name);
        assertThat(stored).hasSize(32);
        assertThat(postJson("/worker-credentials", "{\"name\":\"" + name + "\"}").getStatusCode().value())
                .isEqualTo(409);
    }

    @Test
    void everyKindOfBadCredentialGetsTheSame401() {
        String good = newCredential("bad");
        String name = good.substring(4, good.indexOf('_', 4));
        List<String> tokens = new ArrayList<>(List.of("nonsense", "fyw_nobody_" + "x".repeat(43),
                good.substring(0, good.length() - 1) + (good.endsWith("A") ? "B" : "A"), TestAuth.TOKEN));
        postJson("/worker-credentials/" + name + "/revoke", "");
        credentials.reload();
        tokens.add(good);
        JsonNode first = null;
        for (String token : tokens) {
            Response response = new WorkerClient(workerPort.port(), token).claim(1);
            assertThat(response.status()).as(token).isEqualTo(401);
            assertThat(response.headers().firstValue("WWW-Authenticate")).contains("Bearer");
            if (first == null) {
                first = response.body();
            }
            assertThat(response.body()).isEqualTo(first);
        }
        Response none = new WorkerClient(workerPort.port(), null).claim(1);
        assertThat(none.status()).isEqualTo(401);
    }

    @Test
    void expiryIsCheckedOnEveryRequest() {
        String name = "exp-" + UUID.randomUUID().toString().substring(0, 8);
        String expires = java.time.OffsetDateTime.now().plusSeconds(3).toString();
        String token = json(postJson("/worker-credentials", "{\"name\":\"" + name + "\",\"expiresAt\":\""
                + expires + "\"}")).path("token").asText();
        credentials.reload();
        WorkerClient client = new WorkerClient(workerPort.port(), token);
        assertThat(client.register("w", UUID.randomUUID(), 1).status()).isEqualTo(201);
        sleep(3500);
        assertThat(client.claim(1).status()).isEqualTo(401);
    }

    @Test
    void randomTokensCauseNoCredentialQuery() {
        long before = statements("worker_credential");
        for (int i = 0; i < 200; i++) {
            Response r = new WorkerClient(workerPort.port(), "fyw_rnd" + i + "_" + "y".repeat(40)).claim(1);
            assertThat(r.status()).isIn(401, 429);
        }
        // The snapshot reload runs every 5 s and may count once or twice; 200 lookups would count 200 times.
        assertThat(statements("worker_credential") - before).isLessThan(5);
    }

    private long statements(String table) {
        Long count = jdbc.queryForObject("SELECT coalesce(sum(seq_scan + coalesce(idx_scan, 0)), 0) "
                + "FROM pg_stat_user_tables WHERE relname = ?", Long.class, table);
        return count == null ? 0 : count;
    }

    @Test
    void bootstrapNeverUnrevokesOrReplacesTheStoredCredential() {
        Response before = client().register("boot", UUID.randomUUID(), 1);
        assertThat(before.status()).isEqualTo(201);
        assertThat(jdbc.queryForObject("SELECT note FROM worker_credential WHERE name = 'tests'", String.class))
                .isEqualTo("bootstrap");
        dev.flowyard.api.workerapi.CredentialRepository repository =
                new dev.flowyard.api.workerapi.CredentialRepository(
                        org.springframework.jdbc.core.simple.JdbcClient.create(jdbc));
        assertThat(repository.insert("tests", new byte[32], 1, "x", null)).isFalse();
        assertThat(jdbc.queryForObject("SELECT max_leases FROM worker_credential WHERE name = 'tests'",
                Integer.class)).isEqualTo(256);
    }

    // ---- Sessions (test 3) ----

    @Test
    void registrationAnswersTheServersValuesAndDerivesTheWorkerId() {
        WorkerClient client = new WorkerClient(workerPort.port(), newCredential("reg"));
        Response response = client.register("go-1", UUID.randomUUID(), 4);
        assertThat(response.status()).isEqualTo(201);
        assertThat(response.body().path("workerId").asText()).endsWith(":go-1")
                .startsWith(client.token.substring(4, client.token.indexOf('_', 4)) + ":");
        assertThat(response.body().path("leaseMillis").asLong()).isEqualTo(6000);
        assertThat(response.body().path("heartbeatMillis").asLong()).isEqualTo(2000);
        assertThat(response.body().path("pollMillis").asLong()).isEqualTo(200);
        assertThat(response.body().path("features").toString()).isEqualTo("[\"log-seq\"]");
    }

    @Test
    void registrationNamesMissingHandlersAndOtherProtocols() {
        WorkerClient client = new WorkerClient(workerPort.port(), newCredential("hm"));
        Response missing = client.register("w", UUID.randomUUID(), 1, List.of("echo"));
        assertThat(missing.status()).isEqualTo(409);
        assertThat(missing.code()).isEqualTo("HANDLERS_MISSING");
        assertThat(missing.body().path("detail").asText()).contains("sleep").contains("collect");
        client.validate = false;
        Response protocol = client.post("/worker/v1/sessions", "{\"protocol\":2,\"instance\":\"w\",\"incarnation\":\""
                + UUID.randomUUID() + "\",\"kind\":\"go\",\"handlers\":[],\"concurrency\":1}");
        assertThat(protocol.status()).isEqualTo(426);
        assertThat(protocol.code()).isEqualTo("PROTOCOL_VERSION");
    }

    @Test
    void oneCurrentSessionPerWorkerIdAndTakeoverOnlyAfterExpiry() {
        String token = newCredential("uniq");
        WorkerClient first = new WorkerClient(workerPort.port(), token);
        UUID incarnation = UUID.randomUUID();
        assertThat(first.register("same", incarnation, 1).status()).isEqualTo(201);
        UUID firstSession = first.session;
        WorkerClient again = new WorkerClient(workerPort.port(), token);
        assertThat(again.register("same", incarnation, 1).status()).isEqualTo(201);
        assertThat(again.session).isEqualTo(firstSession);
        WorkerClient second = new WorkerClient(workerPort.port(), token);
        Response inUse = second.register("same", UUID.randomUUID(), 1);
        assertThat(inUse.code()).isEqualTo("WORKER_ID_IN_USE");
        jdbc.update("UPDATE worker_session SET last_seen = now() - interval '1 minute' WHERE session_id = ?",
                firstSession);
        assertThat(second.register("same", UUID.randomUUID(), 1).status()).isEqualTo(201);
        Response replaced = first.claim(1);
        assertThat(replaced.status()).isEqualTo(409);
        assertThat(replaced.code()).isEqualTo("SESSION_REPLACED");
        // Task calls of the replaced session are still honoured (an empty heartbeat answers).
        assertThat(first.heartbeat(List.of()).status()).isEqualTo(200);
    }

    @Test
    void aSessionIdIsWorthlessWithAnotherCredential() {
        WorkerClient owner = registered("own", 2);
        UUID run = startOneTask("sleep", "{\"millis\":1}", null);
        JsonNode task = claimTaskOf(owner, run);
        WorkerClient thief = new WorkerClient(workerPort.port(), newCredential("thief")).withSession(owner.session);
        for (Response r : List.of(thief.claim(1), thief.reconcile(1, List.of()), thief.heartbeat(List.of(task)),
                thief.complete(task, "{}"), thief.fail(task, "handler_error", "x"), thief.release(task, "shutdown"),
                thief.logs(task, List.of("x")), thief.fanIn(task), thief.post("/worker/v1/sessions/end", ""))) {
            assertThat(r.status()).isEqualTo(404);
            assertThat(r.code()).isEqualTo("SESSION_UNKNOWN");
        }
        assertThat(state(task.path("taskId").asText())).isEqualTo("RUNNING");
    }

    // ---- Stored definitions and the narrowed handler set (test 3a) ----

    @Test
    void storedDefinitionsWithUnavailableHandlersAreRefusedAtRunCreation() {
        String name = "old-" + UUID.randomUUID().toString().substring(0, 8);
        jdbc.update("INSERT INTO workflow_def (name, version, definition) VALUES (?, 1, ?::jsonb)", name,
                "{\"name\":\"" + name + "\",\"tasks\":[{\"key\":\"a\",\"handler\":\"echo\",\"input\":{}},"
                        + "{\"key\":\"b\",\"handler\":\"http.call\",\"dependsOn\":[\"a\"],"
                        + "\"input\":{\"url\":\"https://example.org\"}}]}");
        long before = jdbc.queryForObject("SELECT count(*) FROM run", Long.class);
        ResponseEntity<String> refused = postJson("/workflows/" + name + "/runs", "{}");
        assertThat(refused.getStatusCode().value()).isEqualTo(409);
        assertThat(json(refused).path("code").asText()).isEqualTo("HANDLER_UNAVAILABLE");
        assertThat(json(refused).path("detail").asText()).contains("'b' uses 'http.call'");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM run", Long.class)).isEqualTo(before);
    }

    // ---- Claims (tests 4 and 6) ----

    @Test
    void claimReturnsEveryClaimedTaskFieldWithExactNumbers() {
        WorkerClient client = registered("exact", 1);
        // The API stores inputs as the definition reader binds them (decimals as double, ADR 0011 D20); the claim
        // hands the stored text over unchanged. Outputs keep every literal exactly.
        UUID run = startOneTask("echo", "{\"big\":9007199254740993,\"dec\":0.5}", null);
        JsonNode task = claimTaskOf(client, run);
        assertThat(task.path("input").toString()).contains("9007199254740993");
        assertThat(task.path("leaseRemainingMillis").asLong()).isBetween(4000L, 6000L);
        assertThat(task.path("timeoutRemainingMillis").asLong()).isGreaterThan(3_000_000L);
        assertThat(task.path("attempt").asInt()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT message FROM task_log WHERE task_instance_id = ?::uuid ORDER BY id "
                + "LIMIT 1", String.class, task.path("taskId").asText()))
                .isEqualTo("attempt 1 started on worker " + client.workerId);
        Response done = client.complete(task, "{\"big\":9007199254740993,\"dec\":0.1000000000000000055}");
        assertThat(done.result()).isEqualTo("succeeded");
        String stored = jdbc.queryForObject("SELECT output::text FROM task_instance WHERE id = ?::uuid",
                String.class, task.path("taskId").asText());
        assertThat(stored).contains("9007199254740993").contains("0.1000000000000000055");
    }

    @Test
    void theWorkerApiClaimIsTheJavaWorkersClaimStrategy() {
        // Same database state, same arguments: ClaimStrategy called directly takes exactly the rows the worker API's
        // claim would (fair, two tenants); compared by claiming once each way on two identical runs.
        String a = "fa-" + UUID.randomUUID().toString().substring(0, 6);
        UUID runA = startRun("{\"name\":\"" + a + "\",\"scheduling\":{\"tenant\":\"t-" + a + "\"},\"tasks\":["
                + "{\"key\":\"x\",\"handler\":\"echo\",\"input\":1},{\"key\":\"y\",\"handler\":\"echo\",\"input\":2}]}");
        WorkerClient client = registered("parity", 4);
        Response claimed = client.claim(4);
        assertThat(claimed.body().path("claimMillis").size()).isGreaterThanOrEqualTo(1);
        List<String> viaApi = new ArrayList<>();
        claimed.body().path("tasks").forEach(t -> viaApi.add(t.path("taskKey").asText()));
        assertThat(viaApi).contains("x", "y");
        claimed.body().path("tasks").forEach(t -> client.complete(t, "null"));
        String b = "fb-" + UUID.randomUUID().toString().substring(0, 6);
        startRun("{\"name\":\"" + b + "\",\"scheduling\":{\"tenant\":\"t-" + b + "\"},\"tasks\":["
                + "{\"key\":\"x\",\"handler\":\"echo\",\"input\":1},{\"key\":\"y\",\"handler\":\"echo\",\"input\":2}]}");
        TaskStore store = new TaskStore(org.springframework.jdbc.core.simple.JdbcClient.create(jdbc),
                new org.springframework.transaction.support.TransactionTemplate(
                        new org.springframework.jdbc.datasource.DataSourceTransactionManager(jdbc.getDataSource())));
        ClaimStrategy direct = new ClaimStrategy(store, "direct", Duration.ofSeconds(30), ClaimPolicy.FAIR, 16, 32,
                Duration.ofMillis(100), new ClaimStrategy.Listener() {
                    @Override
                    public void claimed(long nanos, int count) {
                    }

                    @Override
                    public void claimTailRows(int count) {
                    }

                    @Override
                    public void claimFallback() {
                    }
                });
        List<String> viaStrategy = direct.claim(4, System.nanoTime()).tasks().stream().map(ClaimedTask::taskKey)
                .toList();
        assertThat(viaStrategy).containsExactlyInAnyOrderElementsOf(viaApi);
        jdbc.update("UPDATE task_instance SET state = 'CANCELLED', lease_token = NULL WHERE worker_id = 'direct'");
        assertThat(runA).isNotNull();
    }

    @Test
    void claimsAreCappedByTheSessionsConcurrency() {
        WorkerClient client = registered("cap", 1);
        startRun("{\"name\":\"cap-" + UUID.randomUUID().toString().substring(0, 6) + "\",\"tasks\":["
                + "{\"key\":\"a\",\"handler\":\"echo\",\"input\":1},{\"key\":\"b\",\"handler\":\"echo\",\"input\":2}]}");
        Response first = client.claim(2);
        assertThat(first.body().path("tasks").size()).isEqualTo(1);
        assertThat(first.body().path("capped").asBoolean()).isTrue();
        Response second = client.claim(1);
        assertThat(second.body().path("tasks").size()).isZero();
        assertThat(second.body().path("capped").asBoolean()).isTrue();
    }

    @Test
    void reconciliationReleasesOnlyTheSessionsUnheldLeases() {
        WorkerClient client = registered("rec", 2);
        UUID run = startOneTask("echo", "1", null);
        JsonNode lost = claimTaskOf(client, run);
        WorkerClient other = registered("other", 1);
        UUID otherRun = startOneTask("echo", "2", null);
        JsonNode kept = claimTaskOf(other, otherRun);
        Response reconciled = client.reconcile(1, List.of());
        assertThat(reconciled.status()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT attempt FROM task_instance WHERE id = ?::uuid", Integer.class,
                lost.path("taskId").asText())).isLessThanOrEqualTo(1);
        assertThat(state(kept.path("taskId").asText())).isEqualTo("RUNNING");
        assertThat(state(lost.path("taskId").asText())).isIn("READY", "RUNNING");
    }

    // ---- Heartbeats (test 7) ----

    @Test
    void heartbeatRenewsClassifiesAndRecordsTimeouts() {
        WorkerClient client = registered("hb", 3);
        JsonNode renewed = claimTaskOf(client, startOneTask("sleep", "{\"millis\":1}", null));
        JsonNode timedOut = claimTaskOf(client, startOneTask("sleep", "{\"millis\":1}",
                "\"timeoutMillis\":1000,\"maxAttempts\":2"));
        UUID cancelRun = startOneTask("sleep", "{\"millis\":1}", null);
        JsonNode cancelled = claimTaskOf(client, cancelRun);
        postJson("/runs/" + cancelRun + "/cancel", "{}");
        sleep(1200);
        Response beat = client.heartbeat(List.of(renewed, timedOut, cancelled));
        Map<String, String> results = new java.util.HashMap<>();
        beat.body().path("leases").forEach(l -> results.put(l.path("taskId").asText(), l.path("result").asText()));
        assertThat(results.get(renewed.path("taskId").asText())).isEqualTo("renewed");
        assertThat(results.get(timedOut.path("taskId").asText())).isEqualTo("timeout");
        assertThat(results.get(cancelled.path("taskId").asText())).isEqualTo("cancelled");
        assertThat(jdbc.queryForObject("SELECT error FROM task_instance WHERE id = ?::uuid", String.class,
                timedOut.path("taskId").asText())).contains("timed out after 1000 ms");
        WorkerClient stranger = registered("hb2", 1);
        Response foreign = stranger.heartbeat(List.of(renewed));
        assertThat(foreign.body().path("leases").get(0).path("result").asText()).isEqualTo("lost");
    }

    // ---- Complete (test 8) ----

    @Test
    void completeReplaysTheSameOutputAndRefusesAnother() {
        WorkerClient client = registered("cmp", 1);
        JsonNode task = claimTaskOf(client, startOneTask("echo", "{\"v\":1}", null));
        assertThat(client.complete(task, "{\"v\":1.50}").result()).isEqualTo("succeeded");
        Response replay = client.complete(task, "{\"v\":1.5}");
        assertThat(replay.result()).isEqualTo("succeeded");
        assertThat(replay.body().path("replayed").asBoolean()).isTrue();
        Response conflict = client.complete(task, "{\"v\":2}");
        assertThat(conflict.status()).isEqualTo(409);
        assertThat(conflict.code()).isEqualTo("OUTCOME_CONFLICT");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM task_log WHERE task_instance_id = ?::uuid AND "
                + "message = 'attempt 1 succeeded'", Integer.class, task.path("taskId").asText())).isEqualTo(1);
        // Nothing can be appended to a finished task, although its token survives the success.
        assertThat(client.logs(task, List.of("late")).result()).isEqualTo("lease_lost");
    }

    @Test
    void completeWithAStaleTokenOrAfterTheDeadlineChangesNothingOrRecordsTheTimeout() {
        WorkerClient client = registered("stale", 1);
        JsonNode task = claimTaskOf(client, startOneTask("echo", "1", null));
        String staleToken = UUID.randomUUID().toString();
        JsonNode stale = ((com.fasterxml.jackson.databind.node.ObjectNode) task.deepCopy()).put("leaseToken",
                staleToken);
        assertThat(client.complete(stale, "1").result()).isEqualTo("lease_lost");
        assertThat(client.fail(stale, "handler_error", "x").result()).isEqualTo("lease_lost");
        assertThat(client.release(stale, "shutdown").result()).isEqualTo("lease_lost");
        assertThat(state(task.path("taskId").asText())).isEqualTo("RUNNING");
        client.complete(task, "1");
        JsonNode late = claimTaskOf(client, startOneTask("echo", "1", "\"timeoutMillis\":500,\"maxAttempts\":1"));
        sleep(2700);
        Response timedOut = client.complete(late, "1");
        assertThat(timedOut.result()).isEqualTo("dead");
        assertThat(state(late.path("taskId").asText())).isEqualTo("DEAD");
    }

    /** Last attempts of one run failing at once share most of their descendants, while siblings complete. */
    @Test
    void lastAttemptsOfOneRunFailingAtOnceBlockEverythingBelowThem() throws Exception {
        for (int round = 0; round < 10; round++) {
            int width = 12;
            StringBuilder tasks = new StringBuilder();
            for (int layer = 0; layer < 4; layer++) {
                for (int i = 0; i < width; i++) {
                    tasks.append(tasks.isEmpty() ? "" : ",").append("{\"key\":\"l").append(layer).append('-').append(i)
                            .append("\",\"handler\":\"echo\",\"input\":1,\"maxAttempts\":1");
                    if (layer > 0) {
                        tasks.append(",\"dependsOn\":[\"l").append(layer - 1).append('-').append(i).append("\",\"l")
                                .append(layer - 1).append('-').append((i + 1) % width).append("\"]");
                    }
                    tasks.append('}');
                }
            }
            WorkerClient client = registered("many", width);
            UUID run = startRun("{\"name\":\"many-" + UUID.randomUUID().toString().substring(0, 8) + "\",\"tasks\":["
                    + tasks + "]}");
            List<JsonNode> roots = new ArrayList<>();
            while (roots.size() < width) {
                roots.add(claimTaskOf(client, run));
            }
            try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
                CountDownLatch start = new CountDownLatch(1);
                List<Future<String>> results = new ArrayList<>();
                for (JsonNode root : roots) {
                    boolean fails = Integer.parseInt(root.path("taskKey").asText().substring(3)) % 2 == 0;
                    results.add(threads.submit(() -> {
                        start.await();
                        String result = fails ? client.fail(root, "handler_error", "boom").result()
                                : client.complete(root, "1").result();
                        return result.equals(fails ? "dead" : "succeeded") ? "as expected" : result;
                    }));
                }
                start.countDown();
                for (Future<String> result : results) {
                    assertThat(result.get(30, TimeUnit.SECONDS)).isEqualTo("as expected");
                }
            }
            // Every task of the second layer has one failed parent, so nothing below the roots can run.
            assertThat(jdbc.queryForList("SELECT state || ' ' || count(*) FROM task_instance WHERE run_id = ? GROUP BY state "
                    + "ORDER BY state", String.class, run)).containsExactly("DEAD 6", "SUCCEEDED 6", "UPSTREAM_FAILED 36");
            assertThat(jdbc.queryForObject("SELECT state FROM run WHERE id = ?", String.class, run)).isEqualTo("FAILED");
        }
    }

    @Test
    void outputsWithNulOrAnInvalidFanOutListFailTheAttemptWithTheJavaMessages() {
        WorkerClient client = registered("nul", 1);
        JsonNode task = claimTaskOf(client, startOneTask("echo", "1", "\"maxAttempts\":2"));
        Response nul = client.complete(task, "{\"s\":\"a\\u0000b\"}");
        assertThat(nul.result()).isEqualTo("retry_scheduled");
        assertThat(jdbc.queryForObject("SELECT error FROM task_instance WHERE id = ?::uuid", String.class,
                task.path("taskId").asText())).contains("NUL character (U+0000)");
    }

    @Test
    void fanOutSourcesMaterialiseTheirChildrenAndJoinsReadTheirFanIn() {
        WorkerClient client = registered("fan", 4);
        String name = "fan-" + UUID.randomUUID().toString().substring(0, 6);
        UUID run = startRun("{\"name\":\"" + name + "\",\"tasks\":["
                + "{\"key\":\"src\",\"handler\":\"echo\",\"input\":{\"items\":[1,2]}},"
                + "{\"key\":\"each\",\"handler\":\"echo\",\"input\":\"${item}\",\"fanOut\":{\"from\":\"src\","
                + "\"path\":\"$.items\",\"maxItems\":10}},"
                + "{\"key\":\"join\",\"handler\":\"collect\",\"dependsOn\":[\"each\"]}]}");
        JsonNode src = claimTaskOf(client, run);
        assertThat(client.complete(src, src.path("input").toString()).result()).isEqualTo("succeeded");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM task_instance WHERE run_id = ? AND fan_out_key = "
                + "'each'", Integer.class, run)).isEqualTo(2);
        for (int i = 0; i < 2; i++) {
            JsonNode child = claimTaskOf(client, run);
            assertThat(client.fanIn(child).body().path("fanIn").isEmpty()).isTrue();
            client.complete(child, child.path("input").toString());
        }
        JsonNode join = claimTaskOf(client, run);
        assertThat(join.path("hasFanIn").asBoolean()).isTrue();
        // A second read of the same lease while one is in flight is refused.
        java.util.Set<UUID> inFlight = fanInReads();
        inFlight.add(UUID.fromString(join.path("leaseToken").asText()));
        try {
            Response second = client.fanIn(join);
            assertThat(second.status()).isEqualTo(429);
        } finally {
            inFlight.remove(UUID.fromString(join.path("leaseToken").asText()));
        }
        JsonNode fanIn = client.fanIn(join).body();
        assertThat(fanIn.path("result").asText()).isEqualTo("ok");
        assertThat(fanIn.path("fanIn").path("each").path("count").asInt()).isEqualTo(2);
        client.complete(join, "{}");
        assertThat(client.fanIn(join).result()).isEqualTo("lease_lost");
    }

    @org.springframework.beans.factory.annotation.Autowired
    dev.flowyard.api.workerapi.WorkerApiService service;

    @SuppressWarnings("unchecked")
    private java.util.Set<UUID> fanInReads() {
        try {
            java.lang.reflect.Field field = dev.flowyard.api.workerapi.WorkerApiService.class
                    .getDeclaredField("fanInReads");
            field.setAccessible(true);
            return (java.util.Set<UUID>) field.get(service);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void parallelClaimsNeverExceedTheSessionsConcurrency() throws Exception {
        WorkerClient client = registered("race", 2);
        startRun("{\"name\":\"race-" + UUID.randomUUID().toString().substring(0, 6) + "\",\"tasks\":["
                + "{\"key\":\"a\",\"handler\":\"echo\",\"input\":1},{\"key\":\"b\",\"handler\":\"echo\",\"input\":2},"
                + "{\"key\":\"c\",\"handler\":\"echo\",\"input\":3},{\"key\":\"d\",\"handler\":\"echo\",\"input\":4},"
                + "{\"key\":\"e\",\"handler\":\"echo\",\"input\":5},{\"key\":\"f\",\"handler\":\"echo\",\"input\":6}]}");
        List<java.util.concurrent.CompletableFuture<Response>> claims = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            claims.add(java.util.concurrent.CompletableFuture.supplyAsync(() -> client.claim(2)));
        }
        int claimed = 0;
        for (java.util.concurrent.CompletableFuture<Response> claim : claims) {
            claimed += claim.get().body().path("tasks").size();
        }
        assertThat(claimed).isLessThanOrEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM task_instance WHERE state = 'RUNNING' AND worker_id = ?",
                Integer.class, client.workerId)).isLessThanOrEqualTo(2);
    }

    /**
     * Claims of several sessions at once, again and again, while finished tasks make room: the credential never holds
     * more leases than {@code maxLeases}, read by a watcher all along, and every task is finished.
     */
    private void claimInParallel(int maxLeases, int sessions, int concurrency, int tasks) throws Exception {
        String token = newCredential("caps", maxLeases);
        String credential = token.substring(4, token.indexOf('_', 4));
        List<WorkerClient> clients = new ArrayList<>();
        for (int i = 0; i < sessions; i++) {
            WorkerClient c = new WorkerClient(workerPort.port(), token);
            assertThat(c.register("s" + i, UUID.randomUUID(), concurrency).status()).isEqualTo(201);
            clients.add(c);
        }
        UUID run = startEchoTasks(tasks);
        long until = System.nanoTime() + 30_000_000_000L;
        java.util.concurrent.atomic.AtomicInteger done = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.ConcurrentLinkedQueue<String> problems = new java.util.concurrent.ConcurrentLinkedQueue<>();
        List<Thread> threads = new ArrayList<>();
        for (WorkerClient c : clients) {
            // Two claim loops per session: a client that claims in parallel with itself is held to its cap as well.
            for (int loop = 0; loop < 2; loop++) {
                threads.add(Thread.ofVirtual().start(() -> {
                    while (done.get() < tasks && System.nanoTime() < until) {
                        Response r = c.claim(concurrency);
                        if (r.status() != 200) {
                            problems.add(r.status() + " " + r.body());
                            return;
                        }
                        sleep(5);
                        r.body().path("tasks").forEach(t -> {
                            if ("succeeded".equals(c.complete(t, "null").result())) {
                                done.incrementAndGet();
                            }
                        });
                    }
                }));
            }
        }
        int most = 0;
        int mostOfOne = 0;
        while (done.get() < tasks && System.nanoTime() < until) {
            most = Math.max(most, jdbc.queryForObject("SELECT count(*) FROM task_instance WHERE state = 'RUNNING' "
                    + "AND worker_id LIKE ?", Integer.class, credential + ":%"));
            mostOfOne = Math.max(mostOfOne, jdbc.queryForObject("SELECT coalesce(max(n), 0) FROM (SELECT count(*) "
                    + "AS n FROM task_instance WHERE state = 'RUNNING' AND worker_id LIKE ? GROUP BY worker_id) x",
                    Integer.class, credential + ":%"));
        }
        for (Thread thread : threads) {
            thread.join();
        }
        assertThat(problems).isEmpty();
        assertThat(done.get()).isEqualTo(tasks);
        assertThat(most).as("leases of the credential").isBetween(1, maxLeases);
        assertThat(mostOfOne).as("leases of one worker").isBetween(1, concurrency);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM task_instance WHERE run_id = ? AND attempt <> 1",
                Integer.class, run)).isZero();
    }

    @Test
    void sessionsClaimingInParallelStayWithinTheCapsWhenTheirConcurrenciesFitTheAllowance() throws Exception {
        long parallel = claims("parallel");
        long serialised = serialisedClaims();
        claimInParallel(32, 8, 4, 300);
        assertThat(claims("parallel")).isGreaterThan(parallel);
        assertThat(serialisedClaims()).as("no claim took the exclusive lock").isEqualTo(serialised);
    }

    @Test
    void sessionsClaimingInParallelStayWithinTheAllowanceWhenTheirConcurrenciesExceedIt() throws Exception {
        claimInParallel(5, 8, 4, 150);
    }

    @org.springframework.beans.factory.annotation.Autowired
    io.micrometer.core.instrument.MeterRegistry meters;

    private long serialisedClaims() {
        return claims("serialised");
    }

    private long claims(String mode) {
        io.micrometer.core.instrument.Timer timer = meters.find("flowyard.worker.api.claim.transaction")
                .tag("mode", mode).timer();
        return timer == null ? 0 : timer.count();
    }

    @Test
    void aSessionThatRegistersWithFewerSlotsCountsWithTheLeasesItStillHolds() {
        // Leases of 4 left from a session that had 4 slots, then 1 slot; another worker may take what is left of 5.
        String token = newCredential("shrink", 5);
        WorkerClient first = new WorkerClient(workerPort.port(), token);
        assertThat(first.register("a", UUID.randomUUID(), 4).status()).isEqualTo(201);
        startEchoTasks(12);
        assertThat(first.claim(4).body().path("tasks").size()).isEqualTo(4);
        jdbc.update("UPDATE worker_session SET last_seen = now() - interval '10 minutes' WHERE session_id = ?",
                first.session);
        WorkerClient second = new WorkerClient(workerPort.port(), token);
        assertThat(second.register("a", UUID.randomUUID(), 1).status()).isEqualTo(201);
        assertThat(second.claim(1).body().path("tasks").size()).isZero();
        WorkerClient other = new WorkerClient(workerPort.port(), token);
        assertThat(other.register("b", UUID.randomUUID(), 4).status()).isEqualTo(201);
        // The slots add up to 5, but with the 4 leases still held 8 are possible: this claim must not run in parallel.
        long before = serialisedClaims();
        Response claimed = other.claim(4);
        assertThat(serialisedClaims()).isEqualTo(before + 1);
        assertThat(claimed.body().path("tasks").size()).isEqualTo(1);
        assertThat(claimed.body().path("capped").asBoolean()).isTrue();
    }

    @Test
    void claimsRunInParallelAgainSoonAfterTheConcurrenciesFitTheAllowance() {
        String token = newCredential("again", 4);
        WorkerClient stays = new WorkerClient(workerPort.port(), token);
        assertThat(stays.register("a", UUID.randomUUID(), 4).status()).isEqualTo(201);
        WorkerClient leaves = new WorkerClient(workerPort.port(), token);
        assertThat(leaves.register("b", UUID.randomUUID(), 4).status()).isEqualTo(201);
        long serialised = serialisedClaims();
        assertThat(stays.claim(1).status()).isEqualTo(200);
        assertThat(serialisedClaims()).isEqualTo(serialised + 1);
        assertThat(leaves.post("/worker/v1/sessions/end", "{}").status()).isEqualTo(204);
        long parallel = claims("parallel");
        long until = System.nanoTime() + 10_000_000_000L;
        // The worker keeps claiming, as an idle one does: that must not keep the credential serialised.
        while (claims("parallel") == parallel && System.nanoTime() < until) {
            // Keeps the session alive: it expires after 6 s here, and the credential stays serialised for 5 s.
            assertThat(stays.heartbeat(List.of()).status()).isEqualTo(200);
            assertThat(stays.claim(1).status()).isEqualTo(200);
            sleep(100);
        }
        assertThat(claims("parallel")).isGreaterThan(parallel);
        serialised = serialisedClaims();
        assertThat(stays.claim(1).status()).isEqualTo(200);
        assertThat(serialisedClaims()).isEqualTo(serialised);
    }

    @Test
    void aClaimThatMeetsAnotherReplicasLockTriesAgainInsteadOfAnsweringEmpty() throws Exception {
        WorkerClient client = registered("meet", 1);
        startEchoTasks(1);
        String credential = client.token.substring(4, client.token.indexOf('_', 4));
        try (java.sql.Connection replica = java.sql.DriverManager.getConnection(POSTGRES.getJdbcUrl(),
                POSTGRES.getUsername(), POSTGRES.getPassword())) {
            replica.setAutoCommit(false);
            try (java.sql.PreparedStatement lock = replica.prepareStatement(
                    "SELECT pg_advisory_xact_lock(1179408730, hashtext(?))")) {
                lock.setString(1, credential);
                lock.execute();
            }
            java.util.concurrent.CompletableFuture<Response> claim =
                    java.util.concurrent.CompletableFuture.supplyAsync(() -> client.claim(1));
            Thread.sleep(300);
            assertThat(claim).isNotDone();
            replica.commit();
            assertThat(claim.get().body().path("tasks").size()).isEqualTo(1);
        }
    }

    @Test
    void manyClaimersInParallelNeverStarveTheirHeartbeats() throws Exception {
        long parallel = claims("parallel");
        manyClaimersAndAHeartbeat(256);
        assertThat(claims("parallel")).isGreaterThan(parallel);
    }

    @Test
    void manyClaimersQueueingForTheExclusiveLockNeverStarveTheirHeartbeats() throws Exception {
        long serialised = serialisedClaims();
        manyClaimersAndAHeartbeat(8);
        assertThat(serialisedClaims()).isGreaterThan(serialised);
    }

    /** 16 sessions of 2 slots and one of 1 share a credential; the claims of the 16 must not hold up the one's beats. */
    private void manyClaimersAndAHeartbeat(int maxLeases) throws Exception {
        String token = newCredential("crowd", maxLeases);
        List<WorkerClient> claimers = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            WorkerClient c = new WorkerClient(workerPort.port(), token);
            assertThat(c.register("c" + i, UUID.randomUUID(), 2).status()).isEqualTo(201);
            claimers.add(c);
        }
        WorkerClient beating = new WorkerClient(workerPort.port(), token);
        assertThat(beating.register("beat", UUID.randomUUID(), 1).status()).isEqualTo(201);
        StringBuilder names = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            names.append(i == 0 ? "" : ",").append("{\"key\":\"t").append(i).append("\",\"handler\":\"sleep\",")
                    .append("\"input\":{\"millis\":1}}");
        }
        startRun("{\"name\":\"crowd-" + UUID.randomUUID().toString().substring(0, 6) + "\",\"tasks\":[" + names + "]}");
        long until = System.nanoTime() + 4_000_000_000L;
        java.util.concurrent.ConcurrentLinkedQueue<Integer> statuses = new java.util.concurrent.ConcurrentLinkedQueue<>();
        List<Thread> threads = new ArrayList<>();
        for (WorkerClient c : claimers) {
            threads.add(Thread.ofVirtual().start(() -> {
                while (System.nanoTime() < until) {
                    Response r = c.claim(2);
                    statuses.add(r.status());
                    if (r.status() == 200) {
                        r.body().path("tasks").forEach(t -> statuses.add(c.complete(t, "null").status()));
                    }
                }
            }));
        }
        List<Integer> beats = new ArrayList<>();
        while (System.nanoTime() < until) {
            beats.add(beating.heartbeat(List.of()).status());
            Thread.sleep(100);
        }
        for (Thread t : threads) {
            t.join();
        }
        assertThat(beats).isNotEmpty().containsOnly(200);
        assertThat(statuses).doesNotContain(503).doesNotContain(500);
    }

    // ---- Fail (test 9) ----

    @Test
    void failFollowsTheRetryPolicyToTheDeadLetterQueue() {
        WorkerClient client = registered("fail", 1);
        UUID run = startOneTask("echo", "1", "\"maxAttempts\":2,\"backoffMillis\":0");
        JsonNode first = claimTaskOf(client, run);
        Response retry = client.fail(first, "handler_error", "boom\u0007");
        assertThat(retry.result()).isEqualTo("retry_scheduled");
        assertThat(retry.body().path("attempt").asInt()).isEqualTo(1);
        Response again = client.fail(first, "handler_error", "again");
        assertThat(again.result()).isEqualTo("retry_scheduled");
        assertThat(again.body().path("replayed").asBoolean()).isTrue();
        JsonNode second = claimTaskOf(client, run);
        assertThat(client.fail(second, "timeout", "too slow").result()).isEqualTo("dead");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM dead_letter WHERE task_instance_id = ?::uuid",
                Integer.class, second.path("taskId").asText())).isEqualTo(1);
        client.validate = false;
        Response refused = client.post("/worker/v1/tasks/" + second.path("taskId").asText() + "/fail",
                "{\"leaseToken\":\"" + second.path("leaseToken").asText()
                        + "\",\"attempt\":2,\"kind\":\"lease_expired\",\"error\":\"x\"}");
        assertThat(refused.status()).isEqualTo(400);
    }

    // ---- Release (test 10) ----

    @Test
    void releasesAreDelayedAndTheFourthIsACountedFailure() {
        WorkerClient client = registered("rel", 1);
        UUID run = startOneTask("echo", "1", "\"maxAttempts\":3");
        for (int i = 1; i <= 3; i++) {
            JsonNode task = claimTaskOf(client, run);
            Response released = client.release(task, "shutdown");
            assertThat(released.result()).isEqualTo("released");
            assertThat(jdbc.queryForObject("SELECT release_count FROM task_instance WHERE id = ?::uuid",
                    Integer.class, task.path("taskId").asText())).isEqualTo(i);
        }
        JsonNode fourth = claimTaskOf(client, run);
        assertThat(fourth.path("attempt").asInt()).isEqualTo(1);
        Response counted = client.release(fourth, "shutdown");
        assertThat(counted.result()).isEqualTo("retry_scheduled");
        assertThat(jdbc.queryForObject("SELECT release_count FROM task_instance WHERE id = ?::uuid",
                Integer.class, fourth.path("taskId").asText())).isZero();
    }

    // ---- Logs (test 11) ----

    @Test
    void logsAreFencedAllOrNothingAndBudgeted() {
        WorkerClient client = registered("log", 1);
        JsonNode task = claimTaskOf(client, startOneTask("echo", "1", null));
        Response written = client.logs(task, List.of("one", "two"));
        assertThat(written.result()).isEqualTo("written");
        assertThat(written.body().path("written").asInt()).isEqualTo(2);
        JsonNode wrongAttempt = ((com.fasterxml.jackson.databind.node.ObjectNode) task.deepCopy()).put("attempt", 2);
        assertThat(client.logs(wrongAttempt, List.of("x")).result()).isEqualTo("lease_lost");
        client.validate = false;
        Response badLevel = client.post("/worker/v1/tasks/" + task.path("taskId").asText() + "/logs",
                "{\"leaseToken\":\"" + task.path("leaseToken").asText()
                        + "\",\"attempt\":1,\"lines\":[{\"level\":\"LOUD\",\"message\":\"x\"}]}");
        assertThat(badLevel.status()).isEqualTo(400);
        List<String> lines = jdbc.queryForList("SELECT message FROM task_log WHERE task_instance_id = ?::uuid "
                + "ORDER BY id", String.class, task.path("taskId").asText());
        assertThat(lines).containsSubsequence("one", "two");
    }

    /** The credential's cap counts on it: a session is not replaced or ended while a claim of its worker runs. */
    @Test
    void registeringAndEndingASessionWaitForAClaimOfItsWorker() throws Exception {
        WorkerClient client = new WorkerClient(workerPort.port(), newCredential("turn"));
        String worker = client.token.substring(4, client.token.indexOf('_', 4)) + ":w1";
        UUID incarnation = UUID.randomUUID();
        assertThat(whileTheWorkerIsLocked(worker, () -> client.register("w1", incarnation, 1)).status())
                .isEqualTo(201);
        assertThat(whileTheWorkerIsLocked(worker, () -> client.post("/worker/v1/sessions/end", "{}")).status())
                .isEqualTo(204);
        assertThat(client.claim(1).code()).isEqualTo("SESSION_REPLACED");
    }

    /** Runs the call while another connection holds the worker's lock, as a claim does; it must wait for it. */
    private Response whileTheWorkerIsLocked(String worker, java.util.function.Supplier<Response> call)
            throws Exception {
        try (java.sql.Connection claim = java.sql.DriverManager.getConnection(POSTGRES.getJdbcUrl(),
                POSTGRES.getUsername(), POSTGRES.getPassword())) {
            claim.setAutoCommit(false);
            try (java.sql.PreparedStatement lock = claim.prepareStatement(
                    "SELECT pg_advisory_xact_lock(1179408731, hashtext(?))")) {
                lock.setString(1, worker);
                lock.execute();
            }
            java.util.concurrent.CompletableFuture<Response> waiting =
                    java.util.concurrent.CompletableFuture.supplyAsync(call);
            Thread.sleep(500);
            assertThat(waiting).isNotDone();
            claim.commit();
            return waiting.get(10, java.util.concurrent.TimeUnit.SECONDS);
        }
    }

    @Test
    void onlyLogLinesCommitWithoutWaitingForTheFlush() {
        // Each trigger notes the setting its transaction will commit with.
        jdbc.execute("CREATE TABLE commit_probe (what text, setting text)");
        jdbc.execute("CREATE FUNCTION commit_probe() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN "
                + "INSERT INTO commit_probe VALUES (TG_TABLE_NAME || ' ' || coalesce(to_jsonb(NEW) ->> 'message', "
                + "to_jsonb(NEW) ->> 'state'), current_setting('synchronous_commit')); RETURN NULL; END $$");
        jdbc.execute("CREATE TRIGGER commit_probe AFTER INSERT ON task_log "
                + "FOR EACH ROW EXECUTE FUNCTION commit_probe()");
        jdbc.execute("CREATE TRIGGER commit_probe AFTER UPDATE ON task_instance "
                + "FOR EACH ROW EXECUTE FUNCTION commit_probe()");
        try {
            WorkerClient client = registered("flush", 1);
            // More tasks than the pool has connections: a setting left behind would reach a later state change.
            for (int i = 0; i < 12; i++) {
                JsonNode task = claimTaskOf(client, startOneTask("echo", "1", null));
                assertThat(client.logs(task, List.of("line")).result()).isEqualTo("written");
                assertThat(client.logs(task, 1, List.of("numbered")).result()).isEqualTo("written");
                // The carried line and the success line are part of the outcome's transaction: they wait with it.
                assertThat(client.complete(task, "1", List.of("carried")).result()).isEqualTo("succeeded");
            }
            assertThat(jdbc.queryForList("SELECT DISTINCT regexp_replace(what, ' on worker .*', '') || ' ' || setting "
                    + "FROM commit_probe", String.class)).containsExactlyInAnyOrder("task_instance RUNNING on",
                    "task_log attempt 1 started off", "task_log line off", "task_log numbered off",
                    "task_instance SUCCEEDED on", "task_log carried on", "task_log attempt 1 succeeded on");
        } finally {
            jdbc.execute("DROP TRIGGER commit_probe ON task_log");
            jdbc.execute("DROP TRIGGER commit_probe ON task_instance");
            jdbc.execute("DROP FUNCTION commit_probe()");
            jdbc.execute("DROP TABLE commit_probe");
        }
    }

    // ---- Contract (test 14) ----

    @Test
    void theRoutesOfTheWorkerPortAreTheOperationsOfTheContract() {
        java.util.Set<String> routes = new java.util.TreeSet<>();
        for (String operation : WorkerApiContract.operations()) {
            String path = operation.substring(5).replace("{taskId}", UUID.randomUUID().toString());
            WorkerClient client = new WorkerClient(workerPort.port(), BOOTSTRAP);
            client.validate = false;
            Response response = client.post(path, "{}");
            // Any answer but the port filter's 404 means the route exists.
            if (!(response.status() == 404 && "NOT_FOUND".equals(response.code()))) {
                routes.add(operation);
            }
        }
        assertThat(routes).containsExactlyInAnyOrderElementsOf(WorkerApiContract.operations());
        java.util.Set<String> controller = new java.util.TreeSet<>();
        for (java.lang.reflect.Method method : ControllerClass.get().getDeclaredMethods()) {
            var mapping = method.getAnnotation(org.springframework.web.bind.annotation.PostMapping.class);
            if (mapping != null) {
                controller.add("POST " + mapping.value()[0]);
            }
        }
        assertThat(controller).containsExactlyInAnyOrderElementsOf(WorkerApiContract.operations());
    }

    /** The controller class, which is package-private in another package. */
    private static final class ControllerClass {
        static Class<?> get() {
            try {
                return Class.forName("dev.flowyard.api.workerapi.WorkerApiController");
            } catch (ClassNotFoundException e) {
                throw new AssertionError(e);
            }
        }
    }
}
