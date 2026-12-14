package dev.flowyard.worker.exec;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.flowyard.common.execution.AttemptFailures;
import dev.flowyard.common.execution.AttemptFailures.FailedAttempt;
import dev.flowyard.common.execution.AttemptFailures.Outcome;
import dev.flowyard.common.execution.ExecutionSql;
import dev.flowyard.common.execution.FailureKind;
import dev.flowyard.common.workflow.FanInSpec;
import dev.flowyard.common.workflow.FanOutSpec;
import dev.flowyard.worker.exec.FanOutPlanner.Plan;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Database side of task execution: claim, heartbeat, fenced completion and task logs. Every write after the claim
 * is fenced with {@code id AND lease_token} (and {@code state = 'RUNNING'} for state changes); a {@code false}
 * result means the lease was lost and nothing was written.
 */
public class TaskStore {

    private static final Logger log = LoggerFactory.getLogger(TaskStore.class);

    private static final int WRITE_ATTEMPTS = 3;

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final AttemptFailures failures;
    private final ObjectMapper mapper = new ObjectMapper();
    private final FanOutPlanner planner = new FanOutPlanner(mapper);

    public TaskStore(JdbcClient jdbc, TransactionTemplate tx, AttemptFailures failures) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.failures = failures;
    }

    /** Store with an unseeded backoff jitter source. */
    public TaskStore(JdbcClient jdbc, TransactionTemplate tx) {
        this(jdbc, tx, new AttemptFailures(jdbc, new Random()));
    }

    /**
     * Claims up to {@code limit} READY tasks for {@code workerId} with a lease of {@code lease}, oldest first
     * ({@link ExecutionSql#CLAIM}: the {@code fifo} policy, and the fair policy's backstop).
     */
    public List<ClaimedTask> claim(String workerId, int limit, Duration lease) {
        return jdbc.sql(ExecutionSql.CLAIM)
                .param("workerId", workerId)
                .param("leaseMillis", lease.toMillis())
                .param("limit", limit)
                .query(CLAIMED)
                .list();
    }

    /**
     * Claims up to {@code limit} READY tasks of one lane, oldest first ({@link ExecutionSql#CLAIM_LANE}): used while
     * that lane is the only open one, where it takes the fair claim's rows.
     */
    public List<ClaimedTask> claimLane(String workerId, int limit, Duration lease, String tenant, int priority) {
        return jdbc.sql(ExecutionSql.CLAIM_LANE_CALL)
                .param("workerId", workerId)
                .param("leaseMillis", lease.toMillis())
                .param("limit", limit)
                .param("tenant", tenant)
                .param("priority", priority)
                .query(CLAIMED)
                .list();
    }

    /**
     * What one fair claim returned: the claimed tasks and the statistics of its walk ({@link ExecutionSql#CLAIM_FAIR}).
     * {@code openLanes}: walked lanes with an available row; {@code walkCapped}: more tenants exist beyond the walk;
     * {@code tailFull}: more available rows may exist beyond the ranked ones (so a backstop can find some);
     * {@code walkEnd}: the last tenant walked (null when nothing is READY).
     */
    public record FairClaim(List<ClaimedTask> tasks, int openLanes, boolean walkCapped, boolean tailFull,
            String walkEnd) {

        /** A claim of these tasks with statistics that change nothing in the loop (tests). */
        public static FairClaim of(List<ClaimedTask> tasks) {
            return new FairClaim(tasks, 2, false, false, null);
        }
    }

    /**
     * Claims up to {@code limit} READY tasks by weighted fair share between tenants ({@link ExecutionSql#CLAIM_FAIR},
     * ADR 0010). {@code slack}: fair candidates beyond the limit and rows of the first-in, first-out tail beyond it;
     * {@code maxTenants}: tenants walked; {@code startKey}: the tenant to start the walk at (empty for the first).
     */
    public FairClaim claimFair(String workerId, int limit, Duration lease, int slack, int maxTenants,
            String startKey) {
        List<ClaimedTask> tasks = new java.util.ArrayList<>();
        Object[] stats = new Object[4];
        // One call of the function that holds the statement with a generic plan (V16): with the default plan cache
        // mode PostgreSQL kept choosing a custom plan for every execution, and planning the walk cost more than
        // running it.
        claimFairStatement(workerId, limit, lease, slack, maxTenants, startKey, tasks, stats);
        return new FairClaim(tasks, stats[0] == null ? 0 : ((Number) stats[0]).intValue(),
                Boolean.TRUE.equals(stats[1]), Boolean.TRUE.equals(stats[2]), (String) stats[3]);
    }

    private void claimFairStatement(String workerId, int limit, Duration lease, int slack, int maxTenants,
            String startKey, List<ClaimedTask> tasks, Object[] stats) {
        jdbc.sql(ExecutionSql.CLAIM_FAIR_CALL)
                .param("workerId", workerId)
                .param("leaseMillis", lease.toMillis())
                .param("limit", limit)
                .param("slack", slack)
                .param("maxTenants", maxTenants)
                .param("startKey", startKey == null ? "" : startKey)
                .query((org.springframework.jdbc.core.RowCallbackHandler) rs -> {
                    stats[0] = rs.getLong("open_lanes");
                    stats[1] = rs.getBoolean("walk_capped");
                    stats[2] = rs.getBoolean("tail_full");
                    stats[3] = rs.getString("walk_end");
                    if (rs.getObject("id") != null) {
                        tasks.add(CLAIMED.mapRow(rs, tasks.size()));
                    }
                });
    }

    /** Rows of both claims; the scheduling columns only exist in the fair claim's result. */
    private static final org.springframework.jdbc.core.RowMapper<ClaimedTask> CLAIMED = (rs, row) -> {
        boolean fair = rs.getMetaData().getColumnCount() > 16;
        Integer priority = fair ? rs.getInt("priority") : null;
        return new ClaimedTask(rs.getObject("id", UUID.class), rs.getObject("run_id", UUID.class),
                rs.getString("task_key"), rs.getString("handler"), rs.getInt("attempt"), rs.getInt("max_attempts"),
                rs.getObject("lease_token", UUID.class), rs.getString("idempotency_key"), rs.getString("input"),
                rs.getString("params"), rs.getLong("timeout_millis"), rs.getInt("releases"),
                rs.getLong("queue_wait_millis"), rs.getString("trace_parent"), rs.getString("fan_out"),
                rs.getString("fan_in"), fair ? rs.getString("tenant") : null, priority,
                fair && rs.getBoolean("from_tail"));
    };

    /** Extends the lease to {@code now() + lease}; {@code false} when the lease was lost. */
    public boolean heartbeat(ClaimedTask task, Duration lease) {
        return jdbc.sql(ExecutionSql.RENEW_LEASE)
                .param("id", task.id())
                .param("leaseToken", task.leaseToken())
                .param("leaseMillis", lease.toMillis())
                .update() == 1;
    }

    /**
     * Plans the children of a fan-out source from its output (ADR 0006, step 0, before any transaction); an empty
     * list for a task without fan-out. Throws {@link FanOutPlanner.FanOutException} when the output does not yield a
     * valid child list: the attempt fails.
     */
    public List<Plan> plan(ClaimedTask task, String outputJson) {
        return task.fanOut() == null ? List.of() : planner.plan(task.fanOut(), outputJson);
    }

    /**
     * Stores the output and promotes the children; for a fan-out source the children are planned here first (see
     * {@link #succeed(ClaimedTask, String, List)}).
     */
    public boolean succeed(ClaimedTask task, String outputJson) {
        return succeed(task, outputJson, plan(task, outputJson));
    }

    /**
     * Stores the output and promotes the children whose parents have all succeeded, in one transaction (ADR 0004):
     * it locks the task's own row and its direct children in ascending id, writes the fenced success, then promotes
     * in a separate statement whose snapshot postdates the child locks. A task without a fan-out takes no run lock.
     *
     * <p>A fan-out source ({@code fanOut != null}) materialises its fan-outs in the same transaction (ADR 0006): the
     * run lock first, then the completion lock, the fenced success with {@code fan_out_expanded_at}, per fan-out the
     * children (READY), their edges, one {@code run.graph_extended} outbox row and a log line, then the promotion,
     * which sees the new edges. All of it commits together or not at all.
     *
     * <p>After the transaction, the run is finished in its own statement when every task has succeeded
     * ({@link #finishRunAfterCompletion}); that check is skipped only when this task has a static child or created
     * at least one, which cannot have succeeded yet.
     */
    public boolean succeed(ClaimedTask task, String outputJson, List<Plan> plans) {
        boolean materialises = task.fanOut() != null;
        if (materialises && plans.size() != planner.specs(task.fanOut()).size()) {
            throw new IllegalArgumentException("task " + task.taskKey() + " has " + planner.specs(task.fanOut()).size()
                    + " fan-out(s) but " + plans.size() + " plan(s) were given");
        }
        boolean[] hasChildren = {false};
        boolean succeeded;
        try {
            succeeded = withRetry(() -> Boolean.TRUE.equals(tx.execute(status -> {
                if (materialises) {
                    // ADR 0006: the only completion that adds rows takes the run row first, holding no task row.
                    jdbc.sql(ExecutionSql.LOCK_RUN).param("runId", task.runId()).query().listOfRows();
                }
                int locked = jdbc.sql(ExecutionSql.LOCK_COMPLETION)
                        .param("runId", task.runId())
                        .param("id", task.id())
                        .param("taskKey", task.taskKey())
                        .query().listOfRows().size();
                int updated = jdbc.sql(materialises ? ExecutionSql.COMPLETE_SUCCEEDED_FAN_OUT
                                : ExecutionSql.COMPLETE_SUCCEEDED)
                        .param("id", task.id())
                        .param("leaseToken", task.leaseToken())
                        .param("output", outputJson)
                        .update();
                if (updated == 0) {
                    status.setRollbackOnly();
                    return false;
                }
                int created = 0;
                for (Plan plan : plans) {
                    created += materialise(task, plan);
                }
                hasChildren[0] = locked > 1 || created > 0;
                int promoted = jdbc.sql(ExecutionSql.PROMOTE_CHILDREN)
                        .param("runId", task.runId())
                        .param("taskKey", task.taskKey())
                        .update();
                completing(task, promoted + created);
                return true;
            })));
        } catch (DataAccessResourceFailureException | CannotCreateTransactionException e) {
            // The database is unreachable or no connection is free: a check now would only wait for it too; the sweep finishes the run.
            throw e;
        } catch (RuntimeException e) {
            // The transaction reached the database and failed; whether an earlier try committed is unknown.
            finishRunAfterCompletion(task.runId());
            throw e;
        }
        if (!(succeeded && hasChildren[0])) {
            finishRunAfterCompletion(task.runId());
        }
        return succeeded;
    }

    /** Step 4 of ADR 0006 for one fan-out: children, edges, event, log line. Returns the children created. */
    private int materialise(ClaimedTask task, Plan plan) {
        FanOutSpec spec = plan.spec();
        int created = jdbc.sql(ExecutionSql.INSERT_FAN_OUT_TASKS)
                .param("sourceId", task.id())
                .param("children", planner.childrenJson(plan))
                .param("handler", spec.handler())
                .param("maxAttempts", spec.maxAttempts())
                .param("backoffMillis", spec.backoffMillis())
                .param("maxBackoffMillis", spec.maxBackoffMillis())
                .param("timeoutMillis", spec.timeoutMillis())
                .param("fanOutKey", spec.key())
                .update();
        if (created != plan.children().size()) {
            throw new IllegalStateException("fan-out '" + spec.key() + "': " + created + " of "
                    + plan.children().size() + " tasks inserted");
        }
        jdbc.sql(ExecutionSql.INSERT_FAN_OUT_EDGES)
                .param("runId", task.runId())
                .param("sourceKey", task.taskKey())
                .param("fanOutKey", spec.key())
                .param("joins", textArray(spec.joins()))
                .update();
        jdbc.sql(ExecutionSql.INSERT_FAN_OUT_EVENT)
                .param("runId", task.runId())
                .param("fanOutKey", spec.key())
                .param("sourceKey", task.taskKey())
                .param("joins", json(spec.joins()))
                .param("handler", spec.handler())
                .param("maxAttempts", spec.maxAttempts())
                .update();
        jdbc.sql(ExecutionSql.INSERT_LOG_LOCKED)
                .param("taskId", task.id())
                .param("attempt", task.attempt())
                .param("level", "INFO")
                .param("message", "fan-out '" + spec.key() + "': " + created + (created == 1 ? " task" : " tasks")
                        + " created")
                .update();
        return created;
    }

    /**
     * The fan-in of a join ({@code TaskContext.fanIn}), loaded without locks when its attempt starts: the join is
     * RUNNING, so every child has succeeded and its output is final.
     */
    public ObjectNode loadFanIn(ClaimedTask task) {
        FanInSpec spec;
        try {
            spec = mapper.readerFor(FanInSpec.class).without(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                    .readValue(task.fanIn());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("stored fan-in is unreadable", e);
        }
        // The size is summed in the database first: outputs over the limit are never loaded into the worker.
        long bytes = jdbc.sql(ExecutionSql.FAN_IN_BYTES)
                .param("runId", task.runId())
                .param("keys", textArray(spec.keys()))
                .query(Long.class)
                .single();
        boolean truncated = bytes > spec.maxBytes();
        List<FanIn.ChildOutput> rows = truncated ? fanInReferences(task.runId(), spec.keys())
                : fanInOutputs(task.runId(), spec.keys());
        return FanIn.build(spec, rows, truncated, mapper);
    }

    /** The children of the fan-outs with their outputs; only called when they fit the join's limit. */
    List<FanIn.ChildOutput> fanInOutputs(UUID runId, List<String> keys) {
        return jdbc.sql(ExecutionSql.LOAD_FAN_IN).param("runId", runId).param("keys", textArray(keys))
                .query(FanIn.ChildOutput.class).list();
    }

    /** The children of the fan-outs without their outputs (a truncated fan-in). */
    List<FanIn.ChildOutput> fanInReferences(UUID runId, List<String> keys) {
        return jdbc.sql(ExecutionSql.LOAD_FAN_IN_REFERENCES).param("runId", runId).param("keys", textArray(keys))
                .query(FanIn.ChildOutput.class).list();
    }

    /** A PostgreSQL text array literal; keys are validated names, quoted anyway. */
    private static String textArray(List<String> values) {
        return values.stream().map(v -> "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"") + "\"")
                .collect(Collectors.joining(",", "{", "}"));
    }

    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Marks the run SUCCEEDED when every task has succeeded, in its own autocommit statement issued after the
     * completion transaction: the completion that commits last sees every other success here. Idempotent; retried
     * on transient errors and otherwise left to the safety sweep, so it never changes the completion's result.
     */
    void finishRunAfterCompletion(UUID runId) {
        try {
            withRetry(() -> jdbc.sql(ExecutionSql.FINISH_RUN_IF_SUCCEEDED).param("runId", runId).update() >= 0);
        } catch (RuntimeException e) {
            log.warn("Could not check whether run {} finished; the safety sweep will: {}", runId, e.getMessage());
        }
    }

    /**
     * Records a failed attempt with the shared retry policy ({@link AttemptFailures}): a retry after backoff, or
     * DEAD plus dead letter when no attempts are left. {@link AttemptFailures.Result#LEASE_LOST} means nothing was
     * written.
     */
    public Outcome fail(ClaimedTask task, FailureKind kind, String error) {
        return withRetry(() -> tx.execute(status -> {
            Outcome outcome = failures.record(
                    new FailedAttempt(task.runId(), task.id(), task.leaseToken()), kind, error, false);
            if (outcome.result() != AttemptFailures.Result.LEASE_LOST) {
                failing(task, outcome);
            }
            return outcome;
        }));
    }

    /**
     * Called inside the completion transaction of {@link #succeed}, after its last statement: what a subclass writes
     * here commits with the success or not at all, and an exception rolls both back. {@code readied} is the number of
     * tasks the completion made READY, the children of a fan-out included. A transaction that is retried calls this
     * again. Does nothing here.
     */
    protected void completing(ClaimedTask task, int readied) {
    }

    /**
     * Called inside the transaction of {@link #fail} once the failed attempt is recorded (not when the lease was
     * lost), under the same rules as {@link #completing}. Does nothing here.
     */
    protected void failing(ClaimedTask task, Outcome outcome) {
    }

    /**
     * Hands the task back as READY without spending an attempt (shutdown, a database outage while recording the
     * outcome, a claim that came back too late to run).
     */
    public boolean release(ClaimedTask task) {
        return withRetry(() -> jdbc.sql(ExecutionSql.RELEASE)
                .param("id", task.id())
                .param("leaseToken", task.leaseToken())
                .update() == 1);
    }

    /**
     * Hands the task back after its outcome could not be recorded because the database failed: the attempt is
     * taken back, {@code release_count} goes up and the task waits {@code delay} before it can run again.
     */
    public boolean releaseUnrecorded(ClaimedTask task, Duration delay) {
        return withRetry(() -> jdbc.sql(ExecutionSql.RELEASE_UNRECORDED)
                .param("id", task.id())
                .param("leaseToken", task.leaseToken())
                .param("delayMillis", delay.toMillis())
                .update() == 1);
    }

    /** Live leases held under {@code workerId}. */
    public long liveLeases(String workerId) {
        return jdbc.sql(ExecutionSql.LIVE_LEASES_OF_WORKER).param("workerId", workerId).query(Long.class).single();
    }

    /** Hands the task back as READY and keeps the attempt counted: it failed, but the failure could not be stored. */
    public boolean releaseCounted(ClaimedTask task) {
        return withRetry(() -> jdbc.sql(ExecutionSql.RELEASE_COUNTED)
                .param("id", task.id())
                .param("leaseToken", task.leaseToken())
                .update() == 1);
    }

    /**
     * Hands back every task leased to {@code workerId} that is not in {@code held}: claims that committed although
     * their reply never reached the worker. Returns the number of tasks handed back.
     */
    public int releaseUnknownClaims(String workerId, Collection<UUID> held) {
        String array = held.stream().map(UUID::toString).collect(Collectors.joining(",", "{", "}"));
        return jdbc.sql(ExecutionSql.RELEASE_UNKNOWN_CLAIMS)
                .param("workerId", workerId)
                .param("held", array)
                .update();
    }

    /**
     * Appends a line to the task log of the given attempt. Fenced by lease token and attempt; returns
     * {@code false} when the line was rejected because the lease is gone.
     */
    public boolean log(ClaimedTask task, String level, String message) {
        return withRetry(() -> jdbc.sql(ExecutionSql.INSERT_LOG)
                .param("taskId", task.id())
                .param("leaseToken", task.leaseToken())
                .param("attempt", task.attempt())
                .param("level", level)
                .param("message", AttemptFailures.storable(message))
                .update() == 1);
    }

    /** Whether the task was cancelled (its run was cancelled while the task was claimed or running). */
    public boolean isCancelled(ClaimedTask task) {
        return jdbc.sql("SELECT state = 'CANCELLED' FROM task_instance WHERE id = :id")
                .param("id", task.id())
                .query(Boolean.class)
                .optional()
                .orElse(false);
    }

    /**
     * Retries transient failures (deadlock, serialization, connection loss). Safe because writes are fenced: a
     * retry after an unseen commit finds the lease gone and reports that nothing was written.
     */
    private static boolean withRetry(BooleanSupplier write) {
        return withRetry((Supplier<Boolean>) write::getAsBoolean);
    }

    private static <T> T withRetry(Supplier<T> write) {
        for (int attempt = 1; ; attempt++) {
            try {
                return write.get();
            } catch (TransientDataAccessException e) {
                if (attempt >= WRITE_ATTEMPTS) {
                    throw e;
                }
            }
        }
    }
}
