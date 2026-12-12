package dev.flowyard.worker.exec;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.flowyard.worker.handler.HandlerRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The claim loop's decisions after a fair claim (ADR 0010), against a scripted store: the plain backstop runs only
 * when the fair claim says rows may be left over ({@code tailFull}), and plain mode (the one-lane claim) is entered
 * only for one open lane seen by a complete walk with a fair row, and left after {@code claim-recheck}.
 */
class ClaimLoopFairPathTest {

    private static ClaimedTask task(String tenant, int priority, boolean fromTail) {
        return new ClaimedTask(UUID.randomUUID(), UUID.randomUUID(), "t", "h", 1, 3, UUID.randomUUID(), "k", "{}",
                null, 60_000, 0, 0, null, null, null, tenant, priority, fromTail);
    }

    /** A store whose fair claims follow a script (by call index) and that records every claim call in order. */
    static class ScriptedStore extends TaskStore {
        final List<String> calls = new CopyOnWriteArrayList<>();
        final List<Long> fairAt = new CopyOnWriteArrayList<>();
        final AtomicInteger fairCalls = new AtomicInteger();
        final IntFunction<FairClaim> script;

        ScriptedStore(IntFunction<FairClaim> script) {
            super(null, null, null);
            this.script = script;
        }

        @Override
        public FairClaim claimFair(String workerId, int limit, Duration lease, int slack, int maxTenants,
                String startKey) {
            fairAt.add(System.nanoTime());
            calls.add("fair");
            return script.apply(fairCalls.getAndIncrement());
        }

        @Override
        public List<ClaimedTask> claimLane(String workerId, int limit, Duration lease, String tenant, int priority) {
            calls.add("lane:" + tenant + ":" + priority);
            return new java.util.ArrayList<>(List.of(task(tenant, priority, false)));
        }

        @Override
        public List<ClaimedTask> claim(String workerId, int limit, Duration lease) {
            calls.add("plain:" + limit);
            return List.of();
        }

        @Override
        public boolean release(ClaimedTask task) {
            return true;
        }

        @Override
        public boolean succeed(ClaimedTask task, String outputJson, List<FanOutPlanner.Plan> plans) {
            return true;
        }

        @Override
        public boolean heartbeat(ClaimedTask task, Duration lease) {
            return true;
        }

        @Override
        public boolean log(ClaimedTask task, String level, String message) {
            return true;
        }
    }

    private static ClaimLoop.Settings settings(int concurrency, Duration recheck) {
        return new ClaimLoop.Settings(concurrency, Duration.ofMillis(10), Duration.ofMillis(20),
                Duration.ofSeconds(30), Duration.ofSeconds(5), ClaimPolicy.FAIR, ClaimLoop.DEFAULT_CLAIM_SLACK,
                ClaimLoop.DEFAULT_CLAIM_MAX_TENANTS, recheck);
    }

