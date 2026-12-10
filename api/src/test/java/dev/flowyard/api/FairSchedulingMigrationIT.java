package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.flowyard.api.history.HistoryDb;
import dev.flowyard.common.execution.ExecutionSql;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Migration V15 (ADR 0010, tests 13 and 17): live rows from before it are claimed under {@code default}, rows inserted
 * by code that does not know the columns get them from the run or the definition, the {@code NOT VALID} checks reject
 * bad new rows, and a pre-built {@code ix_task_instance_ready_fair} is kept when valid and stops the migration when not.
 */
class FairSchedulingMigrationIT {

    @Test
    void liveRowsMigrateAndOldInsertShapesGetTheirKeysFromTheRunOrTheDefinition() {
        try (HistoryDb db = HistoryDb.create("14")) {
            JdbcTemplate jdbc = db.jdbc;
            UUID defId = UUID.randomUUID();
            UUID runId = UUID.randomUUID();
            jdbc.update("INSERT INTO workflow_def (id, name, version, definition) VALUES (?, 'legacy', 1, "
                    + "'{\"scheduling\": {\"tenant\": \"from-def\", \"priority\": 8}}'::jsonb)", defId);
            jdbc.update("INSERT INTO run (id, workflow_def_id, state) VALUES (?, ?, 'RUNNING')", runId, defId);
            jdbc.update("INSERT INTO task_instance (run_id, task_key, handler, state) VALUES "
                    + "(?, 'ready', 'echo', 'READY'), (?, 'dead', 'echo', 'DEAD')", runId, runId);
            jdbc.update("INSERT INTO task_instance (run_id, task_key, handler, state, available_at) VALUES "
                    + "(?, 'retry', 'echo', 'READY', now() + interval '1 hour')", runId);
            jdbc.update("INSERT INTO task_instance (run_id, task_key, handler, state, worker_id, lease_token, "
                    + "lease_until, attempt) VALUES (?, 'running', 'echo', 'RUNNING', 'w', gen_random_uuid(), "
                    + "now() + interval '1 hour', 1)", runId);

            db.migrate();

            assertThat(jdbc.queryForList("SELECT DISTINCT tenant || ':' || priority FROM task_instance "
                    + "WHERE run_id = ?", String.class, runId)).containsExactly("default:5");
            assertThat(jdbc.queryForObject("SELECT tenant FROM run WHERE id = ?", String.class, runId))
                    .isEqualTo("default");
            // The old row is claimed by the fair claim under 'default'; the delayed retry is not available.
            List<Map<String, Object>> claimed = db.client.sql(ExecutionSql.CLAIM_FAIR)
                    .param("workerId", "w2").param("leaseMillis", 30_000).param("limit", 4).param("slack", 16)
                    .param("maxTenants", 64).param("startKey", "").query().listOfRows();
            assertThat(claimed).hasSize(1);
            assertThat(claimed.get(0)).containsEntry("task_key", "ready").containsEntry("tenant", "default");
            // The dead row can go back to READY (what a dead-letter requeue writes) and keeps its keys.
            jdbc.update("UPDATE task_instance SET state = 'READY', attempt = 0, available_at = now() "
                    + "WHERE run_id = ? AND task_key = 'dead'", runId);
            assertThat(jdbc.queryForObject("SELECT tenant FROM task_instance WHERE run_id = ? AND task_key = 'dead'",
                    String.class, runId)).isEqualTo("default");

            // Upgrade window: a run insert without the columns (the old RunRepository) takes the definition's values,
            // a definition without a block the workflow name and 5; task inserts without them take the run's.
            UUID newRun = UUID.randomUUID();
            jdbc.update("INSERT INTO run (id, workflow_def_id, state) VALUES (?, ?, 'RUNNING')", newRun, defId);
            assertThat(jdbc.queryForObject("SELECT tenant || ':' || priority FROM run WHERE id = ?", String.class,
                    newRun)).isEqualTo("from-def:8");
            UUID plainDef = UUID.randomUUID();
            UUID plainRun = UUID.randomUUID();
            jdbc.update("INSERT INTO workflow_def (id, name, version, definition) VALUES (?, 'plain-wf', 1, "
                    + "'{}'::jsonb)", plainDef);
            jdbc.update("INSERT INTO run (id, workflow_def_id, state, priority) VALUES (?, ?, 'RUNNING', 2)",
                    plainRun, plainDef);
            assertThat(jdbc.queryForObject("SELECT tenant || ':' || priority FROM run WHERE id = ?", String.class,
                    plainRun)).isEqualTo("plain-wf:2");
            jdbc.update("INSERT INTO task_instance (run_id, task_key, handler, state, worker_id, lease_token, "
                    + "lease_until, attempt) VALUES (?, 'src', 'echo', 'RUNNING', 'w', gen_random_uuid(), "
                    + "now() + interval '1 hour', 1)", newRun);
            assertThat(jdbc.queryForObject("SELECT tenant || ':' || priority FROM task_instance WHERE run_id = ?",
                    String.class, newRun)).isEqualTo("from-def:8");
            // The fan-out insert of a worker from before the upgrade (without the two columns).
            UUID source = jdbc.queryForObject("SELECT id FROM task_instance WHERE run_id = ?", UUID.class, newRun);
            String oldFanOut = ExecutionSql.INSERT_FAN_OUT_TASKS
                    .replace(", tenant, priority)", ")").replace(", s.tenant, s.priority", "");
            assertThat(oldFanOut).doesNotContain("tenant");
            db.client.sql(oldFanOut).param("sourceId", source)
                    .param("children", "[{\"idx\": 0, \"task_key\": \"c[0]\", \"idempotency_key\": \"i\", "
                            + "\"input\": {}}]")
                    .param("handler", "echo").param("maxAttempts", 1).param("backoffMillis", 0)
                    .param("maxBackoffMillis", 0).param("timeoutMillis", 1000).param("fanOutKey", "c").update();
            assertThat(jdbc.queryForObject("SELECT tenant || ':' || priority FROM task_instance WHERE run_id = ? "
                    + "AND task_key = 'c[0]'", String.class, newRun)).isEqualTo("from-def:8");

            // The NOT VALID checks hold for new rows.
            assertThatThrownBy(() -> jdbc.update("INSERT INTO run (id, workflow_def_id, state, tenant, priority) "
                    + "VALUES (gen_random_uuid(), ?, 'RUNNING', 'x', 12)", defId))
                    .hasMessageContaining("ck_run_priority");
            assertThatThrownBy(() -> jdbc.update("INSERT INTO run (id, workflow_def_id, state, tenant, priority) "
                    + "VALUES (gen_random_uuid(), ?, 'RUNNING', 'bad key', 1)", defId))
                    .hasMessageContaining("ck_run_tenant");
            assertThatThrownBy(() -> jdbc.update("INSERT INTO task_instance (run_id, task_key, handler, state, "
                    + "tenant, priority) VALUES (?, 'neg', 'echo', 'READY', 'x', -1)", newRun))
                    .hasMessageContaining("ck_task_instance_priority");
            // The runtime role can use the new tables.
            jdbc.update("INSERT INTO scheduling_tenant (tenant, weight) VALUES ('legacy', 2)");
            jdbc.update("INSERT INTO scheduling_sample (ts, tenant, weight, running, available, delayed, "
                    + "available_by_priority) VALUES (now(), 'legacy', 2, 0, 0, 0, '{}')");
        }
    }

