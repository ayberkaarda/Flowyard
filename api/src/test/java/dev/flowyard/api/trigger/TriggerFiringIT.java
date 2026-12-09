package dev.flowyard.api.trigger;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import dev.flowyard.api.leader.TestDatabases;
import dev.flowyard.api.leader.TestDatabases.Db;
import dev.flowyard.api.trigger.TriggerFiring.Hooks;
import dev.flowyard.api.trigger.TriggerService.CronInput;
import dev.flowyard.api.trigger.TriggerService.TriggerInput;
import dev.flowyard.api.trigger.TriggerService.WorkflowInput;
import dev.flowyard.api.workflow.LimitsProperties;
import dev.flowyard.common.workflow.WorkflowDefinition;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.transaction.TransactionStatus;

/**
 * Run creation inside the savepoint, fire-now and schedule changes (ADR 0008, tests 8 to 10).
 */
@Timeout(240)
class TriggerFiringIT {

    private static final String YEARLY = "0 0 0 1 1 *";
    private static final String EVERY_10S = "*/10 * * * * *";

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

    private static Instant ts(Object value) {
        return ((Timestamp) value).toInstant();
    }

    // ---- Test 8 ----

    /**
     * Fires a due slot whose run creation fails: one committed FAILED row, no run or task, the cursor moved, the outer
     * transaction not rollback-only, and the row lock held until commit (a concurrent fire-now waits).
     */
    private void failsInsideTheSavepoint(Replica replica, UUID id, String reason) {
        failsInsideTheSavepoint(replica, b, id, reason);
    }

    private void failsInsideTheSavepoint(Replica replica, Replica other, UUID id, String reason) {
        Instant slot = replica.dbNow().minusSeconds(3);
        replica.cursor(id, slot);
        long runs = replica.runs();
        long tasks = replica.tasks();
        AtomicBoolean rollbackOnly = new AtomicBoolean(true);
        AtomicReference<CompletableFuture<Object>> concurrent = new AtomicReference<>();
        AtomicBoolean waited = new AtomicBoolean();
        replica.firing.setHooks(new Hooks() {
            @Override
            public void afterRunCreation(UUID triggerId, TransactionStatus outer) {
                rollbackOnly.set(outer.isRollbackOnly());
                CompletableFuture<Object> fire = CompletableFuture.supplyAsync(() -> {
                    try {
                        return other.firing.fireNow(id, null, true);
                    } catch (RuntimeException e) {
                        return e;
                    }
                });
                concurrent.set(fire);
                TriggerScheduleIT.sleep(700);
                waited.set(!fire.isDone());
            }
        });
        replica.firing.scheduleUnit(id, 1);
        replica.firing.setHooks(null);
        assertThat(rollbackOnly).as("outer transaction rollback-only").isFalse();
        assertThat(waited).as("a concurrent fire-now waits for the lock").isTrue();
        concurrent.get().join();
        List<Map<String, Object>> scheduled = replica.jdbc.queryForList(
                "SELECT * FROM trigger_firing WHERE trigger_id = ? AND source = 'SCHEDULE'", id);
        assertThat(scheduled).singleElement().satisfies(row -> {
            assertThat(row).containsEntry("outcome", "FAILED");
            assertThat((String) row.get("reason")).contains(reason);
            assertThat(row.get("run_id")).isNull();
            assertThat(ts(row.get("scheduled_for"))).isEqualTo(slot);
        });
        assertThat(replica.runs()).isEqualTo(runs);
        assertThat(replica.tasks()).isEqualTo(tasks);
        assertThat(replica.cursor(id)).isAfter(slot);
    }

    @Test
    void aMissingWorkflowIsRecordedAsFailed() {
        UUID id = a.cron("gone", a.workflow("wf"), YEARLY, null, null);
        a.jdbc.update("UPDATE trigger_def SET workflow_name = 'gone' WHERE id = ?", id);
        failsInsideTheSavepoint(a, id, "workflow 'gone' not found");
    }

    @Test
    void aMissingPinnedVersionIsRecordedAsFailed() {
        UUID id = a.cron("pinned", a.workflow("wf"), YEARLY, null, null);
        a.jdbc.update("UPDATE trigger_def SET workflow_version = 99 WHERE id = ?", id);
        failsInsideTheSavepoint(a, id, "workflow 'wf' has no version 99");
    }

