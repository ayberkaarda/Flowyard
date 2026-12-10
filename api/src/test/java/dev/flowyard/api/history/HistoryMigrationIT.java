package dev.flowyard.api.history;

import static org.assertj.core.api.Assertions.assertThat;

import dev.flowyard.api.rerun.RerunProperties;
import dev.flowyard.api.rerun.RerunService;
import dev.flowyard.api.run.RunRepository;
import dev.flowyard.common.execution.AttemptFailures;
import dev.flowyard.common.execution.DeadLetters;
import dev.flowyard.common.execution.FailureKind;
import dev.flowyard.worker.exec.TaskStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** ADR 0009 tests 15 (eligibility) and 23 (migration and roles). */
@Timeout(300)
class HistoryMigrationIT {

    @Test
    void runsFromBeforeV14AreUnrecordedAndRunsAfterItAreRecordedAtOnce() {
        try (HistoryDb db = HistoryDb.create("13")) {
            // Two runs created before V14 (rows written as the V13 code wrote them).
            UUID wf = db.jdbc.queryForObject("INSERT INTO workflow_def (name, version, definition) VALUES ('pre', 1, "
                    + "'{\"name\": \"pre\", \"tasks\": [{\"key\": \"a\", \"handler\": \"echo\", \"maxAttempts\": 1},"
                    + " {\"key\": \"b\", \"handler\": \"echo\", \"dependsOn\": [\"a\"]}]}') RETURNING id", UUID.class);
            UUID running = preRun(db, wf);
            UUID requeued = preRun(db, wf);
            db.migrate();
            new HistoryLineage(db.client, db.tx, HistoryProperties.defaults()).check();
            TaskStore store = new TaskStore(db.client, db.tx, new AttemptFailures(db.client, new Random(1)));
            // The running one continues under V14; the other fails, is requeued and finishes.
            for (int i = 0; i < 2; i++) {
                var task = store.claim("w1", 1, Duration.ofSeconds(30)).getFirst();
                if (task.runId().equals(requeued)) {
                    store.fail(task, FailureKind.HANDLER_ERROR, "x");
                } else {
                    store.succeed(task, "{}");
                }
            }
            UUID dead = db.jdbc.queryForObject("SELECT id FROM task_instance WHERE run_id = ? AND state = 'DEAD'",
                    UUID.class, requeued);
            db.tx.execute(s -> new DeadLetters(db.client).requeue(dead));
            assertThat(db.jdbc.queryForObject("SELECT count(*) FROM run_history_inbox WHERE run_id IN (?, ?)",
                    Long.class, running, requeued)).isPositive();
            // A run created after V14 is recorded before its first entry is sequenced.
            String name = db.register("{\"name\": \"post\", \"tasks\": [{\"key\": \"a\", \"handler\": \"echo\"}]}");
            UUID post = db.start(name);
            HistoryService history = db.historyService();
            HistoryService.Page fresh = history.page(post, 0, 10);
            assertThat(fresh.recorded()).isTrue();
            assertThat(fresh.lastSeq()).isZero();
            HistorySequencer sequencer = db.sequencer();
            HistoryMetrics metrics = new HistoryMetrics(new SimpleMeterRegistry());
            sequencer = new HistorySequencer(db::connect, HistoryProperties.defaults(), metrics);
            try {
                sequencer.settle(Duration.ofSeconds(30));
            } catch (java.sql.SQLException e) {
                throw new IllegalStateException(e);
            } finally {
                sequencer.close();
            }
            for (UUID pre : List.of(running, requeued)) {
                HistoryService.Page page = history.page(pre, 0, 10);
                assertThat(page.recorded()).isFalse();
                assertThat(page.replayable()).isFalse();
                assertThat(page.lastSeq()).isZero();
                assertThat(db.jdbc.queryForObject("SELECT count(*) FROM run_history WHERE run_id = ?", Long.class,
                        pre)).isZero();
            }
            assertThat(db.jdbc.queryForObject("SELECT count(*) FROM run_history_inbox", Long.class)).isZero();
            assertThat(metrics.discardedCount("unrecorded")).isPositive();
            assertThat(history.page(post, 0, 10).lastSeq()).isEqualTo(1);
            // A re-run works for a pre-V14 source (at rest once its requeued task ran).
            var task = store.claim("w1", 1, Duration.ofSeconds(30));
            task.forEach(t -> store.succeed(t, "{}"));
            store.claim("w1", 5, Duration.ofSeconds(30)).forEach(t -> store.succeed(t, "{}"));
            RerunService reruns = new RerunService(db.client, db.tx, db.creator(), new RunRepository(db.client, db.jdbc),
                    new CreationHistory(db.client, HistoryProperties.defaults()), db.limits,
                    new RerunProperties(true, Duration.ofSeconds(10), Duration.ofSeconds(2)), metrics, db.json);
            RerunService.Created created = reruns.create(running, "b", null, null);
            assertThat(created.duplicate()).isFalse();
            assertThat(history.page(created.runId(), 0, 10).recorded()).isTrue();
        }
    }

