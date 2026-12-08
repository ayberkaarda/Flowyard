package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import dev.flowyard.api.scheduler.ExecutionSweeper;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;

/** The safety sweep repairs promotions, upstream failures and run completion that a worker missed. */
class ExecutionSweeperIT extends PostgresIT {

    @Autowired
    private ExecutionSweeper sweeper;

    @Autowired
    private JdbcTemplate jdbc;

    private UUID startDiamond() {
        String name = uniqueName("sweep");
        assertThat(postJson("/workflows", """
                {"name": "%s", "tasks": [
                  {"key": "a", "handler": "echo"},
                  {"key": "b", "handler": "echo", "dependsOn": ["a"]},
                  {"key": "c", "handler": "echo", "dependsOn": ["a"]},
                  {"key": "d", "handler": "echo", "dependsOn": ["b", "c"]}
                ]}""".formatted(name)).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString(json(postJson("/workflows/" + name + "/runs", "{}")).path("id").asText());
    }

    /** Simulates a worker that changed the task but crashed before promotion/completion. */
    private void setState(UUID runId, String key, String state) {
        jdbc.update("UPDATE task_instance SET state = ? WHERE run_id = ? AND task_key = ?", state, runId, key);
    }

    private Map<String, String> states(UUID runId) {
        Map<String, String> states = new LinkedHashMap<>();
        jdbc.query("SELECT task_key, state FROM task_instance WHERE run_id = ? ORDER BY task_key",
                rs -> {
                    states.put(rs.getString(1), rs.getString(2));
                }, runId);
        return states;
    }

    private String runState(UUID runId) {
        return jdbc.queryForObject("SELECT state FROM run WHERE id = ?", String.class, runId);
    }

    @Test
    void sweepPromotesChildrenOnlyWhenAllParentsSucceededAndFinishesTheRun() {
        UUID runId = startDiamond();
        setState(runId, "a", "SUCCEEDED");

        sweeper.sweep();
        assertThat(states(runId)).containsEntry("b", "READY").containsEntry("c", "READY")
                .containsEntry("d", "PENDING");

        setState(runId, "b", "SUCCEEDED");
        sweeper.sweep();
        assertThat(states(runId)).containsEntry("d", "PENDING");

        setState(runId, "c", "SUCCEEDED");
        sweeper.sweep();
        assertThat(states(runId)).containsEntry("d", "READY");
        assertThat(runState(runId)).isEqualTo("RUNNING");

        setState(runId, "d", "SUCCEEDED");
        sweeper.sweep();
        assertThat(runState(runId)).isEqualTo("SUCCEEDED");
        assertThat(jdbc.queryForObject("SELECT finished_at IS NOT NULL FROM run WHERE id = ?", Boolean.class, runId))
                .isTrue();

        // Idempotent: a second pass over a finished run changes nothing.
        String before = jdbc.queryForObject("SELECT finished_at::text FROM run WHERE id = ?", String.class, runId);
        sweeper.sweep();
        assertThat(jdbc.queryForObject("SELECT finished_at::text FROM run WHERE id = ?", String.class, runId))
                .isEqualTo(before);
    }

    @Test
    void sweepPropagatesUpstreamFailureAndFailsTheRun() {
        UUID runId = startDiamond();
        setState(runId, "a", "SUCCEEDED");
        setState(runId, "b", "DEAD");
        setState(runId, "c", "READY");

        sweeper.sweep();

        assertThat(states(runId)).containsEntry("b", "DEAD").containsEntry("c", "READY")
                .containsEntry("d", "UPSTREAM_FAILED");
        assertThat(runState(runId)).isEqualTo("FAILED");
    }
}
