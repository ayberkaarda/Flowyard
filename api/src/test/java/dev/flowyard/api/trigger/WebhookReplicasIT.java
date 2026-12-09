package dev.flowyard.api.trigger;

import static org.assertj.core.api.Assertions.assertThat;

import dev.flowyard.api.leader.TestDatabases;
import dev.flowyard.api.leader.TestDatabases.Db;
import dev.flowyard.api.trigger.TriggerFiring.Hooks;
import dev.flowyard.api.trigger.TriggerMetrics.WebhookResult;
import jakarta.servlet.ServletInputStream;
import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.DelegatingServletInputStream;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * Webhook acceptance decided under the row lock, across two replicas on one database (ADR 0008, tests 12 and 13).
 */
@Timeout(180)
class WebhookReplicasIT {

    private Db db;
    private Replica a;
    private Replica b;

    @BeforeEach
    void setUp() {
        db = TestDatabases.create();
        a = new Replica(db);
        b = new Replica(db);
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    // ---- Test 12 ----

    @Test
    void aRequestVerifiedBeforeTwoRotationsIsRefusedUnderTheLock() throws Exception {
        Map.Entry<UUID, String> hook = a.webhook("hook", a.workflow("wf"), null, null);
        UUID id = hook.getKey();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch rotated = new CountDownLatch(1);
        a.firing.setHooks(new Hooks() {
            @Override
            public void beforeLock(UUID triggerId, String source) {
                entered.countDown();
                try {
                    rotated.await(20, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        long ts = a.epochNow();
        CompletableFuture<ResponseEntity<Object>> request = CompletableFuture.supplyAsync(
                () -> a.deliver(id, ts, "{\"n\": 1}", hook.getValue()));
        assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
        b.service.rotate(id);
        b.service.rotate(id);
        rotated.countDown();
        assertThat(request.get(20, TimeUnit.SECONDS).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(a.firings(id)).isEmpty();
    }

    @Test
    void aRequestThatWaitsPastItsTimestampWindowIsStale() {
        TriggerProperties shortWindow = Replica.webhookProperties(Replica.KEY, null, Duration.ofSeconds(2));
        Replica c = new Replica(db, shortWindow);
        Map.Entry<UUID, String> hook = c.webhook("hook", c.workflow("wf"), null, null);
        c.firing.setHooks(new Hooks() {
            @Override
            public void beforeLock(UUID triggerId, String source) {
                TriggerScheduleIT.sleep(3_500);
            }
        });
        ResponseEntity<Object> response = c.deliver(hook.getKey(), c.epochNow(), "{}", hook.getValue());
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(c.metrics.webhookCount(WebhookResult.STALE)).isEqualTo(1.0);
        assertThat(c.firings(hook.getKey())).isEmpty();
    }

    @Test
    void aSecretIssuedASecondEarlierOnTheOtherReplicaIsAccepted() {
        Map.Entry<UUID, String> hook = a.webhook("hook", a.workflow("wf"), null, null);
        UUID id = hook.getKey();
        assertThat(a.deliver(id, a.epochNow(), "{\"n\": 1}", hook.getValue()).getStatusCode())
                .isEqualTo(HttpStatus.ACCEPTED);
        String fresh = (String) b.service.rotate(id).get("secret");
        TriggerScheduleIT.sleep(1_100);
        // a's cache still holds the old revision (ttl 5 s); the mismatch reloads it once.
        assertThat(a.deliver(id, a.epochNow(), "{\"n\": 2}", fresh).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(a.firings(id)).hasSize(2);
    }

    // ---- Test 13 ----

    @Test
    void theRateLimitIsClusterWideAndIgnoresManualFirings() {
        Map.Entry<UUID, String> hook = a.webhook("limited", a.workflow("wf"), null, 5);
        UUID id = hook.getKey();
        for (int i = 0; i < 3; i++) {
            b.service.fire(id, null);
        }
        long ts = a.epochNow();
        List<CompletableFuture<ResponseEntity<Object>>> requests = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            Replica replica = i % 2 == 0 ? a : b;
            String body = "{\"n\": " + i + "}";
            requests.add(CompletableFuture.supplyAsync(() -> replica.deliver(id, ts, body, hook.getValue())));
        }
        List<ResponseEntity<Object>> responses = requests.stream().map(CompletableFuture::join).toList();
        assertThat(responses).filteredOn(r -> r.getStatusCode() == HttpStatus.ACCEPTED).hasSize(5);
        List<ResponseEntity<Object>> limited = responses.stream()
                .filter(r -> r.getStatusCode() == HttpStatus.TOO_MANY_REQUESTS).toList();
        assertThat(limited).hasSize(15);
        assertThat(limited).allSatisfy(r -> assertThat(Integer.parseInt(r.getHeaders().getFirst("Retry-After")))
                .isBetween(1, 60));
        assertThat(db.jdbc().queryForObject("SELECT count(*) FROM trigger_firing WHERE trigger_id = ? "
                + "AND source = 'WEBHOOK'", Long.class, id)).isEqualTo(5L);
    }

    @Test
    void thePreBodyThrottleAnswersWithoutAStatementOrAByteOfTheBody() throws Exception {
        AtomicLong statements = new AtomicLong();
        TriggerProperties d = Replica.webhookProperties(Replica.KEY, null, Duration.ofMinutes(5));
        TriggerProperties throttled = new TriggerProperties(d.enabled(), d.pollInterval(), d.misfireThreshold(),
                d.minCronInterval(), d.firingStatementTimeout(), d.firingIdleTimeout(), d.firingLockTimeout(),
                d.maxTriggers(), d.historyRetention(), d.historyMaxPerTrigger(), d.historyCleanupInterval(),
                d.secretKey(), null, new TriggerProperties.Webhook(65536, Duration.ofMinutes(5), 60, 1, 200,
                        Duration.ofHours(24), Duration.ofSeconds(5)));
        Replica c = new Replica(db, throttled, Replica.limits(), counting(db.dataSource(), statements));
        UUID id = UUID.randomUUID();
        long before = statements.get();
        int throttledCount = 0;
        for (int i = 0; i < 6; i++) {
            CountingRequest request = new CountingRequest(id, new byte[] {'{', '}'});
            MockHttpServletResponse response = new MockHttpServletResponse();
            c.ingress.doFilter(request, response, new MockFilterChain());
            if (response.getStatus() == 429) {
                throttledCount++;
                assertThat(request.read).as("body bytes read by a throttled request").isZero();
                assertThat(response.getHeader("Retry-After")).isEqualTo("1");
            }
        }
        assertThat(throttledCount).isEqualTo(4); // burst of 2 at 1 per second
        assertThat(statements.get()).isEqualTo(before);
    }

    // ---- Review findings ----

    /** A secret rotated on the other replica a moment ago is accepted at once (one reload on the mismatch). */
    @Test
    void aSecretRotatedJustNowOnTheOtherReplicaIsAccepted() {
        Map.Entry<UUID, String> hook = a.webhook("hook", a.workflow("wf"), null, null);
        UUID id = hook.getKey();
        assertThat(a.deliver(id, a.epochNow(), "{\"n\": 1}", hook.getValue()).getStatusCode())
                .isEqualTo(HttpStatus.ACCEPTED);
        String fresh = (String) b.service.rotate(id).get("secret");
        assertThat(a.deliver(id, a.epochNow(), "{\"n\": 2}", fresh).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
    }

    /** A request that waits for the lock past its window is judged by the clock after the lock, not before it. */
    @Test
    void freshnessIsDecidedAfterWaitingForTheRowLock() throws Exception {
        Replica c = new Replica(db, Replica.webhookProperties(Replica.KEY, null, Duration.ofSeconds(3)));
        Map.Entry<UUID, String> hook = c.webhook("hook", c.workflow("wf"), null, null);
        UUID id = hook.getKey();
        long ts = c.epochNow() - 2;
        try (Connection holder = db.dataSource().getConnection()) {
            holder.setAutoCommit(false);
            holder.createStatement().execute("SELECT 1 FROM trigger_def WHERE id = '" + id + "' FOR UPDATE");
            CompletableFuture<ResponseEntity<Object>> request = CompletableFuture.supplyAsync(
                    () -> c.deliver(id, ts, "{}", hook.getValue()));
            TestDatabases.await("the request to wait for the row lock", Duration.ofSeconds(5), () -> db.jdbc()
                    .queryForObject("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' "
                            + "AND datname = current_database()", Long.class) == 1);
            Thread.sleep(1_600);
            holder.rollback();
            assertThat(request.get(10, TimeUnit.SECONDS).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        }
        assertThat(c.metrics.webhookCount(WebhookResult.STALE)).isEqualTo(1.0);
        assertThat(c.firings(id)).isEmpty();
    }

    /** NUL checks are linear: a long field name is not copied once per descendant (signed body within 64 KiB). */
    @Test
    void aBodyWithALongFieldNameAndManyChildrenIsCheckedCheaply() {
        Map.Entry<UUID, String> hook = a.webhook("hook", a.workflow("wf"), null, 600);
        StringBuilder body = new StringBuilder("{\"").append("k".repeat(30_000)).append("\": {");
        for (int i = 0; body.length() < 64_000; i++) {
            body.append(i == 0 ? "" : ",").append("\"a").append(i).append("\":0");
        }
        String json = body.append("}}").toString();
        assertThat(json.length()).isLessThanOrEqualTo(65_536);
        com.sun.management.ThreadMXBean threads =
                (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        long before = threads.getCurrentThreadAllocatedBytes();
        assertThat(dev.flowyard.api.web.NulCharacters.contains(a.json.tree(json))).isFalse();
        assertThat(dev.flowyard.api.web.NulCharacters.find(a.json.tree(json), "body")).isEmpty();
        long checked = threads.getCurrentThreadAllocatedBytes() - before;
        assertThat(checked).as("bytes allocated by the NUL checks").isLessThan(20_000_000L);
        assertThat(a.deliver(hook.getKey(), a.epochNow(), json, hook.getValue()).getStatusCode())
                .isEqualTo(HttpStatus.ACCEPTED);
        assertThat(dev.flowyard.api.web.NulCharacters.find(a.json.tree("{\"x\": [1, {\"y\": \"a\\u0000\"}]}"), "params"))
                .containsExactly("params.x[1].y");
        assertThat(dev.flowyard.api.web.NulCharacters.find(a.json.tree("{\"x\": {\"a\\u0000\": 1}}"), ""))
                .containsExactly("x");
    }

    /** A chunked webhook request whose body stream counts the bytes read. */
    static final class CountingRequest extends MockHttpServletRequest {

        long read;
        private final InputStream body;

        CountingRequest(UUID id, byte[] body) {
            super("POST", "/hooks/" + id);
            this.body = new ByteArrayInputStream(body);
            addHeader("X-Flowyard-Timestamp", Long.toString(System.currentTimeMillis() / 1000));
            addHeader("X-Flowyard-Signature", "v1=" + "0".repeat(64));
            setContentType("application/json");
        }

        CountingRequest(UUID id, InputStream body) {
            super("POST", "/hooks/" + id);
            this.body = body;
            addHeader("X-Flowyard-Timestamp", Long.toString(System.currentTimeMillis() / 1000));
            addHeader("X-Flowyard-Signature", "v1=" + "0".repeat(64));
            setContentType("application/json");
        }

        @Override
        public long getContentLengthLong() {
            return -1;
        }

        @Override
        public int getContentLength() {
            return -1;
        }

        @Override
        public ServletInputStream getInputStream() {
            return new DelegatingServletInputStream(new FilterInputStream(body) {
                @Override
                public int read() throws IOException {
                    int b = super.read();
                    if (b >= 0) {
                        read++;
                    }
                    return b;
                }

                @Override
                public int read(byte[] buffer, int off, int len) throws IOException {
                    int n = super.read(buffer, off, len);
                    if (n > 0) {
                        read += n;
                    }
                    return n;
                }
            });
        }
    }

    /** A data source that counts the statements prepared or created on its connections. */
    static DataSource counting(DataSource target, AtomicLong statements) {
        return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class},
                (proxy, method, args) -> {
                    Object result = invoke(target, method, args);
                    if (result instanceof Connection connection) {
                        return Proxy.newProxyInstance(Connection.class.getClassLoader(),
                                new Class<?>[] {Connection.class}, (p, m, a) -> {
                                    if (m.getName().startsWith("prepare") || m.getName().equals("createStatement")) {
                                        statements.incrementAndGet();
                                    }
                                    return invoke(connection, m, a);
                                });
                    }
                    return result;
                });
    }

    private static Object invoke(Object target, java.lang.reflect.Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }
}
