package dev.flowyard.worker.exec;

import static org.assertj.core.api.Assertions.assertThat;

import dev.flowyard.common.execution.ExecutionSql;
import dev.flowyard.worker.handler.HandlerRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The fair claim of ADR 0010 against real rows: the order it produces (tests 1 to 4, 11, 12 of the ADR's test plan),
 * its limit under every plan (6), work conservation and the loop's backstop (7), and that the scheduling keys stay
 * with a task through fan-out, release and retry (13).
 */
class FairClaimIT extends ExecutionIT {

    private static final Duration LEASE_30S = Duration.ofSeconds(30);
    private final TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(DATA_SOURCE));
    private final List<UUID> defs = new ArrayList<>();

    @BeforeEach
    void cleanSlate() {
        jdbc.update("UPDATE task_instance SET state = 'CANCELLED' WHERE state IN ('PENDING', 'READY', 'RUNNING')");
        jdbc.update("DELETE FROM scheduling_tenant");
    }

    @AfterEach
    void dropWeights() {
        jdbc.update("DELETE FROM scheduling_tenant");
    }

    // ---- fixtures ----

    /** A RUNNING run of tenant {@code tenant} (its definition named after a fresh id). */
    UUID run(String tenant, int priority) {
        UUID defId = UUID.randomUUID();
        jdbc.update("INSERT INTO workflow_def (id, name, version, definition) VALUES (?, ?, 1, '{}'::jsonb)",
                defId, "fair-" + defId);
        defs.add(defId);
        UUID runId = UUID.randomUUID();
        jdbc.update("INSERT INTO run (id, workflow_def_id, state, tenant, priority) VALUES (?, ?, 'RUNNING', ?, ?)",
                runId, defId, tenant, (short) priority);
        return runId;
    }

    /** {@code count} READY rows of one lane; the g-th is available {@code ageMillis - g} ms ago. */
    void ready(UUID runId, String tenant, int priority, int count, long ageMillis) {
        jdbc.update("""
                INSERT INTO task_instance (run_id, task_key, handler, state, tenant, priority, available_at,
                                           max_attempts)
                SELECT ?, 'k-' || gen_random_uuid(), 'echo', 'READY', ?, ?,
                       now() - (? - g) * interval '1 millisecond', 3
                FROM generate_series(1, ?) g""", runId, tenant, (short) priority, ageMillis, count);
    }

    /** {@code count} RUNNING rows of a tenant (slots it already holds). */
    void running(UUID runId, String tenant, int count) {
        jdbc.update("""
                INSERT INTO task_instance (run_id, task_key, handler, state, tenant, priority, worker_id,
                                           lease_token, lease_until, attempt)
                SELECT ?, 'r-' || gen_random_uuid(), 'echo', 'RUNNING', ?, 5, 'someone', gen_random_uuid(),
                       now() + interval '1 hour', 1
                FROM generate_series(1, ?) g""", runId, tenant, count);
    }

    void weight(String tenant, int weight) {
        jdbc.update("INSERT INTO scheduling_tenant (tenant, weight) VALUES (?, ?) "
                + "ON CONFLICT (tenant) DO UPDATE SET weight = EXCLUDED.weight", tenant, weight);
    }

    List<ClaimedTask> fair(String worker, int limit) {
        return store.claimFair(worker, limit, LEASE_30S, ClaimLoop.DEFAULT_CLAIM_SLACK,
                ClaimLoop.DEFAULT_CLAIM_MAX_TENANTS, "").tasks();
    }

    static Map<String, Long> byTenant(List<ClaimedTask> claimed) {
        return claimed.stream().collect(Collectors.groupingBy(ClaimedTask::tenant, TreeMap::new,
                Collectors.counting()));
    }

    /** The function the worker calls (V16) holds exactly ExecutionSql.CLAIM_FAIR, with a generic plan. */
    @Test
    void theClaimFunctionIsTheFairClaimStatement() {
        String body = jdbc.queryForObject("SELECT prosrc FROM pg_proc WHERE proname = 'flowyard_claim_fair'",
                String.class);
        String expected = ExecutionSql.CLAIM_FAIR;
        for (String[] p : new String[][] {{":workerId", "p_worker_id"}, {":leaseMillis", "p_lease_millis"},
                {":limit", "p_limit"}, {":slack", "p_slack"}, {":maxTenants", "p_max_tenants"},
                {":startKey", "p_start_key"}}) {
            expected = expected.replace(p[0], p[1]);
        }
        assertThat(body.replaceAll("\\s+", " ")).contains(expected.replaceAll("\\s+", " "));
        // A generic plan without sorts (see theClaimPlansDoNotReadTheReadySetUnderStaleStatistics), and the tables
        // resolved in the migration's schema whatever the caller's search_path.
        String schema = jdbc.queryForObject("SELECT current_schema()", String.class);
        for (String function : List.of("flowyard_claim_fair", "flowyard_claim_lane")) {
            assertThat(jdbc.queryForList("SELECT unnest(proconfig) FROM pg_proc WHERE proname = ?", String.class,
                    function)).as(function).containsExactlyInAnyOrder("plan_cache_mode=force_generic_plan",
                            "enable_sort=off", "jit=off", "search_path=" + schema + ", pg_temp");
        }
        String lane = jdbc.queryForObject("SELECT prosrc FROM pg_proc WHERE proname = 'flowyard_claim_lane'",
                String.class);
        String expectedLane = ExecutionSql.CLAIM_LANE.replace(":workerId", "p_worker_id")
                .replace(":leaseMillis", "p_lease_millis").replace(":limit", "p_limit").replace(":tenant", "p_tenant")
                .replace(":priority", "p_priority");
        assertThat(lane.replaceAll("\\s+", " ")).contains(expectedLane.replaceAll("\\s+", " "));
    }

    /**
     * Statistics taken while nothing was READY (every row SUCCEEDED) make the planner estimate the READY set at one
     * row; with a plain generic plan the lane probes then read every READY row through
     * {@code ix_task_instance_active_state} and sort them, and a state equality next to the ranked ids read them the
     * same way, on every claim (gate "Throughput", single tenant). The functions plan without sorts and lock and
     * update the ranked ids through the primary key; checked here with the functions' own settings, read from
     * {@code pg_proc}. (With the earlier forms, a state equality and a join to the ranked ids, both statements read
     * the READY set through that index here.)
     */
    @Test
    void theClaimPlansDoNotReadTheReadySetUnderStaleStatistics() throws Exception {
        UUID done = run("stale", 5);
        jdbc.update("""
                INSERT INTO task_instance (run_id, task_key, handler, state, tenant, priority, available_at)
                SELECT ?, 'done-' || g, 'echo', 'SUCCEEDED', 'stale', 5, now() FROM generate_series(1, 4000) g""",
                done);
        jdbc.execute("ANALYZE task_instance");
        ready(run("stale", 5), "stale", 5, 3000, 60_000);
        // The whole statements, locking and update included (rolled back).
        String selection = ExecutionSql.CLAIM_FAIR.replace(":workerId", "$1").replace(":leaseMillis", "$6")
                .replace(":limit", "$2").replace(":slack", "$3").replace(":maxTenants", "$4")
                .replace(":startKey", "$5");
        String laneClaim = ExecutionSql.CLAIM_LANE.replace(":workerId", "$1").replace(":leaseMillis", "$2")
                .replace(":limit", "$3").replace(":tenant", "$4").replace(":priority", "$5");
        List<String> settings = jdbc.queryForList(
                "SELECT unnest(proconfig) FROM pg_proc WHERE proname = 'flowyard_claim_fair'", String.class);
        assertThat(jdbc.queryForList("SELECT unnest(proconfig) FROM pg_proc WHERE proname = 'flowyard_claim_lane'",
                String.class)).containsExactlyInAnyOrderElementsOf(settings);

        // The statistics are stale: they know no READY row.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_stats WHERE tablename = 'task_instance' "
                + "AND attname = 'state' AND 'READY' = ANY (most_common_vals::text::text[])", Integer.class)).isZero();

        String fair = explain(settings, "fs(text, int, int, int, text, bigint)", selection,
                "'w', 2, 16, 32, 'stale', 30000");
        // ix_task_instance_active_state may serve the running counts (state = 'RUNNING', a one-time filter skips them
        // with one tenant) depending on cost ties with ix_task_instance_lease; it must never read the READY set.
        assertThat(readyScansOfActiveState(fair)).as("READY rows read through ix_task_instance_active_state").isZero();
        assertThat(fair).contains("ix_task_instance_ready_fair");
        assertThat(sharedHits(fair)).as("buffers of one fair claim over 3,000 READY rows").isLessThan(300);
        String lane = explain(settings, "ln(text, bigint, int, text, smallint)", laneClaim,
                "'w', 30000, 2, 'stale', 5");
        assertThat(readyScansOfActiveState(lane)).as("READY rows read through ix_task_instance_active_state").isZero();
        assertThat(lane).contains("ix_task_instance_ready_fair");
        assertThat(sharedHits(lane)).as("buffers of one lane claim over 3,000 READY rows").isLessThan(300);
    }

    /** EXPLAIN (ANALYZE, BUFFERS) of a prepared statement under the given settings, in a rolled-back transaction. */
    private String explain(List<String> settings, String signature, String sql, String args) throws Exception {
        try (Connection c = DATA_SOURCE.getConnection()) {
            c.setAutoCommit(false);
            try (Statement s = c.createStatement()) {
                for (String setting : settings) {
                    int eq = setting.indexOf('=');
                    s.execute("SELECT set_config('" + setting.substring(0, eq) + "', '"
                            + setting.substring(eq + 1).replace("'", "''") + "', true)");
                }
                String name = signature.substring(0, signature.indexOf('('));
                s.execute("PREPARE " + signature + " AS " + sql);
                try (ResultSet rs = s.executeQuery("EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) EXECUTE " + name + "("
                        + args + ")")) {
                    rs.next();
                    return rs.getString(1);
                } finally {
                    s.execute("DEALLOCATE " + name);
                }
            } finally {
                c.rollback();
            }
        }
    }

    /** Nodes reading ix_task_instance_active_state for anything but the RUNNING rows. */
    private static int readyScansOfActiveState(String planJson) {
        try {
            return (int) new com.fasterxml.jackson.databind.ObjectMapper().readTree(planJson).findParents("Index Name")
                    .stream()
                    .filter(n -> "ix_task_instance_active_state".equals(n.path("Index Name").asText()))
                    .filter(n -> !n.path("Index Cond").asText().contains("'RUNNING'"))
                    .count();
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Shared buffer hits and reads of the whole plan (its top node). */
    private static long sharedHits(String planJson) {
        java.util.regex.Matcher hit = java.util.regex.Pattern.compile("\"Shared Hit Blocks\": (\\d+)")
                .matcher(planJson);
        java.util.regex.Matcher read = java.util.regex.Pattern.compile("\"Shared Read Blocks\": (\\d+)")
                .matcher(planJson);
        return (hit.find() ? Long.parseLong(hit.group(1)) : 0) + (read.find() ? Long.parseLong(read.group(1)) : 0);
    }

    /** The one-lane claim of plain mode takes that lane's oldest rows and nothing else. */
    @Test
    void theLaneClaimTakesOnlyItsLaneOldestFirst() {
        UUID runId = run("lane", 5);
        ready(runId, "lane", 5, 5, 5_000);
        ready(runId, "lane", 9, 2, 60_000);
        UUID other = run("lane-other", 5);
        ready(other, "lane-other", 5, 3, 90_000);
        List<ClaimedTask> claimed = store.claimLane("ln", 3, LEASE_30S, "lane", 5);
        assertThat(claimed).hasSize(3);
        assertThat(jdbc.queryForList("SELECT tenant || ':' || priority FROM task_instance WHERE worker_id = 'ln'",
                String.class)).containsOnly("lane:5");
        // The three oldest of the lane.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM task_instance WHERE tenant = 'lane' AND priority = 5 "
                + "AND state = 'READY' AND available_at < (SELECT min(available_at) FROM task_instance "
                + "WHERE worker_id = 'ln')", Long.class)).isZero();
        assertThat(store.claimLane("ln", 5, LEASE_30S, "lane", 5)).hasSize(2);
        assertThat(store.claimLane("ln", 5, LEASE_30S, "lane", 5)).isEmpty();
    }

    // ---- 1. FIFO equivalence ----

    @Test
    void oneTenantOnePriorityTakesTheSameRowsAsThePlainClaim() {
        Random random = new Random(7);
        List<UUID> runs = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            runs.add(run("solo", 5));
        }
        // Rows sharing an available_at (a run's roots), random ages, and delayed rows that neither claim may take.
        for (int i = 0; i < 400; i++) {
            UUID runId = runs.get(random.nextInt(runs.size()));
            int age = random.nextInt(50) * 10;
            jdbc.update("INSERT INTO task_instance (run_id, task_key, handler, state, tenant, priority, available_at) "
                    + "VALUES (?, ?, 'echo', 'READY', 'solo', 5, date_trunc('second', now()) - ? * interval '1 ms')",
                    runId, "k-" + i, age);
        }
        jdbc.update("INSERT INTO task_instance (run_id, task_key, handler, state, tenant, priority, available_at) "
                + "SELECT ?, 'd-' || g, 'echo', 'READY', 'solo', 5, now() + interval '1 hour' "
                + "FROM generate_series(1, 30) g", runs.get(0));
        List<Integer> limits = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            limits.add(1 + random.nextInt(16));
        }

        List<List<ClaimedTask>> plain = claimAll(limits, false);
        resetClaimed(runs);
        List<List<ClaimedTask>> fairClaims = claimAll(limits, true);

        assertThat(fairClaims).hasSameSizeAs(plain);
        Map<Timestamp, Set<UUID>> plainGroups = new HashMap<>();
        Map<Timestamp, Set<UUID>> fairGroups = new HashMap<>();
        for (int i = 0; i < plain.size(); i++) {
            assertThat(availableAts(fairClaims.get(i))).as("claim %d", i).isEqualTo(availableAts(plain.get(i)));
            group(plain.get(i), plainGroups);
            group(fairClaims.get(i), fairGroups);
        }
        assertThat(fairGroups).isEqualTo(plainGroups);
        assertThat(fairClaims.stream().flatMap(List::stream)).noneMatch(ClaimedTask::fromTail)
                .allMatch(t -> "solo".equals(t.tenant()) && t.priority() == 5);
    }

    private List<List<ClaimedTask>> claimAll(List<Integer> limits, boolean fairPolicy) {
        List<List<ClaimedTask>> out = new ArrayList<>();
        for (int limit : limits) {
            List<ClaimedTask> claimed = fairPolicy ? fair("eq", limit) : store.claim("eq", limit, LEASE_30S);
            assertThat(claimed.size()).isLessThanOrEqualTo(limit);
            out.add(claimed);
            if (claimed.isEmpty()) {
                break;
            }
        }
        return out;
    }

    private void resetClaimed(List<UUID> runs) {
        for (UUID runId : runs) {
            jdbc.update("UPDATE task_instance SET state = 'READY', worker_id = NULL, lease_token = NULL, "
                    + "lease_until = NULL, attempt = 0 WHERE run_id = ? AND state = 'RUNNING'", runId);
        }
    }

    private List<Timestamp> availableAts(List<ClaimedTask> claimed) {
        List<Timestamp> out = new ArrayList<>();
        for (ClaimedTask t : claimed) {
            out.add(jdbc.queryForObject("SELECT available_at FROM task_instance WHERE id = ?", Timestamp.class,
                    t.id()));
        }
        out.sort(Comparator.naturalOrder());
        return out;
    }

    private void group(List<ClaimedTask> claimed, Map<Timestamp, Set<UUID>> groups) {
        for (ClaimedTask t : claimed) {
            Timestamp at = jdbc.queryForObject("SELECT available_at FROM task_instance WHERE id = ?", Timestamp.class,
                    t.id());
            groups.computeIfAbsent(at, k -> new HashSet<>()).add(t.id());
        }
    }

    // ---- 2. Water-filling ----

    @Test
    void oneBatchFollowsSequentialWaterFillingIncludingTiesAndShortTenants() {
        // tenant -> {running, weight, available rows, age of the oldest row in ms}
        Map<String, int[]> fixture = new LinkedHashMap<>();
        fixture.put("wa", new int[] {4, 2, 40, 9_000});
        fixture.put("wb", new int[] {1, 1, 40, 8_000});
        fixture.put("wc", new int[] {0, 1, 2, 7_000});   // fewer rows than its quota
        fixture.put("wd", new int[] {2, 3, 40, 6_000});
        fixture.put("we", new int[] {1, 1, 40, 5_000});  // ties with wb on every rank
        fixture.put("wf", new int[] {9, 1, 40, 4_000});
        Map<String, Integer> spread = new HashMap<>();
        Map<String, Long> head = new HashMap<>();
        for (Map.Entry<String, int[]> e : fixture.entrySet()) {
            String tenant = e.getKey();
            int[] f = e.getValue();
            UUID runId = run(tenant, 5);
            running(runId, tenant, f[0]);
            if (f[1] != 1) {
                weight(tenant, f[1]);
            }
            ready(runId, tenant, 5, f[2], f[3]);
            spread.put(tenant, jdbc.queryForObject("SELECT hashtext(? || ?)", Integer.class, "filler", tenant));
            head.put(tenant, (long) f[3]);
        }
        int limit = 16;

        // Sequential water-filling over the rows that exist: each slot to the lowest (running + n) / weight, then the
        // worker hash, then the older head.
        Map<String, Integer> taken = new HashMap<>();
        Map<String, Long> expected = new TreeMap<>();
        for (int slot = 0; slot < limit; slot++) {
            String best = null;
            for (Map.Entry<String, int[]> e : fixture.entrySet()) {
                String t = e.getKey();
                int n = taken.getOrDefault(t, 0);
                if (n >= e.getValue()[2]) {
                    continue;
                }
                if (best == null || compare(t, best, fixture, taken, spread, head) < 0) {
                    best = t;
                }
            }
            taken.merge(best, 1, Integer::sum);
            expected.merge(best, 1L, Long::sum);
        }

        List<ClaimedTask> claimed = fair("filler", limit);
        assertThat(claimed).hasSize(limit);
        assertThat(byTenant(claimed)).isEqualTo(expected);
        assertThat(claimed).noneMatch(ClaimedTask::fromTail);
    }

    private static int compare(String a, String b, Map<String, int[]> fixture, Map<String, Integer> taken,
            Map<String, Integer> spread, Map<String, Long> head) {
        double ra = (fixture.get(a)[0] + taken.getOrDefault(a, 0) + 1) / (double) fixture.get(a)[1];
        double rb = (fixture.get(b)[0] + taken.getOrDefault(b, 0) + 1) / (double) fixture.get(b)[1];
        if (ra != rb) {
            return Double.compare(ra, rb);
        }
        if (!spread.get(a).equals(spread.get(b))) {
            return Integer.compare(spread.get(a), spread.get(b));
        }
        return Long.compare(head.get(b), head.get(a)); // the older head (larger age) first
    }

    // ---- 3. Priority ----

    @Test
    void priorityOrdersATenantsOwnWorkButNotAnotherTenants() {
        UUID own = run("prio", 5);
        ready(own, "prio", 5, 10, 60_000);
        ready(own, "prio", 9, 3, 1_000);
        List<ClaimedTask> first = fair("p", 3);
        assertThat(first).hasSize(3).allMatch(t -> t.priority() == 9);
        assertThat(fair("p", 2)).hasSize(2).allMatch(t -> t.priority() == 5);
        cleanSlate();

        UUID high = run("high", 9);
        UUID low = run("low", 0);
        ready(high, "high", 9, 20, 1_000);
        ready(low, "low", 0, 20, 1_000);
        assertThat(byTenant(fair("p", 8))).containsEntry("high", 4L).containsEntry("low", 4L);
    }

    // ---- 4. Availability ----

    @Test
    void delayedLanesAreNotOpenAndAreClaimedOnceDue() {
        UUID later = run("later", 5);
        UUID now = run("now", 5);
        jdbc.update("INSERT INTO task_instance (run_id, task_key, handler, state, tenant, priority, available_at) "
                + "SELECT ?, 'd-' || g, 'echo', 'READY', 'later', 5, now() + interval '1 hour' "
                + "FROM generate_series(1, 5) g", later);
        ready(now, "now", 5, 3, 1_000);
        List<ClaimedTask> claimed = fair("a", 8);
        assertThat(claimed).hasSize(3).allMatch(t -> "now".equals(t.tenant()));
        assertThat(fair("a", 8)).isEmpty();
        jdbc.update("UPDATE task_instance SET available_at = now() - interval '1 second' WHERE run_id = ?", later);
        assertThat(fair("a", 8)).hasSize(5).allMatch(t -> "later".equals(t.tenant()));
    }

    // ---- 6. Limit under every plan ----

    @Test
    void claimTakesAtMostTheLimitUnderEveryPlan() {
        for (int i = 0; i < 6; i++) {
            UUID runId = run("lim" + i, 5);
            ready(runId, "lim" + i, i % 2 == 0 ? 5 : 9, 40, 5_000);
            running(runId, "lim" + i, i);
        }
        List<String> settings = List.of("enable_hashjoin", "enable_nestloop", "enable_sort", "enable_bitmapscan",
                "enable_mergejoin", "enable_indexscan");
        for (String setting : settings) {
            for (int limit : List.of(1, 3, 8)) {
                List<ClaimedTask> claimed = tx.execute(status -> {
                    jdbc.execute("SET LOCAL " + setting + " = off");
                    List<ClaimedTask> rows = fair("limit-" + setting, limit);
                    status.setRollbackOnly();
                    return rows;
                });
                assertThat(claimed).as("%s off, limit %d", setting, limit).hasSize(limit);
                assertThat(claimed.stream().map(ClaimedTask::id).distinct()).hasSize(limit);
            }
        }
    }

    // ---- 7. Work conservation ----

    @Test
    void heldFairCandidatesFallBackToTheTailAndTheLoopsPlainClaim() throws Exception {
        UUID big = run("big", 5);
        UUID small = run("small", 5);
        running(big, "big", 6);
        ready(big, "big", 5, 500, 120_000);   // the oldest rows of all
        ready(small, "small", 5, 3, 1_000);   // least served, so every quota slot goes to it
        try (Connection holder = DATA_SOURCE.getConnection()) {
            holder.setAutoCommit(false);
            lock(holder, "SELECT id FROM task_instance WHERE tenant = 'small' AND state = 'READY' FOR UPDATE");
            List<ClaimedTask> one = fair("wc", 1);
            // The next-best tenant's rows are fair candidates too (the quota spans limit + slack slots).
            assertThat(one).hasSize(1).allMatch(t -> "big".equals(t.tenant()));
            List<ClaimedTask> eight = fair("wc", 8);
            assertThat(eight).hasSize(8).allMatch(t -> "big".equals(t.tenant()));

            // Second case: the tail is held as well, so the whole ranked list is: the fair claim comes back short.
            lock(holder, "SELECT id FROM task_instance WHERE tenant = 'big' AND state = 'READY' "
                    + "ORDER BY available_at LIMIT 40 FOR UPDATE");
            assertThat(fair("wc", 1)).isEmpty();

            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            WorkerTelemetry telemetry = new WorkerTelemetry(registry, OpenTelemetry.noop(), "backstop");
            List<Long> claimTimes = new CopyOnWriteArrayList<>();
            TaskStore timed = new TaskStore(JdbcClient.create(DATA_SOURCE),
                    new TransactionTemplate(new DataSourceTransactionManager(DATA_SOURCE))) {
                @Override
                public FairClaim claimFair(String workerId, int limit, Duration lease, int slack,
                        int maxTenants, String startKey) {
                    claimTimes.add(System.nanoTime());
                    return super.claimFair(workerId, limit, lease, slack, maxTenants, startKey);
                }
            };
            List<String> ran = new CopyOnWriteArrayList<>();
            HandlerRegistry handlers = HandlerRegistry.of(Map.of("echo", context -> {
                ran.add(context.taskKey());
                return null;
            }));
            // A poll interval of 400 ms, at most 4 s idle: claims after a backstop hit must not wait for it.
            ClaimLoop.Settings settings = new ClaimLoop.Settings(1, Duration.ofMillis(400), Duration.ofSeconds(4),
                    LEASE, Duration.ofSeconds(5));
            ClaimLoop loop = startWorker("backstop", settings, HEARTBEAT, handlers, timed, telemetry);
            long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (ran.size() < 5 && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            loop.stop();
            assertThat(ran).as("tasks run through the backstop").hasSizeGreaterThanOrEqualTo(5);
            assertThat(registry.get("flowyard.claim.fallbacks").counter().count()).isGreaterThanOrEqualTo(5);
            // Five tasks in well under one idle wait each: the backoff was reset by the backstop's hits.
            long spanMillis = (claimTimes.get(4) - claimTimes.get(0)) / 1_000_000;
            assertThat(spanMillis).isLessThan(1_600);
            holder.rollback();
        }
    }

    @Test
    void theTailIsReadOnlyWhenTheFairCandidatesFallShort() throws Exception {
        // "solo" is the only tenant a walk of one reaches; "zz" lies beyond it with the oldest rows of all, so only
        // the FIFO tail could rank them.
        UUID solo = run("solo", 5);
        UUID zz = run("zz", 5);
        ready(solo, "solo", 5, 40, 60_000);
        ready(zz, "zz", 5, 3, 120_000);
        int slack = ClaimLoop.DEFAULT_CLAIM_SLACK;
        try (Connection holder = DATA_SOURCE.getConnection()) {
            holder.setAutoCommit(false);
            // Every fair candidate (limit 1 + slack rows of the one walked lane) is held.
            lock(holder, "SELECT id FROM task_instance WHERE tenant = 'solo' AND state = 'READY' "
                    + "ORDER BY available_at LIMIT " + (1 + slack) + " FOR UPDATE");
            TaskStore.FairClaim skipped = store.claimFair("tl", 1, LEASE_30S, slack, 1, "");
            assertThat(skipped.walkCapped()).isTrue();
            assertThat(skipped.tasks()).as("the tail was not read: zz's rows were not ranked").isEmpty();
            assertThat(skipped.tailFull()).as("rows may be left over, so the loop's backstop runs").isTrue();
            // The plain claim, the backstop, scans past the held rows.
            assertThat(store.claim("tl", 1, LEASE_30S)).hasSize(1)
                    .allSatisfy(t -> assertThat(t.runId()).isEqualTo(zz));
            holder.rollback();
        }
        cleanSlate();

        // Fewer candidates than limit + slack: the tail is read, takes the rows beyond the walk, and is not full.
        UUID few = run("few", 5);
        UUID far = run("zz-far", 5);
        ready(few, "few", 5, 5, 60_000);
        ready(far, "zz-far", 5, 3, 120_000);
        try (Connection holder = DATA_SOURCE.getConnection()) {
            holder.setAutoCommit(false);
            lock(holder, "SELECT id FROM task_instance WHERE tenant = 'few' AND state = 'READY' FOR UPDATE");
            TaskStore.FairClaim read = store.claimFair("tl", 4, LEASE_30S, slack, 1, "");
            assertThat(read.tasks()).hasSize(3).allMatch(t -> "zz-far".equals(t.tenant()) && t.fromTail());
            assertThat(read.tailFull()).as("the tail held every available row").isFalse();
            holder.rollback();
        }
    }

    @Test
    void aClaimShortBecauseConcurrentClaimsHeldItsCandidatesIsRefilledInFairOrder() throws Exception {
        // Gate F3 (ADR 0010): when many slots free at once, concurrent workers rank the same oldest rows of each
        // tenant, most claims come back short, and a first-in, first-out backstop handed their slots to the tenant
        // with the oldest rows (here "b0", weight 1). Simulated: while this worker's first fair claim runs, another
        // transaction holds every row that claim ranks and then commits them as RUNNING, as a concurrent claim would.
        String[] tenants = {"b0", "b1", "b2", "b3"};
        int[] weights = {1, 1, 2, 4};
        for (int i = 0; i < tenants.length; i++) {
            ready(run(tenants[i], 5), tenants[i], 5, 200, 120_000 - 20_000L * i);   // b0 has the oldest rows
            weight(tenants[i], weights[i]);
        }
        List<Integer> firstClaimSizes = new CopyOnWriteArrayList<>();
        TaskStore racing = new TaskStore(JdbcClient.create(DATA_SOURCE),
                new TransactionTemplate(new DataSourceTransactionManager(DATA_SOURCE))) {
            @Override
            public FairClaim claimFair(String workerId, int limit, Duration lease, int slack, int maxTenants,
                    String startKey) {
                if (!firstClaimSizes.isEmpty()) {
                    return super.claimFair(workerId, limit, lease, slack, maxTenants, startKey);
                }
                try (Connection other = DATA_SOURCE.getConnection()) {
                    other.setAutoCommit(false);
                    // The 30 oldest rows of every tenant: more than any of them gets in one ranked list of 24.
                    String held = "SELECT id FROM (SELECT id, row_number() OVER (PARTITION BY tenant "
                            + "ORDER BY available_at) AS n FROM task_instance WHERE state = 'READY' "
                            + "AND tenant LIKE 'b_') x WHERE n <= 30";
                    lock(other, "SELECT id FROM task_instance WHERE id IN (" + held + ") FOR UPDATE");
                    FairClaim first = super.claimFair(workerId, limit, lease, slack, maxTenants, startKey);
                    firstClaimSizes.add(first.tasks().size());
                    try (Statement s = other.createStatement()) {
                        s.executeUpdate("UPDATE task_instance SET state = 'RUNNING', worker_id = 'other', "
                                + "lease_token = gen_random_uuid(), lease_until = now() + interval '1 hour', "
                                + "attempt = 1 WHERE id IN (" + held + ")");
                    }
                    other.commit();
                    return first;
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
        };
        List<String> ran = new CopyOnWriteArrayList<>();
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        HandlerRegistry handlers = HandlerRegistry.of(Map.of("echo", context -> {
            ran.add(jdbc.queryForObject("SELECT tenant FROM task_instance WHERE id = ?", String.class,
                    context.taskId()));
            release.await();   // keep the slots busy: only the first round of claims is measured
            return null;
        }));
        ClaimLoop loop = startWorker("burst", new ClaimLoop.Settings(8, Duration.ofMillis(50),
                Duration.ofMillis(200), LEASE, Duration.ofSeconds(5)), HEARTBEAT, handlers, racing,
                WorkerTelemetry.noop());
        try {
            long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (ran.size() < 8 && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
        } finally {
            release.countDown();
            loop.stop();
        }
        assertThat(firstClaimSizes).as("the first fair claim found every candidate held").containsExactly(0);
        // Every tenant runs 30; water-filling (30 + n) / weight gives all 8 slots to the weight-4 tenant.
        assertThat(ran).hasSize(8).containsOnly("b3");
    }

    @Test
    void theBackstopIsTheOnlyRescueWhenEveryFairCandidateIsHeld() throws Exception {
        // One big lane: the fair candidates are its limit + slack oldest rows, all held, so the tail is skipped and
        // only the loop's plain backstop reaches the rows behind them.
        UUID big = run("one-big", 5);
        ready(big, "one-big", 5, 60, 60_000);
        try (Connection holder = DATA_SOURCE.getConnection()) {
            holder.setAutoCommit(false);
            List<UUID> heldIds = new ArrayList<>();
            try (Statement s = holder.createStatement(); ResultSet rs = s.executeQuery(
                    "SELECT id FROM task_instance WHERE tenant = 'one-big' AND state = 'READY' ORDER BY available_at "
                            + "LIMIT " + (1 + ClaimLoop.DEFAULT_CLAIM_SLACK) + " FOR UPDATE")) {
                while (rs.next()) {
                    heldIds.add(rs.getObject(1, UUID.class));
                }
            }
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            WorkerTelemetry telemetry = new WorkerTelemetry(registry, OpenTelemetry.noop(), "rescue");
            List<TaskStore.FairClaim> fairClaims = new CopyOnWriteArrayList<>();
            TaskStore recording = new TaskStore(JdbcClient.create(DATA_SOURCE),
                    new TransactionTemplate(new DataSourceTransactionManager(DATA_SOURCE))) {
                @Override
                public FairClaim claimFair(String workerId, int limit, Duration lease, int slack,
                        int maxTenants, String startKey) {
                    FairClaim claim = super.claimFair(workerId, limit, lease, slack, maxTenants, startKey);
                    fairClaims.add(claim);
                    return claim;
                }
            };
            List<UUID> ran = new CopyOnWriteArrayList<>();
            HandlerRegistry handlers = HandlerRegistry.of(Map.of("echo", context -> {
                ran.add(context.taskId());
                return null;
            }));
            ClaimLoop loop = startWorker("rescue", new ClaimLoop.Settings(1, Duration.ofMillis(50),
                    Duration.ofMillis(200), LEASE, Duration.ofSeconds(5)), HEARTBEAT, handlers, recording, telemetry);
            long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (ran.size() < 5 && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            loop.stop();
            assertThat(ran).as("tasks run through the backstop").hasSizeGreaterThanOrEqualTo(5)
                    .doesNotContainAnyElementsOf(heldIds);
            assertThat(fairClaims).isNotEmpty()
                    .allSatisfy(c -> assertThat(c.tasks()).as("every fair candidate is held").isEmpty())
                    .allMatch(TaskStore.FairClaim::tailFull);
            assertThat(registry.get("flowyard.claim.fallbacks").counter().count()).isGreaterThanOrEqualTo(5);
            holder.rollback();
        }
    }

    private static void lock(Connection c, String sql) throws Exception {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            while (rs.next()) {
                rs.getObject(1);
            }
        }
    }

    // ---- 11. Herding ----

    @Test
    void equallyServedTenantsAreSpreadOverWorkersByTheTieHash() {
        for (int i = 0; i < 8; i++) {
            UUID runId = run("herd" + i, 5);
            jdbc.update("INSERT INTO task_instance (run_id, task_key, handler, state, tenant, priority, available_at) "
                    + "SELECT ?, 'h-' || g, 'echo', 'READY', ?, 5, timestamptz '2020-01-01 00:00:00+00' "
                    + "FROM generate_series(1, 5) g", runId, "herd" + i);
        }
        // Eight workers claiming at the same moment see the same snapshot: each claim rolled back stands for that.
        // A tie-break on the tenant key would put all eight on one tenant; the hash of worker and tenant spreads
        // them like independent draws (8 draws over 8 tenants: about 5.3 distinct on average), measured over four
        // sets of worker ids.
        int total = 0;
        for (String prefix : List.of("worker-", "flowyard-worker-", "host-a-", "w")) {
            Set<String> first = new HashSet<>();
            for (int w = 1; w <= 8; w++) {
                String worker = prefix + w;
                first.add(tx.execute(status -> {
                    status.setRollbackOnly();
                    return fair(worker, 1).get(0).tenant();
                }));
            }
            assertThat(first).as("tenants chosen by workers %s1..8 in one round", prefix).hasSizeGreaterThanOrEqualTo(3);
            total += first.size();
        }
        assertThat(total / 4.0).as("distinct tenants per round, mean over four sets").isGreaterThanOrEqualTo(4.5);
    }

    // ---- 12. Rotation and cap ----

    @Test
    void theWalkRotatesOverMoreTenantsThanTheCap() {
        // 300 tenants with 5 rows each: one claim of 64 cannot drain any of them, so the first 64 tenants stay open
        // and only the rotation of the walk reaches the others (a walk that always started at the first tenant would
        // serve those 64 forever, the FIFO tail never being reached behind 64 fair candidates).
        UUID runId = run("rot-base", 5);
        jdbc.update("""
                INSERT INTO task_instance (run_id, task_key, handler, state, tenant, priority, available_at)
                SELECT ?, 'r-' || g || '-' || k, 'echo', 'READY', 'rot' || lpad(g::text, 3, '0'), 5,
                       now() - interval '1 second'
                FROM generate_series(1, 300) g, generate_series(1, 5) k""", runId);
        Set<String> served = new HashSet<>();
        String startKey = "";
        int claims = 0;
        // At the default walk of 32 tenants a claim of 64 takes 2 rows from each of 32 tenants: 10 claims reach 300.
        while (served.size() < 300 && claims < 10) {
            TaskStore.FairClaim claim = store.claimFair("rot", 64, LEASE_30S, ClaimLoop.DEFAULT_CLAIM_SLACK,
                    ClaimLoop.DEFAULT_CLAIM_MAX_TENANTS, startKey);
            List<ClaimedTask> claimed = claim.tasks();
            assertThat(claimed).hasSize(64).noneMatch(ClaimedTask::fromTail);
            assertThat(claim.walkCapped()).isTrue();
            claimed.forEach(t -> served.add(t.tenant()));
            startKey = ClaimLoop.nextStartKey(startKey, claimed, claim.walkEnd());
            claims++;
        }
        assertThat(served).as("tenants served within 10 claims of 64").hasSize(300);
        assertThat(jdbc.queryForObject("SELECT count(DISTINCT tenant) FROM task_instance WHERE run_id = ? "
                + "AND state = 'READY'", Integer.class, runId)).as("no tenant drained").isEqualTo(300);
        cleanSlate();

        // A cap of one tenant: the tenant at startKey, its priority 9 rows before its priority 5 rows.
        UUID capped = run("cap-m", 5);
        ready(capped, "cap-m", 5, 3, 60_000);
        ready(capped, "cap-m", 9, 2, 1_000);
        UUID other = run("cap-z", 5);
        ready(other, "cap-z", 5, 3, 1_000);
        List<ClaimedTask> two = store.claimFair("cap", 2, LEASE_30S, 0, 1, "cap-m").tasks();
        assertThat(two).hasSize(2).allMatch(t -> "cap-m".equals(t.tenant()) && t.priority() == 9 && !t.fromTail());
        // A startKey after every key wraps to the first tenant.
        List<ClaimedTask> wrapped = store.claimFair("cap", 1, LEASE_30S, 0, 1, "zzz").tasks();
        assertThat(wrapped).hasSize(1).allMatch(t -> "cap-m".equals(t.tenant()) && !t.fromTail());
    }

    @Test
    void nextStartKeyIsTheLastFairTenantInWalkOrder() {
        ClaimedTask a = task("b1", false);
        ClaimedTask b = task("m5", false);
        ClaimedTask wrappedTenant = task("a9", false);
        ClaimedTask tail = task("z9", true);
        assertThat(ClaimLoop.nextStartKey("", List.of(a, b, tail), "w5")).isEqualTo("m5");
        assertThat(ClaimLoop.nextStartKey("c", List.of(a, b, tail), "w5")).isEqualTo("b1");
        assertThat(ClaimLoop.nextStartKey("c", List.of(wrappedTenant, b), "w5")).isEqualTo("a9");
        // No row by fair share: the walk continues right after the last tenant it visited, also on an empty claim.
        assertThat(ClaimLoop.nextStartKey("k", List.of(tail), "w5")).isEqualTo("w5-");
        assertThat(ClaimLoop.nextStartKey("k", List.of(), "w5")).isEqualTo("w5-");
        assertThat(ClaimLoop.nextStartKey("k", List.of(), null)).isEqualTo("k");
    }

    @Test
    void aWalkOverTenantsInBackoffMovesOnToTheNextTenants() {
        // 70 tenants whose only rows are retries in backoff (walked, never open), then 5 tenants with work.
        UUID runId = run("backoff-base", 5);
        jdbc.update("""
                INSERT INTO task_instance (run_id, task_key, handler, state, tenant, priority, available_at)
                SELECT ?, 'd-' || g, 'echo', 'READY', 'bo-d' || lpad(g::text, 2, '0'), 5, now() + interval '1 hour'
                FROM generate_series(0, 69) g""", runId);
        jdbc.update("""
                INSERT INTO task_instance (run_id, task_key, handler, state, tenant, priority, available_at)
                SELECT ?, 'z-' || g || '-' || k, 'echo', 'READY', 'bo-z' || g, 5, now() - interval '1 second'
                FROM generate_series(0, 4) g, generate_series(1, 3) k""", runId);
        TaskStore.FairClaim first = store.claimFair("bo", 4, LEASE_30S, 16, 64, "");
        assertThat(first.tasks()).hasSize(4).allMatch(ClaimedTask::fromTail);
        assertThat(first.walkEnd()).isEqualTo("bo-d63");
        assertThat(first.openLanes()).isZero();
        assertThat(first.walkCapped()).isTrue();
        String next = ClaimLoop.nextStartKey("", first.tasks(), first.walkEnd());
        assertThat(next).isEqualTo("bo-d63-");
        List<ClaimedTask> second = store.claimFair("bo", 4, LEASE_30S, 16, 64, next).tasks();
        assertThat(second).as("served by fair share once the walk moved on").hasSize(4)
                .noneMatch(ClaimedTask::fromTail);
    }

    private static ClaimedTask task(String tenant, boolean fromTail) {
        return new ClaimedTask(UUID.randomUUID(), UUID.randomUUID(), "t", "h", 1, 3, UUID.randomUUID(), "k", "{}",
                null, 1000, 0, 0, null, null, null, tenant, 5, fromTail);
    }

    // ---- 19. Held snapshot ----

    @Test
    @Timeout(120)
    void buffersPerClaimStayBoundedWhileASnapshotIsHeld() throws Exception {
        for (int i = 0; i < 16; i++) {
            UUID runId = run("held" + String.format("%02d", i), 5);
            ready(runId, "held" + String.format("%02d", i), 5, 200, 10_000);
        }
        jdbc.execute("ANALYZE task_instance");
        String explain = "EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) " + ExecutionSql.CLAIM_FAIR
                .replace(":workerId", "'held'").replace(":leaseMillis", "30000").replace(":limit", "1")
                .replace(":slack", "16").replace(":maxTenants", "64").replace(":startKey", "''");
        try (Connection holder = DATA_SOURCE.getConnection(); Connection claimer = DATA_SOURCE.getConnection()) {
            holder.setAutoCommit(false);
            try (Statement s = holder.createStatement()) {
                s.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ");
                lock(s.getConnection(), "SELECT count(*) FROM task_instance");
            }
            long first = 0;
            long last = 0;
            int claims = 2000;
            for (int i = 1; i <= claims; i++) {
                if (i == 1 || i == claims) {
                    try (Statement s = claimer.createStatement(); ResultSet rs = s.executeQuery(explain)) {
                        rs.next();
                        long buffers = mapper.readTree(rs.getString(1)).path(0).path("Plan")
                                .path("Shared Hit Blocks").asLong();
                        if (i == 1) {
                            first = buffers;
                        } else {
                            last = buffers;
                        }
                    }
                } else {
                    assertThat(fair("held", 1)).hasSize(1);
                }
            }
            holder.rollback();
            System.out.printf("held snapshot: %d buffers for the first claim, %d after %d claims%n", first, last,
                    claims);
            // Dead lane heads are walked per lane: bounded by the claimed rows (2,000 over 16 lanes) per walked
            // lane, never by the backlog.
            assertThat(last).isLessThanOrEqualTo(first + 4L * claims);
        }
    }

    // ---- 13. The keys stay with the task ----

    @Test
    void fanOutChildrenReleasesAndRetriesKeepTenantAndPriority() {
        UUID runId = run("keep", 7);
        ready(runId, "keep", 7, 1, 1_000);
        ClaimedTask source = fair("keeper", 1).get(0);
        assertThat(source.tenant()).isEqualTo("keep");
        assertThat(source.priority()).isEqualTo(7);
        JdbcClient client = JdbcClient.create(DATA_SOURCE);
        client.sql(ExecutionSql.INSERT_FAN_OUT_TASKS)
                .param("sourceId", source.id())
                .param("children", "[{\"idx\": 0, \"task_key\": \"c[0]\", \"idempotency_key\": \"i0\", "
                        + "\"input\": {}}, {\"idx\": 1, \"task_key\": \"c[1]\", \"idempotency_key\": \"i1\", "
                        + "\"input\": {}}]")
                .param("handler", "echo").param("maxAttempts", 3).param("backoffMillis", 0)
                .param("maxBackoffMillis", 0).param("timeoutMillis", 60_000).param("fanOutKey", "c")
                .update();
        assertThat(jdbc.queryForList("SELECT tenant || ':' || priority FROM task_instance "
                + "WHERE run_id = ? AND fan_out_key = 'c'", String.class, runId)).containsOnly("keep:7");

        assertThat(store.release(source)).isTrue();
        assertThat(jdbc.queryForObject("SELECT tenant || ':' || priority || ':' || state FROM task_instance "
                + "WHERE id = ?", String.class, source.id())).isEqualTo("keep:7:READY");
        // The plain claim of an older worker leaves them as they are too.
        List<ClaimedTask> again = store.claim("old-worker", 3, LEASE_30S);
        assertThat(again).hasSize(3).allMatch(t -> t.tenant() == null);
        assertThat(jdbc.queryForList("SELECT DISTINCT tenant || ':' || priority FROM task_instance WHERE run_id = ?",
                String.class, runId)).containsExactly("keep:7");
    }
}
