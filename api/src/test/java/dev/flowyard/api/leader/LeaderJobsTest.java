package dev.flowyard.api.leader;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.flowyard.api.leader.LeaderListener.LossReason;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

@Timeout(15)
class LeaderJobsTest {

    private record Task(String loopName, Duration interval, Runnable action) implements LeaderTask {
        @Override
        public void pass(BooleanSupplier proceed) {
            action.run();
        }
    }

    private static final Duration LONG_DELAY = Duration.ofDays(1);

    private static LeaderJobs jobs(LeaderTask... tasks) {
        return new LeaderJobs(List.of(tasks), new LoopPasses(new SimpleMeterRegistry()));
    }

    private static void awaitRelease(CountDownLatch release) {
        try {
            if (!release.await(10, SECONDS)) {
                throw new AssertionError("Pass was never released");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Pass was interrupted", e);
        }
    }

    @Test
    void aBlockedPassDoesNotDelayAnotherLoop() throws Exception {
        var release = new CountDownLatch(1);
        var blocked = new CompletableFuture<Thread>();
        var other = new CompletableFuture<Thread>();
        Task slow = new Task("slow", LONG_DELAY, () -> {
            blocked.complete(Thread.currentThread());
            awaitRelease(release);
        });
        Task fast = new Task("fast", Duration.ofMillis(1), () -> {
            if (blocked.isDone()) {
                other.complete(Thread.currentThread());
            }
        });
        try (LeaderJobs jobs = jobs(slow, fast)) {
            jobs.onAcquired(Term.constant("one"));
            assertThat(blocked.get(5, SECONDS).getName()).isEqualTo("leader-slow");
            assertThat(other.get(5, SECONDS).getName()).isEqualTo("leader-fast");
        } finally {
            release.countDown();
        }
    }

    @Test
    void aNewTermWaitsOnlyForItsOwnOldPass() throws Exception {
        var release = new CountDownLatch(1);
        var first = new CompletableFuture<Thread>();
        var second = new CompletableFuture<Thread>();
        var oldPassFinished = new AtomicBoolean();
        var sawOldPassFinish = new AtomicBoolean();
        Task slow = new Task("slow", LONG_DELAY, () -> {
            if (first.complete(Thread.currentThread())) {
                awaitRelease(release);
                oldPassFinished.set(true);
            } else {
                sawOldPassFinish.set(oldPassFinished.get());
                second.complete(Thread.currentThread());
            }
        });
        var firstPeerPass = new CountDownLatch(1);
        var secondPeerPass = new CountDownLatch(1);
        Task peer = new Task("peer", LONG_DELAY, () -> {
            if (firstPeerPass.getCount() > 0) {
                firstPeerPass.countDown();
            } else {
                secondPeerPass.countDown();
            }
        });
        try (LeaderJobs jobs = jobs(slow, peer)) {
            Term old = Term.constant("one");
            jobs.onAcquired(old);
            Thread worker = first.get(5, SECONDS);
            assertThat(firstPeerPass.await(5, SECONDS)).isTrue();
            old.end();
            jobs.onLost(old, LossReason.CONNECTION);
            jobs.onAcquired(Term.constant("one"));
            assertThat(secondPeerPass.await(5, SECONDS)).isTrue();
            assertThat(second).isNotDone();
            release.countDown();
            assertThat(second.get(5, SECONDS)).isSameAs(worker);
            assertThat(sawOldPassFinish).isTrue();
        } finally {
            release.countDown();
        }
    }

    @Test
    void theCleanupOfATermRunsBetweenItsLastPassAndTheFirstOfTheNext() throws Exception {
        var release = new CountDownLatch(1);
        var entered = new CountDownLatch(1);
        var done = new CountDownLatch(1);
        var steps = new CopyOnWriteArrayList<String>();
        LeaderTask task = new LeaderTask() {
            @Override
            public String loopName() {
                return "cleanup";
            }

            @Override
            public Duration interval() {
                return LONG_DELAY;
            }

            @Override
            public void pass(BooleanSupplier proceed) {
                if (entered.getCount() > 0) {
                    entered.countDown();
                    awaitRelease(release);
                    steps.add("old pass, proceed " + proceed.getAsBoolean());
                } else {
                    steps.add("new pass, proceed " + proceed.getAsBoolean());
                    done.countDown();
                }
            }

            @Override
            public void termEnded(Term term, Executor worker) {
                worker.execute(() -> steps.add("cleanup"));
            }
        };
        try (LeaderJobs jobs = jobs(task)) {
            Term old = Term.constant("one");
            jobs.onAcquired(old);
            assertThat(entered.await(5, SECONDS)).isTrue();
            jobs.onLost(old, LossReason.CONNECTION);
            jobs.onAcquired(Term.constant("one"));
            release.countDown();
            assertThat(done.await(5, SECONDS)).isTrue();
            // The old term object never ended by its clock: the loss alone refuses the old pass.
            assertThat(steps).containsExactly("old pass, proceed false", "cleanup", "new pass, proceed true");
        } finally {
            release.countDown();
        }
    }

    @Test
    void aFailureStillAllowsTheNextPass() throws Exception {
        var attempts = new AtomicInteger();
        var retried = new CountDownLatch(1);
        Task task = new Task("retry", Duration.ofMillis(1), () -> {
            if (attempts.incrementAndGet() == 1) {
                throw new AssertionError("failed pass");
            }
            retried.countDown();
        });
        try (LeaderJobs jobs = jobs(task)) {
            jobs.onAcquired(Term.constant("one"));
            assertThat(retried.await(5, SECONDS)).isTrue();
        }
    }

    @Test
    void closingTheContextWaitsForThePassAndStopsItsWorker() throws Exception {
        var release = new CountDownLatch(1);
        var entered = new CompletableFuture<Thread>();
        var finished = new AtomicBoolean();
        var passes = new AtomicInteger();
        Task task = new Task("closing", Duration.ofMillis(1), () -> {
            passes.incrementAndGet();
            entered.complete(Thread.currentThread());
            awaitRelease(release);
            finished.set(true);
        });
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(LeaderJobs.class, () -> jobs(task));
            context.refresh();
            context.getBean(LeaderJobs.class).onAcquired(Term.constant("one"));
            Thread worker = entered.get(5, SECONDS);
            assertThat(worker.isDaemon()).isTrue();
            var closing = CompletableFuture.runAsync(context::close);
            assertThatThrownBy(() -> closing.get(200, MILLISECONDS)).isInstanceOf(TimeoutException.class);
            release.countDown();
            closing.get(5, SECONDS);
            assertThat(finished).isTrue();
            assertThat(worker.join(Duration.ofSeconds(5))).isTrue();
            assertThat(passes.get()).isEqualTo(1);
        } finally {
            release.countDown();
        }
    }
}