    /** Runs a loop over the store until {@code fairClaims} fair claims were made (at most 10 s). */
    private static void runUntil(ScriptedStore store, ClaimLoop.Settings settings, int fairClaims) throws Exception {
        HandlerRegistry registry = HandlerRegistry.of(Map.of("h", context -> null));
        TaskRunner runner = new TaskRunner(store, registry, new ObjectMapper(), "scripted", Duration.ofSeconds(30),
                Duration.ofSeconds(10));
        ClaimLoop loop = new ClaimLoop(store, runner, "scripted", settings);
        loop.start();
        try {
            long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (store.fairCalls.get() < fairClaims && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
        } finally {
            loop.stop();
        }
        assertThat(store.fairCalls.get()).as("fair claims made").isGreaterThanOrEqualTo(fairClaims);
    }

    // ---- backstop ----

    @Test
    @Timeout(30)
    void aShortFairClaimWithoutAFullTailRunsNoBackstop() throws Exception {
        // Every available row was ranked (the tail was read and not full): what the claim did not get is held by
        // concurrent claims, which a plain claim would skip as well.
        ScriptedStore empty = new ScriptedStore(i -> new TaskStore.FairClaim(List.of(), 2, false, false, "a"));
        runUntil(empty, settings(2, Duration.ofMillis(100)), 5);
        assertThat(empty.calls).containsOnly("fair");

        ScriptedStore oneOfTwo = new ScriptedStore(
                i -> new TaskStore.FairClaim(new java.util.ArrayList<>(List.of(task("a", 5, false))), 2, false, false,
                        "a"));
        runUntil(oneOfTwo, settings(2, Duration.ofMillis(100)), 5);
        assertThat(oneOfTwo.calls).containsOnly("fair");
    }

    @Test
    @Timeout(30)
    void aShortFairClaimWithAFullTailIsFollowedByASecondFairClaimThenThePlainBackstop() throws Exception {
        ScriptedStore store = new ScriptedStore(i -> new TaskStore.FairClaim(List.of(), 2, false, true, "a"));
        runUntil(store, settings(2, Duration.ofMillis(100)), 6);
        // Every short fair claim with a full tail is followed by a second fair claim, and that one (short as well) by
        // the plain backstop: fair, fair, plain, fair, fair, plain, ...
        List<String> calls = List.copyOf(store.calls);
        int rounds = calls.size() / 3;
        assertThat(rounds).isGreaterThanOrEqualTo(2);
        for (int r = 0; r < rounds; r++) {
            assertThat(calls.subList(3 * r, 3 * r + 3)).as("round %d", r)
                    .satisfies(c -> assertThat(c.get(0)).isEqualTo("fair"))
                    .satisfies(c -> assertThat(c.get(1)).isEqualTo("fair"))
                    .satisfies(c -> assertThat(c.get(2)).startsWith("plain:"));
        }
    }

    @Test
    @Timeout(30)
    void aSecondFairClaimThatFillsTheSlotsLeavesNoRoomForThePlainBackstop() throws Exception {
        // A burst: the first fair claim comes back empty (its candidates were held by concurrent claims), the second
        // one, after those committed, gets rows in fair order. The plain claim, first-in first-out, must not run:
        // it would give the slots to the tenant with the oldest rows.
        ScriptedStore store = new ScriptedStore(i -> i % 2 == 0
                ? new TaskStore.FairClaim(List.of(), 4, false, true, "a")
                : new TaskStore.FairClaim(new java.util.ArrayList<>(List.of(task("d", 5, false))), 4, false, true,
                        "d"));
        runUntil(store, settings(1, Duration.ofMillis(100)), 6);
        assertThat(store.calls).containsOnly("fair");
    }

    // ---- plain mode ----

    @Test
    @Timeout(30)
    void oneOpenLaneSwitchesToTheLaneClaimUntilTheRecheck() throws Exception {
        Duration recheck = Duration.ofMillis(300);
        // First fair claim: one open lane (a, 7), complete walk, a fair row. Later ones: two lanes.
        ScriptedStore store = new ScriptedStore(i -> new TaskStore.FairClaim(
                new java.util.ArrayList<>(List.of(task("a", 7, false))), i == 0 ? 1 : 2, false, false, "a"));
        runUntil(store, settings(1, recheck), 4);

        List<String> calls = List.copyOf(store.calls);
        assertThat(calls.get(0)).isEqualTo("fair");
        int second = calls.subList(1, calls.size()).indexOf("fair") + 1;
        assertThat(second).as("lane claims between the first two fair claims").isGreaterThan(1);
        assertThat(calls.subList(1, second)).containsOnly("lane:a:7");
        // The next fair claim comes once claim-recheck has passed, not much later.
        long gapMillis = (store.fairAt.get(1) - store.fairAt.get(0)) / 1_000_000;
        assertThat(gapMillis).isBetween(recheck.toMillis() - 10, recheck.toMillis() + 1_000);
        // Two lanes seen: plain mode is left, every later claim is fair.
        assertThat(calls.subList(second, calls.size())).containsOnly("fair");
    }

    @Test
    @Timeout(30)
    void aCappedWalkDoesNotEnterPlainMode() throws Exception {
        assertNoLaneClaims(i -> new TaskStore.FairClaim(new java.util.ArrayList<>(List.of(task("a", 7, false))), 1,
                true, false, "a"));
    }

    @Test
    @Timeout(30)
    void twoOpenLanesOfOneTenantDoNotEnterPlainMode() throws Exception {
        // One tenant with priorities 9 and 5: two lanes, where the one-lane claim would ignore the other priority.
        assertNoLaneClaims(i -> new TaskStore.FairClaim(new java.util.ArrayList<>(List.of(task("a", 9, false))), 2,
                false, false, "a"));
    }

    @Test
    @Timeout(30)
    void aClaimOfTailRowsOnlyDoesNotEnterPlainMode() throws Exception {
        // No fair row names the lane.
        assertNoLaneClaims(i -> new TaskStore.FairClaim(new java.util.ArrayList<>(List.of(task("a", 7, true))), 1,
                false, false, "a"));
    }

    private static void assertNoLaneClaims(IntFunction<TaskStore.FairClaim> script) throws Exception {
        ScriptedStore store = new ScriptedStore(script);
        // A recheck far longer than the test: once entered, plain mode would take every later claim.
        runUntil(store, settings(1, Duration.ofSeconds(60)), 5);
        assertThat(store.calls).containsOnly("fair");
    }
}
