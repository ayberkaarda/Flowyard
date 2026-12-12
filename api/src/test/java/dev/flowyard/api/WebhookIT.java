package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import dev.flowyard.api.trigger.WebhookIngressFilter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Flow;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

/** {@code POST /hooks/{triggerId}} end to end over HTTP (ADR 0008, test 11). */
class WebhookIT extends PostgresIT {

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private WebhookIngressFilter ingress;

    @LocalServerPort
    private int port;

    private final HttpClient client = HttpClient.newHttpClient();
    private String workflow;
    private UUID id;
    private String secret;

    @BeforeEach
    void webhookTrigger() {
        workflow = uniqueName("hooked");
        postJson("/workflows", """
                {"name": "%s", "tasks": [{"key": "a", "handler": "echo"}]}""".formatted(workflow));
        JsonNode created = json(postJson("/triggers", """
                {"name": "%s", "kind": "WEBHOOK", "workflow": {"name": "%s"},
                 "params": {"static": "s", "ref": "static"},
                 "webhook": {"mappings": {"ref": "/ref", "missing": "/nope"}, "rateLimitPerMinute": 600}}"""
                .formatted(uniqueName("hook"), workflow)));
        id = UUID.fromString(created.path("id").asText());
        secret = created.path("secret").asText();
        assertThat(secret).startsWith("fys_");
    }

    @AfterEach
    void resetClock() {
        ingress.setClock(Clock.systemUTC());
    }

    static String sign(String secret, String timestamp, String body) {
        return "v1=" + HexFormat.of().formatHex(hmac(secret, timestamp + "." + body));
    }