    @Test
    void paramsTooLargeAreRecordedAsFailed() {
        UUID id = a.cron("large", a.workflow("wf"), YEARLY, null, null);
        a.jdbc.update("UPDATE trigger_def SET params = jsonb_build_object('x', repeat('x', 70000)) WHERE id = ?", id);
        failsInsideTheSavepoint(a, id, "params too large");
    }

    @Test
    void runLimitsAreRecordedAsFailed() {
        a.workflows.register(a.json.readStored("""
                {"name": "fan", "tasks": [
                  {"key": "list", "handler": "echo"},
                  {"key": "each", "handler": "echo", "fanOut": {"from": "list", "path": "$.items"}}
                ]}""", WorkflowDefinition.class));
        UUID id = a.cron("fan", "fan", YEARLY, null, null);
        LimitsProperties d = Replica.limits();
        LimitsProperties noFanOutLimits = new LimitsProperties(d.maxBodyBytes(), d.maxTasks(), d.maxDependsOn(),
                d.maxEdges(), d.maxInputBytes(), 0, d.maxRunTasks(), d.maxFanInBytes());
        Replica noFanOut = new Replica(db, a.properties, noFanOutLimits, db.dataSource());
        Replica otherNoFanOut = new Replica(db, a.properties, noFanOutLimits, db.dataSource());
        failsInsideTheSavepoint(noFanOut, otherNoFanOut, id, "fan-out is disabled");
    }

    // ---- Test 9 ----

    @Test
    void fireNowOnAPausedTriggerLeavesTheCursorAlone() {
        UUID id = a.cron("paused", a.workflow("wf"), EVERY_10S, null, null);
        a.service.pause(id);
        Instant cursor = a.cursor(id);
        Map<String, Object> result = a.service.fire(id, new TriggerService.FireInput(a.json.tree("{\"extra\": 1}")));
        @SuppressWarnings("unchecked")
        Map<String, Object> firing = (Map<String, Object>) result.get("firing");
        assertThat(firing).containsEntry("source", "MANUAL").containsEntry("outcome", "STARTED")
                .containsEntry("scheduledFor", null).containsEntry("leaderEpoch", null);
        @SuppressWarnings("unchecked")
        Map<String, Object> run = (Map<String, Object>) result.get("run");
        assertThat(run).containsEntry("state", "RUNNING");
        JsonNode params = a.json.tree(a.jdbc.queryForObject("SELECT params::text FROM run WHERE id = ?", String.class,
                run.get("id")));
        assertThat(params.path("extra").asInt()).isEqualTo(1);
        assertThat(a.cursor(id)).isEqualTo(cursor);
        assertThat(a.jdbc.queryForObject("SELECT enabled FROM trigger_def WHERE id = ?", Boolean.class, id)).isFalse();
    }