    private static UUID preRun(HistoryDb db, UUID wf) {
        UUID run = db.jdbc.queryForObject("INSERT INTO run (workflow_def_id, state) VALUES (?, 'RUNNING') "
                + "RETURNING id", UUID.class, wf);
        db.jdbc.update("INSERT INTO task_instance (run_id, task_key, handler, state, max_attempts) "
                + "VALUES (?, 'a', 'echo', 'READY', 1), (?, 'b', 'echo', 'PENDING', 3)", run, run);
        db.jdbc.update("INSERT INTO task_edge (run_id, parent_key, child_key) VALUES (?, 'a', 'b')", run);
        return run;
    }

    @Test
    void asTheRuntimeRoleATransitionIsRecordedMarkedAndMoved() throws Exception {
        try (HistoryDb db = HistoryDb.create()) {
            assertThat(db.jdbc.queryForObject("SELECT current_user", String.class)).isEqualTo("flowyard_app");
            new HistoryLineage(db.client, db.tx, HistoryProperties.defaults()).check();
            String name = db.register("{\"name\": \"roles\", \"tasks\": [{\"key\": \"a\", \"handler\": \"echo\"}]}");
            UUID run = db.start(name);
            TaskStore store = new TaskStore(db.client, db.tx, new AttemptFailures(db.client, new Random(1)));
            store.succeed(store.claim("w1", 1, Duration.ofSeconds(30)).getFirst(), "{}");
            HistorySequencer sequencer = db.sequencer();
            HistorySequencer.Mark mark = sequencer.takeMark();
            assertThat(mark.v()).isPositive();
            sequencer.settle(Duration.ofSeconds(30));
            assertThat(db.jdbc.queryForList("SELECT kind FROM run_history WHERE run_id = ? ORDER BY seq",
                    String.class, run)).containsExactly("RUN_CREATED", "TASK_STATE", "TASK_STATE", "RUN_STATE");
        }
    }

    @Test
    void v14MigratesAnEmptyDatabaseAndTheFirstStartRecordsTheLineage() {
        try (HistoryDb db = HistoryDb.create()) {
            HistoryLineage lineage = new HistoryLineage(db.client, db.tx, HistoryProperties.defaults());
            assertThat(lineage.check()).isTrue();
            assertThat(lineage.check()).isFalse();
            assertThat(db.jdbc.queryForObject("SELECT count(*) FROM run_history_meta", Long.class)).isZero();
        }
    }

    /** Same identifier, but persisted xid cursors ahead of the cluster's counter (a restore into a lagging clone). */
    @Test
    void cursorsAheadOfTheXidCounterAreRebasedEvenWithTheSameIdentifier() {
        try (HistoryDb db = HistoryDb.create()) {
            HistoryLineage lineage = new HistoryLineage(db.client, db.tx, HistoryProperties.defaults());
            assertThat(lineage.check()).isTrue();
            UUID run = db.bareRun(1_000_000);
            db.admin().update("UPDATE run_history_meta SET staged_xid = '900000000' WHERE run_id = ?", run);
            assertThat(lineage.check()).isTrue();
            assertThat(db.jdbc.queryForObject("SELECT staged_xid::text FROM run_history_meta WHERE run_id = ?",
                    String.class, run)).isEqualTo("0");
            assertThat(lineage.check()).isFalse();
        }
    }

    /** Only flowyard_history_append inserts into the inbox (a code convention, checked here). */
    @Test
    void noSourceFileOtherThanTheAppendFunctionInsertsIntoTheInbox() throws IOException {
        List<Path> roots = List.of(Path.of("src/main"), Path.of("../common/src/main"), Path.of("../worker/src/main"));
        List<String> writers;
        try (Stream<Path> files = roots.stream().filter(Files::isDirectory).flatMap(root -> {
            try {
                return Files.walk(root);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        })) {
            writers = files.filter(Files::isRegularFile).filter(f -> {
                try {
                    return Files.readString(f).replaceAll("\\s+", " ").contains("INSERT INTO run_history_inbox");
                } catch (IOException e) {
                    return false;
                }
            }).map(Path::toString).toList();
        }
        assertThat(writers).hasSize(1);
        assertThat(writers.getFirst()).endsWith("V14__run_history.sql");
        // The inbox writers: the append function and the row and statement triggers of task states.
        String v14 = Files.readString(Path.of("src/main/resources/db/migration/V14__run_history.sql"));
        List<String> owners = new java.util.ArrayList<>();
        for (int at = v14.indexOf("INSERT INTO run_history_inbox"); at >= 0;
                at = v14.indexOf("INSERT INTO run_history_inbox", at + 1)) {
            int def = v14.lastIndexOf("CREATE FUNCTION ", at);
            owners.add(v14.substring(def + 16, v14.indexOf('(', def)));
        }
        assertThat(owners).containsExactly("flowyard_history_append", "flowyard_history_task_state",
                "flowyard_history_task_states");
    }
}
