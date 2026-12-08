package dev.flowyard.common.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

class IsolationGuardTest {

    private static final List<Duration> DELAYS = List.of(Duration.ofMillis(100), Duration.ofMillis(200));
    private static final String UNREACHABLE = "unreachable";

    private final List<Duration> slept = new ArrayList<>();
    private final IsolationGuard.Sleeper recordingSleeper = slept::add;

    /** Answers from a script; {@link #UNREACHABLE} throws like a database that cannot be reached. */
    private static final class Script implements Supplier<String> {
        private final Deque<String> answers;
        private final String last;
        int calls;

        Script(String last, String... first) {
            this.answers = new ArrayDeque<>(List.of(first));
            this.last = last;
        }

        @Override
        public synchronized String get() {
            calls++;
            String answer = answers.isEmpty() ? last : answers.poll();
            if (UNREACHABLE.equals(answer)) {
                throw new DataAccessResourceFailureException("connection refused");
            }
            return answer;
        }
    }

    @Test
    void anUnreachableDatabaseIsRetriedWithBackoffUntilItAnswers() {
        Script level = new Script("read committed", UNREACHABLE, UNREACHABLE);
        Thread recheck = IsolationGuard.verifyAtStartup(level, DELAYS, Duration.ofMillis(10), recordingSleeper,
                e -> { });
        assertNull(recheck);
        assertEquals(3, level.calls);
        assertEquals(DELAYS, slept);
    }

    @Test
    void aWrongIsolationLevelFailsAtOnce() {
        Script level = new Script("repeatable read");
        assertThrows(IllegalStateException.class, () -> IsolationGuard.verifyAtStartup(level, DELAYS,
                Duration.ofMillis(10), recordingSleeper, e -> { }));
        assertEquals(1, level.calls);
        assertTrue(slept.isEmpty());
    }

    @Test
    void aWrongIsolationLevelFoundAfterARetryStillFailsStartup() {
        Script level = new Script("serializable", UNREACHABLE);
        assertThrows(IllegalStateException.class, () -> IsolationGuard.verifyAtStartup(level, DELAYS,
                Duration.ofMillis(10), recordingSleeper, e -> { }));
        assertEquals(2, level.calls);
    }

    @Test
    void aDatabaseStillUnreachableAfterTheRetriesIsCheckedOnceItAnswers() throws Exception {
        Script level = new Script("repeatable read", UNREACHABLE, UNREACHABLE, UNREACHABLE, UNREACHABLE);
        CompletableFuture<IllegalStateException> mismatch = new CompletableFuture<>();
        Thread recheck = IsolationGuard.verifyAtStartup(level, DELAYS, Duration.ofMillis(10), recordingSleeper,
                mismatch::complete);
        assertNotNull(recheck);
        assertTrue(mismatch.get(5, TimeUnit.SECONDS).getMessage().contains("repeatable read"));
        recheck.join(5_000);
        assertFalse(recheck.isAlive());
        assertEquals(5, level.calls);
    }

    @Test
    void theLateCheckEndsQuietlyWhenTheLevelIsRight() throws Exception {
        Script level = new Script("read committed", UNREACHABLE, UNREACHABLE, UNREACHABLE);
        CompletableFuture<IllegalStateException> mismatch = new CompletableFuture<>();
        Thread recheck = IsolationGuard.verifyAtStartup(level, DELAYS, Duration.ofMillis(10), recordingSleeper,
                mismatch::complete);
        assertNotNull(recheck);
        recheck.join(5_000);
        assertFalse(recheck.isAlive());
        assertFalse(mismatch.isDone());
        assertEquals(4, level.calls);
    }
}