    @Test
    void fireNowRacingADueSlotGivesOneManualAndOneScheduledRun() {
        String wf = a.workflow("wf");
        CronSchedule yearly = CronSchedule.parse(YEARLY, "UTC");
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            ids.add(a.cron("race" + i, wf, YEARLY, null, null));
        }
        for (UUID id : ids) {
            Instant slot = a.dbNow().minusSeconds(2);
            a.cursor(id, slot);
            TriggerScheduleIT.together(() -> (Object) a.firing.scheduleUnit(id, 1),
                    () -> (Object) b.service.fire(id, null));
            // A unit that found the row locked by the fire-now (SKIP LOCKED) is the next pass's work.
            a.loop.runPass(() -> true, 1);
            List<Map<String, Object>> rows = a.firings(id);
            assertThat(rows).extracting(r -> r.get("source")).containsExactlyInAnyOrder("MANUAL", "SCHEDULE");
            assertThat(rows).allSatisfy(r -> assertThat(r.get("run_id")).isNotNull());
            assertThat(a.cursor(id)).isEqualTo(yearly.next(slot));
        }
        assertThat(a.runs()).isEqualTo(100L);
    }

    // ---- Test 10 ----

    private TriggerInput input(String name, String expression, String policy, boolean enabled, String params) {
        return new TriggerInput(name, "CRON", enabled, null, new WorkflowInput("wf", null),
                params == null ? null : a.json.tree(params), new CronInput(expression, "UTC", policy, null), null);
    }

    @Test
    void editsThatKeepTheScheduleNeitherMoveTheCursorNorDropADueSlot() {
        a.workflow("wf");
        UUID id = a.cron("keep", "wf", EVERY_10S, null, null);
        long changed = a.events("trigger.changed", id);
        Instant slot = a.dbNow().minusSeconds(3);
        a.cursor(id, slot);
        a.service.update(id, input("renamed", EVERY_10S, null, true, null));
        a.service.update(id, input("renamed", EVERY_10S, null, true, "{\"region\": \"eu\"}"));
        a.service.update(id, input("renamed", EVERY_10S, "SKIP", true, "{\"region\": \"eu\"}"));
        assertThat(a.events("trigger.changed", id)).isEqualTo(changed + 3);
        a.service.resume(id);
        a.service.update(id, input("renamed", EVERY_10S, "SKIP", true, "{\"region\": \"eu\"}"));
        assertThat(a.events("trigger.changed", id)).as("no event without a real change").isEqualTo(changed + 3);
        assertThat(a.cursor(id)).isEqualTo(slot);
        a.firing.scheduleUnit(id, 1);
        assertThat(a.firings(id)).singleElement().satisfies(row -> {
            assertThat(ts(row.get("scheduled_for"))).isEqualTo(slot);
            assertThat(row).containsEntry("source", "SCHEDULE");
        });
        assertThat(a.events("trigger.fired", id)).isEqualTo(1);
        assertThat(a.events("trigger.changed", id)).as("a firing emits no trigger.changed").isEqualTo(changed + 3);
    }

    @Test
    void anExpressionChangeRecomputesAndWinsAgainstAnUnfiredOldSlot() {
        a.workflow("wf");
        UUID id = a.cron("edit-first", "wf", EVERY_10S, null, null);
        Instant slot = a.dbNow().minusSeconds(3);
        a.cursor(id, slot);
        a.service.update(id, input("edit-first", "*/15 * * * * *", null, true, null));
        Instant recomputed = a.cursor(id);
        assertThat(recomputed).isAfter(a.dbNow().minusSeconds(1));
        assertThat(recomputed.getEpochSecond() % 15).isZero();
        a.firing.scheduleUnit(id, 1);
        assertThat(a.firings(id)).as("the old schedule's slot is not fired").isEmpty();
    }

    @Test
    void aUnitThatCommitsFirstFiresTheOldSlotThenTheEditRecomputes() {
        a.workflow("wf");
        UUID id = a.cron("unit-first", "wf", EVERY_10S, null, null);
        Instant slot = a.dbNow().minusSeconds(3);
        a.cursor(id, slot);
        // The unit holds the row; the edit waits for it and recomputes afterwards.
        CompletableFuture<Object> edit = new CompletableFuture<>();
        a.firing.setHooks(new Hooks() {
            @Override
            public void afterRunCreation(UUID triggerId, TransactionStatus outer) {
                CompletableFuture.runAsync(() -> {
                    try {
                        edit.complete(b.service.update(id, input("unit-first", "*/15 * * * * *", null, true, null)));
                    } catch (RuntimeException e) {
                        edit.complete(e);
                    }
                });
                TriggerScheduleIT.sleep(500);
                assertThat(edit).isNotDone();
            }
        });
        a.firing.scheduleUnit(id, 1);
        assertThat(edit.join()).isInstanceOf(Map.class);
        assertThat(a.firings(id)).singleElement().satisfies(row -> assertThat(ts(row.get("scheduled_for")))
                .isEqualTo(slot));
        assertThat(a.cursor(id).getEpochSecond() % 15).isZero();
        assertThat(a.cursor(id)).isAfter(slot);
    }

    @Test
    void pausedTimeIsNotCaughtUpAndChangesEmitOneEventEach() {
        a.workflow("wf");
        UUID id = a.cron("pause", "wf", EVERY_10S, "RUN_ALL", 100);
        long changed = a.events("trigger.changed", id);
        a.service.pause(id);
        a.service.pause(id);
        assertThat(a.events("trigger.changed", id)).isEqualTo(changed + 1);
        a.cursor(id, a.dbNow().minusSeconds(3600));
        a.service.resume(id);
        a.service.resume(id);
        assertThat(a.events("trigger.changed", id)).isEqualTo(changed + 2);
        assertThat(a.cursor(id)).isAfter(a.dbNow().minusSeconds(1));
        a.loop.runPass(() -> true, 1);
        assertThat(a.firings(id)).isEmpty();
        List<String> changes = a.jdbc.queryForList("SELECT payload::jsonb ->> 'change' FROM event_outbox WHERE "
                + "payload::jsonb ->> 'type' = 'trigger.changed' AND payload::jsonb ->> 'triggerId' = ? ORDER BY id",
                String.class, id.toString());
        assertThat(changes).containsExactly("created", "paused", "resumed");
    }
}
