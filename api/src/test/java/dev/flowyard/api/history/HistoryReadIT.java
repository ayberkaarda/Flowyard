package dev.flowyard.api.history;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.flowyard.common.execution.AttemptFailures;
import dev.flowyard.common.execution.DeadLetters;
import dev.flowyard.common.execution.FailureKind;
import dev.flowyard.worker.exec.TaskStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** ADR 0009 test 9: reads come from one snapshot, the cursor sees every entry once, complete and gap. */
@Timeout(300)
class HistoryReadIT {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private HistoryDb db;

    @BeforeEach
    void setUp() {
        db = HistoryDb.create();
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    private static List<Long> seqs(HistoryService.Page page) throws Exception {
        List<Long> out = new ArrayList<>();
        for (JsonNode e : MAPPER.readTree(page.entries())) {
            out.add(e.get("seq").asLong());
        }
        return out;
    }

    @Test
    void pagingWithLimitTwoReturnsEveryEntryOnceWhileTheHistoryGrows() throws Exception {
        UUID run = db.bareRun(10_000_000);
        AtomicBoolean stop = new AtomicBoolean();
        HistorySequencer sequencer = db.sequencer();
        CompletableFuture<Void> grow = CompletableFuture.runAsync(() -> {
            for (int i = 0; i < 300 && !stop.get(); i++) {
                db.jdbc.queryForList("SELECT flowyard_history_append(?, 'RUN_STATE', NULL, NULL, clock_timestamp(), "
                        + "'{}') FROM generate_series(1, 3)", run);
                if (i % 10 == 0) {
                    sequencer.pass(() -> true);
                }
            }
        });
        HistoryService service = db.historyService();
        List<Long> seen = new ArrayList<>();
        long cursor = 0;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
        while (System.nanoTime() < deadline) {
            HistoryService.Page page = service.page(run, cursor, 2);
            seen.addAll(seqs(page));
            assertThat(page.gap()).isFalse();
            cursor = page.nextAfterSeq();
            if (grow.isDone() && !page.hasMore()) {
                sequencer.settle(Duration.ofSeconds(30));
                HistoryService.Page last = service.page(run, cursor, 2);
                if (!last.hasMore() && seqs(last).isEmpty()) {
                    break;
                }
            }
        }
        stop.set(true);
        long total = db.jdbc.queryForObject("SELECT next_seq - 1 FROM run_history_meta WHERE run_id = ?", Long.class,
                run);
        assertThat(total).isEqualTo(900);
        assertThat(seen).hasSize((int) total);
        for (int i = 0; i < seen.size(); i++) {
            assertThat(seen.get(i)).isEqualTo(i + 1L);
        }
    }

    @Test
    void completeOnlyAtRestWithAnEmptyInboxAndNotAfterARequeue() throws Exception {
        String wf = db.register("{\"name\": \"rd\", \"tasks\": [{\"key\": \"a\", \"handler\": \"echo\", "
                + "\"maxAttempts\": 1}]}");
        UUID run = db.start(wf);
        TaskStore store = new TaskStore(db.client, db.tx, new AttemptFailures(db.client, new Random(1)));
        HistoryService service = db.historyService();
        store.fail(store.claim("w1", 1, Duration.ofSeconds(30)).getFirst(), FailureKind.HANDLER_ERROR, "x");
        HistoryService.Page unsettled = service.page(run, 0, 500);
        assertThat(unsettled.live()).isFalse();
        assertThat(unsettled.caughtUp()).isFalse();
        assertThat(unsettled.complete()).isFalse();
        db.settle();
        HistoryService.Page done = service.page(run, 0, 500);
        assertThat(done.complete()).isTrue();
        UUID task = db.jdbc.queryForObject("SELECT id FROM task_instance WHERE run_id = ?", UUID.class, run);
        db.tx.execute(s -> new DeadLetters(db.client).requeue(task));
        db.settle();
        HistoryService.Page reopened = service.page(run, done.nextAfterSeq(), 500);
        assertThat(reopened.complete()).isFalse();
        assertThat(reopened.live()).isTrue();
        assertThat(seqs(reopened)).isNotEmpty();
    }

    /** A finish committed while reads run: a response either lacks it (complete false) or holds it. */
    @Test
    void aResponseNeverClaimsCompleteWithoutTheFinish() throws Exception {
        String wf = db.register("{\"name\": \"snap\", \"tasks\": [{\"key\": \"a\", \"handler\": \"echo\"}]}");
        UUID run = db.start(wf);
        TaskStore store = new TaskStore(db.client, db.tx, new AttemptFailures(db.client, new Random(1)));
        var task = store.claim("w1", 1, Duration.ofSeconds(30)).getFirst();
        db.settle();
        HistoryService service = db.historyService();
        HistorySequencer sequencer = db.sequencer();
        CompletableFuture<Void> finish = CompletableFuture.runAsync(() -> {
            store.succeed(task, "{}");
            for (int i = 0; i < 50; i++) {
                sequencer.pass(() -> true);
            }
        });
        while (!finish.isDone()) {
            HistoryService.Page page = service.page(run, 0, 500);
            if (page.complete()) {
                assertThat(page.entries()).contains("\"SUCCEEDED\"");
                assertThat(page.lastSeq()).isEqualTo(4);
            }
        }
        finish.get(60, TimeUnit.SECONDS);
    }

    @Test
    void aCursorNearTheLargestNumberDoesNotOverflow() throws Exception {
        UUID run = db.bareRun(1_000_000);
        db.jdbc.queryForList("SELECT flowyard_history_append(?, 'RUN_STATE', NULL, NULL, clock_timestamp(), '{}') "
                + "FROM generate_series(1, 3)", run);
        db.settle();
        HistoryService.Page page = db.historyService().page(run, Long.MAX_VALUE - 10, 500);
        assertThat(seqs(page)).isEmpty();
        assertThat(page.hasMore()).isFalse();
    }

    @Test
    void pruningBetweenTwoPagesOfOneTransactionReturnsAGap() throws Exception {
        UUID run = db.bareRun(1_000_000);
        db.jdbc.queryForList("SELECT flowyard_history_append(?, 'RUN_STATE', NULL, NULL, clock_timestamp(), '{}') "
                + "FROM generate_series(1, 6)", run);
        db.settle();
        HistoryService service = db.historyService();
        HistoryService.Page first = service.page(run, 0, 2);
        assertThat(seqs(first)).containsExactly(1L, 2L);
        // Retention deletes entries the cursor has not passed (first_seq moves to 5).
        db.admin().update("DELETE FROM run_history WHERE run_id = ? AND seq < 5", run);
        db.admin().update("UPDATE run_history_meta SET first_seq = 5 WHERE run_id = ?", run);
        HistoryService.Page second = service.page(run, first.nextAfterSeq(), 2);
        assertThat(second.gap()).isTrue();
        assertThat(seqs(second)).containsExactly(5L, 6L);
        assertThat(second.replayable()).isFalse();
    }
}
