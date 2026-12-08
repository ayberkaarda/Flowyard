package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

import dev.flowyard.api.run.RunRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/** Run creation writes run, tasks and edges in one transaction: a late failure leaves nothing behind. */
class RunAtomicityIT extends PostgresIT {

    @MockitoSpyBean
    private RunRepository runs;

    @Autowired
    private JdbcTemplate jdbc;

    @AfterEach
    void resetSpy() {
        reset(runs);
    }

    @Test
    void failureAfterTaskInsertRollsBackTheWholeRun() {
        String name = uniqueName("atomic");
        assertThat(postJson("/workflows", """
                {"name": "%s", "tasks": [
                  {"key": "a", "handler": "echo", "idempotencyKey": "{workflow}:{taskKey}"},
                  {"key": "b", "handler": "echo", "dependsOn": ["a"], "idempotencyKey": "{workflow}:{taskKey}"}
                ]}""".formatted(name)).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        doThrow(new IllegalStateException("simulated failure")).when(runs).insertEdges(any(), any());

        ResponseEntity<String> response = postJson("/workflows/" + name + "/runs", "{}");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(response.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        assertThat(json(response).path("detail").asText()).isEqualTo("the request could not be processed");
        assertThat(response.getBody()).doesNotContain("simulated", "IllegalStateException");

        Integer runRows = jdbc.queryForObject("""
                SELECT count(*) FROM run r JOIN workflow_def d ON d.id = r.workflow_def_id WHERE d.name = ?""",
                Integer.class, name);
        Integer taskRows = jdbc.queryForObject(
                "SELECT count(*) FROM task_instance WHERE idempotency_key LIKE ?", Integer.class, name + ":%");
        assertThat(runRows).isZero();
        assertThat(taskRows).isZero();
    }
}
