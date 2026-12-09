package dev.flowyard.api.trigger;

import static org.assertj.core.api.Assertions.assertThat;

import dev.flowyard.api.leader.TestDatabases;
import dev.flowyard.api.leader.TestDatabases.Db;
import dev.flowyard.api.trigger.TriggerMetrics.WebhookResult;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.http.HttpStatus;

/** Webhook secrets at rest, key rotation and history pruning (ADR 0008, tests 16 and 17). */
@Timeout(180)
class TriggerSecretsIT {

    private static final String THIRD_KEY = Base64.getEncoder().encodeToString(
            "a third key, thirty-two bytes!!!".getBytes(StandardCharsets.US_ASCII));

    private Db db;
    private Replica a;

    @BeforeEach
    void setUp() {
        db = TestDatabases.create();
        a = new Replica(db);
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    @Test
    void secretsNeverAppearInReadsOrEvents() throws Exception {
        Map.Entry<UUID, String> hook = a.webhook("hook", a.workflow("wf"), null, null);
        String rotated = (String) a.service.rotate(hook.getKey()).get("secret");
        assertThat(hook.getValue()).startsWith("fys_").hasSize(47);
        String read = a.mapper.writeValueAsString(a.service.get(hook.getKey()))
                + a.mapper.writeValueAsString(a.service.list(null, null));
        assertThat(read).doesNotContain("fys_").doesNotContain(hook.getValue().substring(4))
                .doesNotContain(rotated.substring(4));
        assertThat(a.deliver(hook.getKey(), a.epochNow(), "{}", rotated).getStatusCode())
                .isEqualTo(HttpStatus.ACCEPTED);
        List<String> payloads = db.jdbc().queryForList("SELECT payload FROM event_outbox", String.class);
        assertThat(payloads).isNotEmpty().allSatisfy(p -> assertThat(p).doesNotContain("fys_")
                .doesNotContain(rotated.substring(4)));
    }

    @Test
    void aCiphertextIsBoundToItsTriggerAndRevision() {
        String wf = a.workflow("wf");
        UUID first = a.webhook("first", wf, null, null).getKey();
        UUID second = a.webhook("second", wf, null, null).getKey();
        db.jdbc().update("UPDATE trigger_def SET secret_enc = (SELECT secret_enc FROM trigger_def WHERE id = ?) "
                + "WHERE id = ?", first, second);
        @SuppressWarnings("unchecked")
        Map<String, Object> webhook = (Map<String, Object>) a.service.get(second).get("webhook");
        assertThat(webhook).containsEntry("secretReadable", false);
        byte[] enc = db.jdbc().queryForObject("SELECT secret_enc FROM trigger_def WHERE id = ?", byte[].class, first);
        byte[] keyId = db.jdbc().queryForObject("SELECT secret_key_id FROM trigger_def WHERE id = ?", byte[].class,
                first);
        assertThat(a.secrets.open(first, 1, enc, keyId)).startsWith("fys_");
        assertThat(a.secrets.open(first, 2, enc, keyId)).isNull();
        assertThat(a.secrets.open(second, 1, enc, keyId)).isNull();
    }

    @Test
    void aKeyRotationKeepsWebhooksWorkingAndTheRewrapEmptiesTheStaleCount() {
        Map.Entry<UUID, String> hook = a.webhook("hook", a.workflow("wf"), null, null);
        a.service.rotate(hook.getKey());
        String current = (String) a.service.rotate(hook.getKey()).get("secret");
        Replica rotated = new Replica(db, TriggerProperties.defaults().withSecretKeys(Replica.OTHER_KEY, Replica.KEY));
        assertThat(rotated.deliver(hook.getKey(), a.epochNow(), "{\"n\": 1}", current).getStatusCode())
                .isEqualTo(HttpStatus.ACCEPTED);
        assertThat(rotated.history.staleCiphertexts()).isEqualTo(2); // current and previous
        rotated.history.pass(() -> true);
        assertThat(rotated.history.staleCiphertexts()).isZero();
        assertThat(rotated.metrics.secretsStale()).isZero();
        assertThat(db.jdbc().queryForObject("SELECT secret_revision FROM trigger_def WHERE id = ?", Integer.class,
                hook.getKey())).isEqualTo(3);
        Replica newOnly = new Replica(db, TriggerProperties.defaults().withSecretKeys(Replica.OTHER_KEY, null));
        assertThat(newOnly.deliver(hook.getKey(), a.epochNow(), "{\"n\": 2}", current).getStatusCode())
                .isEqualTo(HttpStatus.ACCEPTED);
    }

    @Test
    void anUnknownKeyIsAKeyMismatchUntilARecoveryRotation() {
        Map.Entry<UUID, String> hook = a.webhook("hook", a.workflow("wf"), null, null);
        Replica lost = new Replica(db, TriggerProperties.defaults().withSecretKeys(THIRD_KEY, null));
        assertThat(lost.deliver(hook.getKey(), a.epochNow(), "{}", hook.getValue()).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(lost.metrics.webhookCount(WebhookResult.KEY_MISMATCH)).isEqualTo(1.0);
        @SuppressWarnings("unchecked")
        Map<String, Object> webhook = (Map<String, Object>) lost.service.get(hook.getKey()).get("webhook");
        assertThat(webhook).containsEntry("secretReadable", false);
        Map<String, Object> recovery = lost.service.rotate(hook.getKey());
        assertThat(recovery).containsEntry("previousSecretValidUntil", null).containsEntry("secretRevision", 2);
        assertThat(lost.deliver(hook.getKey(), a.epochNow(), "{\"n\": 1}", (String) recovery.get("secret"))
                .getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
    }

    // ---- Review findings ----

    /** A new term exports "unknown" until it has counted, never a stale 0 while old-key ciphertexts exist. */
    @Test
    void theStaleSecretGaugeIsUnknownUntilTheTermHasCounted() {
        Map.Entry<UUID, String> hook = a.webhook("hook", a.workflow("wf"), null, null);
        Replica rotated = new Replica(db, TriggerProperties.defaults().withSecretKeys(Replica.OTHER_KEY, Replica.KEY));
        io.micrometer.core.instrument.simple.SimpleMeterRegistry registry =
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        TriggerMetrics metrics = new TriggerMetrics(registry);
        TriggerHistoryLoop history = new TriggerHistoryLoop(rotated.db.client(), rotated.triggers, rotated.secrets,
                rotated.properties, metrics, new org.springframework.jdbc.datasource.DataSourceTransactionManager(
                        db.dataSource()));
        metrics.secretsStale(0); // a value left from an earlier term
        history.termStarted(dev.flowyard.api.leader.Fixtures.term(1));
        double scraped = registry.get("flowyard.trigger.secrets.stale").gauge().value();
        assertThat(scraped).as("before the term's first count").isNaN();
        // The pass counts before pruning: with no progress allowed after the first check, the gauge is already set.
        java.util.concurrent.atomic.AtomicInteger checks = new java.util.concurrent.atomic.AtomicInteger();
        history.pass(() -> checks.incrementAndGet() == 1);
        assertThat(registry.get("flowyard.trigger.secrets.stale").gauge().value()).isEqualTo(1.0);
        history.pass(() -> true);
        assertThat(registry.get("flowyard.trigger.secrets.stale").gauge().value()).isZero();
        assertThat(hook.getValue()).startsWith("fys_");
    }

    /** An unreadable current secret is a key mismatch, also when the previous one still decrypts. */
    @Test
    void anUnreadableCurrentSecretRefusesThePreviousOneToo() {
        Map.Entry<UUID, String> hook = a.webhook("hook", a.workflow("wf"), null, null);
        a.service.rotate(hook.getKey());
        db.jdbc().update("UPDATE trigger_def SET secret_key_id = '\\x0102030405060708'::bytea WHERE id = ?",
                hook.getKey());
        Replica fresh = new Replica(db);
        assertThat(fresh.deliver(hook.getKey(), a.epochNow(), "{}", hook.getValue()).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(fresh.metrics.webhookCount(WebhookResult.KEY_MISMATCH)).isEqualTo(1.0);
        assertThat(fresh.firings(hook.getKey())).isEmpty();
        // Also under the lock, past a cache that would accept it.
        TriggerFiring.Delivery delivery = new TriggerFiring.Delivery(Long.toString(a.epochNow()),
                List.of(java.util.HexFormat.of().parseHex(Replica.sign(hook.getValue(),
                        Long.toString(a.epochNow()), "{}").substring(3))), "{}".getBytes(StandardCharsets.UTF_8),
                fresh.json.tree("{}"), TriggerFiring.Delivery.dedupeKey(Long.toString(a.epochNow()),
                        "{}".getBytes(StandardCharsets.UTF_8)));
        assertThat(fresh.firing.webhook(hook.getKey(), delivery).status())
                .isEqualTo(TriggerFiring.WebhookStatus.KEY_MISMATCH);
    }

    // ---- Test 17 ----

    @Test
    void pruningNeverDeletesAReceiptInsideTheProtectedWindow() {
        TriggerProperties d = Replica.webhookProperties(Replica.KEY, null, Duration.ofMinutes(5));
        TriggerProperties small = new TriggerProperties(d.enabled(), d.pollInterval(), d.misfireThreshold(),
                d.minCronInterval(), d.firingStatementTimeout(), d.firingIdleTimeout(), d.firingLockTimeout(),
                d.maxTriggers(), Duration.ofMinutes(30), 10, d.historyCleanupInterval(), d.secretKey(), null,
                d.webhook());
        Replica r = new Replica(db, small);
        Map.Entry<UUID, String> hook = r.webhook("busy", r.workflow("wf"), null, 600);
        UUID id = hook.getKey();
        long ts = r.epochNow();
        Map<String, Object> first = Replica.body(r.deliver(id, ts, "{\"first\": true}", hook.getValue()));
        assertThat(first).containsEntry("outcome", "STARTED");
        db.jdbc().update("""
                INSERT INTO trigger_firing (trigger_id, source, dedupe_key, outcome, reason)
                SELECT ?, 'WEBHOOK', sha256(convert_to('delivery ' || g, 'UTF8')), 'FAILED', 'test'
                FROM generate_series(1, 599) g""", id);
        long runs = r.runs();
        assertThat(r.history.prune(() -> true)).isZero();
        Map<String, Object> replay = Replica.body(r.deliver(id, ts, "{\"first\": true}", hook.getValue()));
        assertThat(replay).containsEntry("duplicate", true).containsEntry("firingId", first.get("firingId"));
        assertThat(r.deliver(id, ts, "{\"one\": \"more\"}", hook.getValue()).getStatusCode())
                .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);

        db.jdbc().update("UPDATE trigger_firing SET fired_at = fired_at - interval '12 minutes'");
        assertThat(r.history.prune(() -> true)).isEqualTo(590);
        assertThat(r.firings(id)).hasSize(10);
        db.jdbc().update("UPDATE trigger_firing SET fired_at = fired_at - interval '1 day'");
        assertThat(r.history.prune(() -> true)).isEqualTo(10);
        assertThat(r.firings(id)).isEmpty();
        assertThat(r.runs()).isEqualTo(runs);
    }
}
