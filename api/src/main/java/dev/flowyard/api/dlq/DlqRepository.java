package dev.flowyard.api.dlq;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Read side of the dead-letter queue. */
@Repository
public class DlqRepository {

    public record DeadLetterRow(UUID taskId, String taskKey, String handler, UUID runId, String runState,
            String workflowName, int workflowVersion, String reason, String lastError, int attempts,
            int maxAttempts, OffsetDateTime movedAt) {
    }

    private final JdbcClient jdbc;

    public DlqRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Newest dead letters first. */
    public List<DeadLetterRow> list(int limit, long offset) {
        return jdbc.sql("""
                        SELECT d.task_instance_id AS task_id, t.task_key, t.handler, t.run_id, r.state AS run_state,
                               w.name AS workflow_name, w.version AS workflow_version, d.reason, d.last_error,
                               d.attempts, t.max_attempts, d.moved_at
                        FROM dead_letter d
                        JOIN task_instance t ON t.id = d.task_instance_id
                        JOIN run r ON r.id = t.run_id
                        JOIN workflow_def w ON w.id = r.workflow_def_id
                        ORDER BY d.moved_at DESC, d.task_instance_id
                        LIMIT :limit OFFSET :offset""")
                .param("limit", limit)
                .param("offset", offset)
                .query(DeadLetterRow.class)
                .list();
    }

    public long count() {
        return jdbc.sql("SELECT count(*) FROM dead_letter").query(Long.class).single();
    }
}
