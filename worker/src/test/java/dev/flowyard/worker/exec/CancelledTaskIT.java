package dev.flowyard.worker.exec;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.flowyard.worker.handler.HandlerRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

/**
 * A running task whose run is cancelled: the cancel clears the lease token, the next heartbeat finds no row, the
 * handler is interrupted and the worker reports a cancellation (not a lost lease).
 */
class CancelledTaskIT extends ExecutionIT {

    @Test
    void cancelledRunningTaskIsStoppedAndLoggedAsCancelled() throws Exception {
        UUID runId = createRun(List.of(Spec.of("slow", "slow", "{}")));
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        HandlerRegistry registry = HandlerRegistry.of(Map.of("slow", context -> {
            started.countDown();
            try {
                Thread.sleep(60_000);
            } catch (InterruptedException e) {
                interrupted.countDown();
                throw e;
            }
            return null;
        }));
        Logger runnerLog = (Logger) LoggerFactory.getLogger(TaskRunner.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        runnerLog.addAppender(appender);
        try {
            startWorker("canceller", settings(1, Duration.ofSeconds(5), Duration.ofSeconds(3)),
                    Duration.ofMillis(200), registry);
            assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();

            // What POST /runs/{id}/cancel writes for a running task.
            jdbc.update("UPDATE task_instance SET state = 'CANCELLED', lease_token = NULL, lease_until = NULL "
                    + "WHERE run_id = ?", runId);
            jdbc.update("UPDATE run SET state = 'CANCELLED', finished_at = now() WHERE id = ?", runId);

            assertThat(interrupted.await(5, TimeUnit.SECONDS)).as("handler interrupted").isTrue();
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (appender.list.stream().noneMatch(e -> e.getFormattedMessage().contains("cancelled"))
                    && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            List<String> messages = appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
            assertThat(messages).anyMatch(m -> m.contains("was cancelled; discarding"));
            assertThat(messages).noneMatch(m -> m.startsWith("Lease lost"));
        } finally {
            runnerLog.detachAppender(appender);
        }
        assertThat(jdbc.queryForObject("SELECT state FROM task_instance WHERE run_id = ?", String.class, runId))
                .isEqualTo("CANCELLED");
    }
}
