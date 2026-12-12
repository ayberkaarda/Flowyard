package dev.flowyard.worker.exec;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.flowyard.worker.handler.HandlerRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** A claim that returns more rows than requested must neither kill the claim loop nor exceed the concurrency. */
class ClaimLoopOverClaimTest {

    private static ClaimedTask task(int i) {
        return new ClaimedTask(UUID.randomUUID(), UUID.randomUUID(), "t" + i, "h", 1, 3, UUID.randomUUID(), "k" + i,
                "{}", null, 60_000, 0, 0, null);
    }

    /** Store that hands out three rows for every claim, whatever the limit, and records everything else. */
    static class OverClaimingStore extends TaskStore {
        final AtomicInteger claims = new AtomicInteger();
        final List<Integer> limits = new CopyOnWriteArrayList<>();
        final List<UUID> released = new CopyOnWriteArrayList<>();
        final List<UUID> succeeded = new CopyOnWriteArrayList<>();

        OverClaimingStore() {
            super(null, null, null);
        }

        @Override
        public List<ClaimedTask> claim(String workerId, int limit, Duration lease) {
            limits.add(limit);
            if (claims.incrementAndGet() > 2) {
                return List.of();
            }
            List<ClaimedTask> rows = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                rows.add(task(i));
            }
            return rows;
        }

        @Override
        public FairClaim claimFair(String workerId, int limit, Duration lease, int slack, int maxTenants,
                String startKey) {
            return FairClaim.of(claim(workerId, limit, lease));
        }

        @Override
        public boolean release(ClaimedTask task) {
            released.add(task.id());
            return true;
        }

        @Override
        public boolean succeed(ClaimedTask task, String outputJson, List<FanOutPlanner.Plan> plans) {
            succeeded.add(task.id());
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

    @Test
    @Timeout(30)
    void extraRowsAreReleasedAndTheLoopKeepsClaiming() throws Exception {
        OverClaimingStore store = new OverClaimingStore();
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger maxInFlight = new AtomicInteger();
        HandlerRegistry registry = HandlerRegistry.of(Map.of("h", context -> {
            maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
            try {
                Thread.sleep(50);
                return null;
            } finally {
                inFlight.decrementAndGet();
            }
        }));
        TaskRunner runner = new TaskRunner(store, registry, new ObjectMapper(), "greedy", Duration.ofSeconds(30),
                Duration.ofSeconds(10));
        ClaimLoop loop = new ClaimLoop(store, runner, "greedy", new ClaimLoop.Settings(1, Duration.ofMillis(10),
                Duration.ofMillis(20), Duration.ofSeconds(30), Duration.ofSeconds(5)));
        loop.start();
        try {
            long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (store.claims.get() < 4 && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertThat(store.claims.get()).as("the loop kept claiming after an over-claim").isGreaterThanOrEqualTo(4);
            assertThat(loop.isRunning()).isTrue();
        } finally {
            loop.stop();
        }
        assertThat(store.limits).containsOnly(1);
        assertThat(store.succeeded).hasSize(2);
        assertThat(store.released).hasSize(4);
        assertThat(maxInFlight.get()).isEqualTo(1);
    }
}