    private static byte[] hmac(String secret, String data) {
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private long dbNow() {
        return jdbc.queryForObject("SELECT extract(epoch FROM clock_timestamp())::bigint", Long.class);
    }

    private HttpResponse<String> send(UUID trigger, String timestamp, String signature, String body,
            String contentType) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/hooks/"
                + trigger)).POST(HttpRequest.BodyPublishers.ofString(body));
        if (timestamp != null) {
            request.header("X-Flowyard-Timestamp", timestamp);
        }
        if (signature != null) {
            request.header("X-Flowyard-Signature", signature);
        }
        if (contentType != null) {
            request.header("Content-Type", contentType);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> deliver(long ts, String body, String... secrets) throws Exception {
        String timestamp = Long.toString(ts);
        List<String> signatures = java.util.Arrays.stream(secrets).map(s -> sign(s, timestamp, body)).toList();
        return send(id, timestamp, String.join(",", signatures), body, "application/json");
    }

    private long firings() {
        return jdbc.queryForObject("SELECT count(*) FROM trigger_firing WHERE trigger_id = ?", Long.class, id);
    }

    private JsonNode body(HttpResponse<String> response) throws Exception {
        return mapper.readTree(response.body());
    }

    @Test
    void aValidSignatureStartsARunWithTheMappedParams() throws Exception {
        HttpResponse<String> response = deliver(dbNow(), "{\"ref\": \"refs/heads/main\", \"n\": 1}", secret);
        assertThat(response.statusCode()).isEqualTo(202);
        JsonNode result = body(response);
        assertThat(result.path("triggerId").asText()).isEqualTo(id.toString());
        assertThat(result.path("outcome").asText()).isEqualTo("STARTED");
        assertThat(result.path("duplicate").asBoolean()).isFalse();
        JsonNode run = json(get("/runs/" + result.path("runId").asText()));
        JsonNode params = run.path("params");
        assertThat(params.path("static").asText()).isEqualTo("s");
        assertThat(params.path("ref").asText()).isEqualTo("refs/heads/main");
        assertThat(params.path("payload").path("n").asInt()).isEqualTo(1);
        assertThat(params.has("missing")).isTrue();
        assertThat(params.path("missing").isNull()).isTrue();
        assertThat(run.path("trigger").path("id").asText()).isEqualTo(id.toString());
        assertThat(run.path("trigger").path("source").asText()).isEqualTo("WEBHOOK");
        assertThat(run.path("trigger").path("scheduledFor").isNull()).isTrue();
    }

    /** ADR 0011, test 1a: strict definition parsing does not reach webhook payloads, which third parties send. */
    @Test
    void aPayloadWithADuplicateKeyIsStillAccepted() throws Exception {
        HttpResponse<String> response = deliver(dbNow(), "{\"ref\": \"a\", \"ref\": \"b\"}", secret);
        assertThat(response.statusCode()).isEqualTo(202);
        JsonNode run = json(get("/runs/" + body(response).path("runId").asText()));
        assertThat(run.path("params").path("ref").asText()).isEqualTo("b");
    }

    @Test
    void everyAuthenticationFailureIsTheSame401AndWritesNothing() throws Exception {
        String body = "{}";
        long now = dbNow();
        String ts = Long.toString(now);
        String cronTrigger = json(postJson("/triggers", """
                {"name": "%s", "kind": "CRON", "workflow": {"name": "%s"},
                 "cron": {"expression": "0 2 * * *", "timezone": "UTC"}}""".formatted(uniqueName("cron"), workflow)))
                .path("id").asText();
        List<HttpResponse<String>> responses = new java.util.ArrayList<>();
        responses.add(send(id, ts, sign("fys_wrong", ts, body), body, "application/json"));
        responses.add(send(UUID.randomUUID(), ts, sign(secret, ts, body), body, "application/json"));
        responses.add(send(UUID.fromString(cronTrigger), ts, sign(secret, ts, body), body, "application/json"));
        responses.add(send(id, ts, "v1=xyz", body, "application/json"));
        responses.add(send(id, "not-a-number", sign(secret, ts, body), body, "application/json"));
        responses.add(send(id, null, sign(secret, ts, body), body, "application/json"));
        // Stale and future by the database clock; this replica's clock is skewed the same way, so the prefilter
        // lets them through and the decision under the lock refuses them.
        for (long offset : new long[] {-400, 400}) {
            String skewed = Long.toString(now + offset);
            ingress.setClock(Clock.fixed(Instant.ofEpochSecond(now + offset), ZoneOffset.UTC));
            responses.add(send(id, skewed, sign(secret, skewed, body), body, "application/json"));
        }
        assertThat(responses).allSatisfy(r -> {
            assertThat(r.statusCode()).isEqualTo(401);
            assertThat(r.headers().firstValue("WWW-Authenticate")).isEmpty();
        });
        assertThat(responses.stream().map(r -> r.body().replace(r.uri().getPath(), "PATH")).distinct()).hasSize(1);
        assertThat(firings()).isZero();
    }

    @Test
    void aReplayIsADuplicateAndANewTimestampIsANewRun() throws Exception {
        long ts = dbNow();
        JsonNode first = body(deliver(ts, "{\"a\": 1}", secret));
        HttpResponse<String> replay = deliver(ts, "{\"a\": 1}", secret);
        assertThat(replay.statusCode()).isEqualTo(200);
        JsonNode duplicate = body(replay);
        assertThat(duplicate.path("duplicate").asBoolean()).isTrue();
        assertThat(duplicate.path("firingId").asLong()).isEqualTo(first.path("firingId").asLong());
        assertThat(duplicate.path("runId").asText()).isEqualTo(first.path("runId").asText());
        assertThat(firings()).isEqualTo(1);
        HttpResponse<String> again = deliver(ts + 1, "{\"a\": 1}", secret);
        assertThat(again.statusCode()).isEqualTo(202);
        assertThat(body(again).path("runId").asText()).isNotEqualTo(first.path("runId").asText());
        assertThat(firings()).isEqualTo(2);
    }

    @Test
    void oneDeliveryIsOneFiringDuringARotationAndThePreviousSecretExpires() throws Exception {
        JsonNode rotation = json(postJson("/triggers/" + id + "/secret", ""));
        String fresh = rotation.path("secret").asText();
        assertThat(rotation.path("secretRevision").asInt()).isEqualTo(2);
        assertThat(rotation.path("previousSecretValidUntil").asText()).isNotEmpty();
        long ts = dbNow();
        String body = "{\"delivery\": 7}";
        HttpResponse<String> oldOnly = deliver(ts, body, secret);
        HttpResponse<String> newOnly = deliver(ts, body, fresh);
        HttpResponse<String> dual = deliver(ts, body, secret, fresh);
        assertThat(oldOnly.statusCode()).isEqualTo(202);
        assertThat(newOnly.statusCode()).isEqualTo(200);
        assertThat(dual.statusCode()).isEqualTo(200);
        long firing = body(oldOnly).path("firingId").asLong();
        assertThat(body(newOnly).path("firingId").asLong()).isEqualTo(firing);
        assertThat(body(dual).path("firingId").asLong()).isEqualTo(firing);

        jdbc.update("UPDATE trigger_def SET previous_secret_until = clock_timestamp() - interval '1 second' "
                + "WHERE id = ?", id);
        assertThat(deliver(dbNow(), "{\"late\": true}", secret).statusCode()).isEqualTo(401);
        // A known delivery is not disclosed to a credential that is no longer valid (review finding).
        HttpResponse<String> expiredReplay = deliver(ts, body, secret);
        assertThat(expiredReplay.statusCode()).isEqualTo(401);
        assertThat(expiredReplay.body()).doesNotContain("firingId").doesNotContain("runId");
        assertThat(deliver(ts, body, fresh).statusCode()).isEqualTo(200);
        assertThat(deliver(dbNow(), "{\"late\": true}", fresh).statusCode()).isEqualTo(202);
    }

    @Test
    void bodiesAreBoundedTypedAndCheckedForNul() throws Exception {
        String large = "{\"x\": \"" + "x".repeat(70_000) + "\"}";
        assertThat(deliver(dbNow(), large, secret).statusCode()).isEqualTo(413);
        String ts = Long.toString(dbNow());
        byte[] bytes = large.getBytes(StandardCharsets.UTF_8);
        HttpRequest chunked = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/hooks/" + id))
                .header("X-Flowyard-Timestamp", ts)
                .header("X-Flowyard-Signature", sign(secret, ts, large))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.fromPublisher(subscriber -> {
                    subscriber.onSubscribe(new Flow.Subscription() {
                        private boolean done;

                        @Override
                        public void request(long n) {
                            if (!done) {
                                done = true;
                                subscriber.onNext(ByteBuffer.wrap(bytes));
                                subscriber.onComplete();
                            }
                        }

                        @Override
                        public void cancel() {
                            done = true;
                        }
                    });
                })).build();
        HttpResponse<String> chunkedResponse;
        try {
            chunkedResponse = client.send(chunked, HttpResponse.BodyHandlers.ofString());
            assertThat(chunkedResponse.statusCode()).isEqualTo(413);
        } catch (java.io.IOException e) {
            // The server may close the connection before the whole body was sent; nothing was accepted either way.
        }
        String text = "plain";
        String tts = Long.toString(dbNow());
        assertThat(send(id, tts, sign(secret, tts, text), text, "text/plain").statusCode()).isEqualTo(415);
        String vendor = "{\"v\": 1}";
        assertThat(send(id, tts, sign(secret, tts, vendor), vendor, "application/vnd.git+json").statusCode())
                .isEqualTo(202);
        String nul = "{\"x\": \"a\\u0000b\"}";
        assertThat(send(id, tts, sign(secret, tts, nul), nul, "application/json").statusCode()).isEqualTo(400);
        String broken = "{\"x\": ";
        assertThat(send(id, tts, sign(secret, tts, broken), broken, "application/json").statusCode()).isEqualTo(400);
        String blank = "   \n";
        assertThat(send(id, tts, sign(secret, tts, blank), blank, "application/json").statusCode()).isEqualTo(400);
        String explicitNull = "null";
        assertThat(send(id, tts, sign(secret, tts, explicitNull), explicitNull, "application/json").statusCode())
                .isEqualTo(202);
        assertThat(send(id, tts, sign(secret, tts, ""), "", null).statusCode()).isEqualTo(202);
        assertThat(firings()).isEqualTo(3);
    }

    @Test
    void aPausedTriggerIsAConflictAndAHeldRowIsBusy() throws Exception {
        assertThat(postJson("/triggers/" + id + "/pause", "").getStatusCode().value()).isEqualTo(200);
        assertThat(deliver(dbNow(), "{}", secret).statusCode()).isEqualTo(409);
        postJson("/triggers/" + id + "/resume", "");
        try (Connection holder = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            holder.createStatement().execute("SELECT 1 FROM trigger_def WHERE id = '" + id + "' FOR UPDATE");
            HttpResponse<String> busy = deliver(dbNow(), "{\"busy\": 1}", secret);
            assertThat(busy.statusCode()).isEqualTo(503);
            assertThat(busy.headers().firstValue("Retry-After")).contains("1");
            holder.rollback();
        }
        assertThat(firings()).isZero();
    }
}
