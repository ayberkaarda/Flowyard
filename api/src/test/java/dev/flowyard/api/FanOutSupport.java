package dev.flowyard.api;

import dev.flowyard.worker.exec.ClaimedTask;
import dev.flowyard.worker.exec.TaskStore;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Completes one task of a run with the worker's own store (ADR 0006 materialisation included) without a claim loop:
 * the task is leased directly, so tasks of other tests in the shared database are never touched.
 */
final class FanOutSupport {

    private FanOutSupport() {
    }

    /** Leases the READY task {@code key} of the run and stores its success with {@code outputJson}. */
    static boolean complete(DataSource dataSource, UUID runId, String key, String outputJson) {
        JdbcClient jdbc = JdbcClient.create(dataSource);
        Map<String, Object> row = jdbc.sql("""
                        UPDATE task_instance
                        SET state = 'RUNNING', attempt = attempt + 1, lease_token = gen_random_uuid(),
                            lease_until = now() + interval '5 minutes', worker_id = 'api-test', updated_at = now()
                        WHERE run_id = :runId AND task_key = :key AND state = 'READY'
                        RETURNING id, task_key, handler, attempt, max_attempts, lease_token, idempotency_key,
                                  fan_out::text AS fan_out, fan_in::text AS fan_in""")
                .param("runId", runId)
                .param("key", key)
                .query().singleRow();
        ClaimedTask task = new ClaimedTask((UUID) row.get("id"), runId, key, (String) row.get("handler"),
                ((Number) row.get("attempt")).intValue(), ((Number) row.get("max_attempts")).intValue(),
                (UUID) row.get("lease_token"), (String) row.get("idempotency_key"), null, null, 60_000, 0, 0, null,
                (String) row.get("fan_out"), (String) row.get("fan_in"));
        TaskStore store = new TaskStore(jdbc, new TransactionTemplate(new DataSourceTransactionManager(dataSource)));
        return store.succeed(task, outputJson);
    }
}