    @Test
    void aValidPreBuiltIndexIsKeptAndAnInvalidOneStopsTheMigration() {
        try (HistoryDb db = HistoryDb.create("14")) {
            JdbcTemplate admin = db.admin();
            // Stands for an index built CONCURRENTLY before the upgrade (any definition: the name is what counts).
            admin.execute("CREATE INDEX ix_task_instance_ready_fair ON task_instance (available_at) "
                    + "WHERE state = 'READY'");
            db.migrate();
            assertThat(admin.queryForObject("SELECT indexdef FROM pg_indexes WHERE indexname = "
                    + "'ix_task_instance_ready_fair'", String.class)).contains("(available_at)");
        }
        try (HistoryDb db = HistoryDb.create("14")) {
            JdbcTemplate admin = db.admin();
            admin.execute("CREATE INDEX ix_task_instance_ready_fair ON task_instance (available_at) "
                    + "WHERE state = 'READY'");
            // What a failed CREATE INDEX CONCURRENTLY leaves behind.
            admin.update("UPDATE pg_index SET indisvalid = false WHERE indexrelid = "
                    + "'ix_task_instance_ready_fair'::regclass");
            assertThatThrownBy(db::migrate).hasStackTraceContaining(
                    "ix_task_instance_ready_fair exists but is invalid; drop it and migrate again");
            assertThat(admin.queryForObject("SELECT count(*) FROM flyway_schema_history WHERE version = '15' "
                    + "AND success", Long.class)).isZero();
        }
    }
}
