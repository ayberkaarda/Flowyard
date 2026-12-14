package dev.flowyard.api.workerapi;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.flowyard.api.workerapi.LeaseReceipts.Batch;
import dev.flowyard.api.workerapi.RemoteTaskStore.Call;
import dev.flowyard.api.workerapi.SessionService.Session;
import dev.flowyard.api.workerapi.WorkerProblems.Problem;
import dev.flowyard.common.execution.AttemptFailures;
import dev.flowyard.common.execution.AttemptFailures.Outcome;
import dev.flowyard.common.execution.FailureKind;
import dev.flowyard.common.execution.LogText;
import dev.flowyard.worker.exec.ClaimStrategy;
import dev.flowyard.worker.exec.ClaimedTask;
import dev.flowyard.worker.exec.OutcomeRecorder;
import dev.flowyard.worker.exec.TaskStore;
import dev.flowyard.worker.exec.WorkerTelemetry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The protocol of the worker API (ADR 0012), executed with the Java worker's own code: {@link ClaimStrategy} for
 * claims, {@link OutcomeRecorder} and {@link TaskStore} for every outcome. Every task call starts with the binding
 * read (lease token issued to the calling session's worker id) and then runs the shared fenced statements; the
 * server decides lease length, deadlines, retries and the release bound. A call that was already answered is
 * recognised on any replica and answered again, marked as replayed ({@link LeaseReceipts}).
 */
public class WorkerApiService {

    private static final Logger log = LoggerFactory.getLogger(WorkerApiService.class);
    private static final int STRATEGIES = 10_000;
    private static final int LOG_COUNTERS = 100_000;
    /** Task log lines of an attempt that do not count against the credential's line rate. */
    static final int FREE_LOG_LINES = 10;
    /** Most lines a success carries into its own transaction, which holds the locks of the task and its children. */
    static final int MAX_LINES_WITH_SUCCESS = 10;

    /** Task-level results of the protocol. */
    public static final String SUCCEEDED = "succeeded";
    public static final String RETRY_SCHEDULED = "retry_scheduled";
    public static final String DEAD = "dead";
    public static final String RELEASED = "released";
    public static final String CANCELLED = "cancelled";
    public static final String LEASE_LOST = "lease_lost";

    /** A log line of a call. */
    public record LogLine(String level, String message) {
    }

    /** One lease of a heartbeat. */
    public record Lease(UUID taskId, UUID leaseToken) {
    }

    /** The answer to a task call. */
    public record TaskResult(String result, Boolean replayed, Long retryInMillis, Integer attempt, Integer maxAttempts,
            String error, Long recordMillis, Integer readied) {

        static TaskResult of(String result) {
            return new TaskResult(result, null, null, null, null, null, null, null);
        }

        /** Whether the call found nothing to record: the lease had ended before. */
        boolean nothingRecorded() {
            return LEASE_LOST.equals(result) || CANCELLED.equals(result);
        }
    }

    /** The answer to a claim. */
    public record ClaimResult(List<ObjectNode> tasks, List<Long> claimMillis, int tailRows, boolean fallback,
            boolean capped) {
    }

    /** The row of the binding read: everything the shared code needs, rebuilt per call. */
    record Bound(ClaimedTask task, String state, boolean overdue, boolean overdueWithGrace) {
    }

    /**
     * Class id of the per-credential claim lock, used nowhere else (the leader uses 1179408708, history 1179408712,
     * re-run keys 1179408722).
     */
    static final int CLAIM_LOCK_CLASS = 1179408730;
    /** Class id of the per-worker-id lock: held exclusively by its claims and by a change of its session. */
    static final int WORKER_LOCK_CLASS = 1179408731;
    /** How long a claim waits for its turn (holding no connection meanwhile) before it answers empty. */
    static final Duration CLAIM_WAIT = Duration.ofSeconds(2);
    /** How long a credential stays on the serialised path before a claim checks again whether it must. */
    static final Duration SERIALISED_FOR = Duration.ofSeconds(5);
    /** A claim transaction older than this is rolled back; a session counts as live for twice this beyond expiry. */
    static final Duration CLAIM_LIMIT = Duration.ofSeconds(30);

    private final JdbcClient jdbc;
    private final org.springframework.transaction.support.TransactionTemplate tx;
    private final LeaseReceipts receipts;
    private final RemoteTaskStore store;
    private final OutcomeRecorder outcomes;
    private final WorkerApiProperties properties;
    private final WorkerApiMetrics metrics;
    private final ObjectMapper mapper;
    private final ClaimSamples samples = new ClaimSamples();
    private final FailureCapture failures;
    private final Reconciliation reconciler;
    private final Map<String, Claimer> claimers = Collections.synchronizedMap(
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Claimer> eldest) {
                    return size() > STRATEGIES;
                }
            });
    private final Map<UUID, AtomicInteger> logLines = Collections.synchronizedMap(
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<UUID, AtomicInteger> eldest) {
                    return size() > LOG_COUNTERS;
                }
            });
    private final Set<UUID> fanInReads = ConcurrentHashMap.newKeySet();
    private final Map<String, ReentrantLock> credentialLocks = new ConcurrentHashMap<>();
    /** Until when ({@link System#nanoTime}) a credential's claims go straight to the serialised path. */
    private final Map<String, Long> serialised = new ConcurrentHashMap<>();
    /** Claim transactions at once on this replica: half the pool, so they cannot take all of it. */
    private final Semaphore claimSlots;
    private final Map<String, WorkerAuthFilter.TokenBucket> logRates = new ConcurrentHashMap<>();

    public WorkerApiService(WorkerApiDatabase database, WorkerApiProperties properties, ObjectMapper exactMapper,
            WorkerTelemetry telemetry, WorkerApiMetrics metrics) {
        this.metrics = metrics;
        this.jdbc = database.jdbc();
        this.tx = database.tx();
        this.receipts = new LeaseReceipts(database.jdbc());
        this.store = new RemoteTaskStore(database, receipts);
        this.properties = properties;
        this.claimSlots = new Semaphore(Math.max(1, properties.dbPoolSize() / 2), true);
        this.mapper = exactMapper;
        this.failures = new FailureCapture(telemetry);
        this.outcomes = new OutcomeRecorder(store, exactMapper, failures);
        this.reconciler = new Reconciliation(jdbc, tx, task -> result(failures.capture(
                () -> outcomes.failure(task, FailureKind.HANDLER_ERROR, Reconciliation.ERROR))));
    }

    // ---- Claim ----

    /**
     * Claims up to {@code max} tasks for the session, after reconciling a lost reply when asked to ({@link
     * Reconciliation}; what that hands back is delayed, so this claim does not return it); capped by the
     * session's concurrency and the credential's {@code maxLeases} minus their live leases.
     *
     * <p>Both caps hold under parallel claims on any number of replicas. Claims of one worker id are serialised, which
     * keeps its leases within the session's concurrency. While the concurrencies of the credential's live sessions add
     * up to no more than {@code maxLeases}, the credential's cap follows from that, and its sessions claim in parallel
     * (a shared lock of the credential). Beyond that sum the credential's claims are serialised (the exclusive lock)
     * and its leases counted. A claim waits for its turn in this JVM and holds no connection of the worker API's pool
     * meanwhile, and at most half of that pool runs claim transactions. The other half is not reserved for anyone:
     * heartbeats and outcomes share it with logs, registrations and the statements around a claim.
     */
    public ClaimResult claim(Session session, int maxLeases, int max, boolean reconcile, List<UUID> held) {
        if (reconcile) {
            reconciler.handBack(session, held);
        }
        Claimer claimer = claimers.computeIfAbsent(session.workerId(), id -> new Claimer(new ClaimStrategy(store, id,
                properties.leaseDuration(), properties.claimPolicy(), properties.claimSlack(),
                properties.claimMaxTenants(), properties.claimRecheck(), samples), new ReentrantLock()));
        long deadline = System.nanoTime() + CLAIM_WAIT.toNanos();
        Claimed claimed = null;
        long waiting = System.nanoTime();
        try {
            if (claimer.lock().tryLock(CLAIM_WAIT.toNanos(), TimeUnit.NANOSECONDS)) {
                try {
                    Long until = serialised.get(session.credential());
                    boolean exclusive = until != null && System.nanoTime() - until < 0;
                    if (!exclusive) {
                        claimed = claim(session, maxLeases, max, claimer.strategy(), true, waiting, deadline);
                        exclusive = claimed != null && claimed.needsExclusive();
                        if (exclusive) {
                            // Only this finding sets the mark: a serialised claim must not prolong it, or a credential
                            // whose sessions fit again would stay serialised for as long as it is busy.
                            serialised.put(session.credential(), System.nanoTime() + SERIALISED_FOR.toNanos());
                        }
                    }
                    if (exclusive) {
                        claimed = claimSerialised(session, maxLeases, max, claimer.strategy(), waiting, deadline);
                    }
                } finally {
                    claimer.lock().unlock();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (claimed == null) {
            return new ClaimResult(List.of(), List.of(), 0, false, true);
        }
        return answer(session, claimed);
    }

    /** One claimer (worker id) on this replica: its claim state and the lock that serialises its claims here. */
    private record Claimer(ClaimStrategy strategy, ReentrantLock lock) {
    }

    /**
     * What a claim's transaction came to. {@code samples} is null when nothing was asked of the queue;
     * {@code needsExclusive}: the credential's sessions could exceed its {@code maxLeases}, claim again serialised.
     */
    private record Claimed(List<ClaimedTask> tasks, ClaimSamples.Collected samples, boolean capped, long claimedAt,
            boolean missed, boolean needsExclusive) {

        static Claimed nothing(boolean missed, boolean needsExclusive) {
            return new Claimed(List.of(), null, true, 0, missed, needsExclusive);
        }
    }

    /** The claim of a credential whose sessions could exceed {@code maxLeases}: one at a time, its leases counted. */
    private Claimed claimSerialised(Session session, int maxLeases, int max, ClaimStrategy strategy, long waiting,
            long deadline) throws InterruptedException {
        ReentrantLock local = credentialLocks.computeIfAbsent(session.credential(), c -> new ReentrantLock());
        if (!local.tryLock(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) {
            return null;
        }
        try {
            return claim(session, maxLeases, max, strategy, false, waiting, deadline);
        } finally {
            local.unlock();
        }
    }

    /** Runs the claim's transaction, again while a database lock is taken elsewhere, until {@code deadline}. */
    private Claimed claim(Session session, int maxLeases, int max, ClaimStrategy strategy, boolean shared,
            long waiting, long deadline) throws InterruptedException {
        while (true) {
            if (!claimSlots.tryAcquire(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) {
                return null;
            }
            Claimed claimed;
            long started = System.nanoTime();
            try {
                claimed = transact(session, maxLeases, max, strategy, shared, started);
            } finally {
                claimSlots.release();
            }
            if (!claimed.missed()) {
                if (!claimed.needsExclusive()) {
                    metrics.claim(shared, started - waiting, System.nanoTime() - started);
                }
                return claimed;
            }
            // Another replica holds the lock for the length of its transaction: a few milliseconds. Trying again here
            // costs less than an empty answer, after which the worker would sleep its idle backoff.
            long pause = ThreadLocalRandom.current().nextLong(2_000_000, 20_000_000);
            if (System.nanoTime() + pause - deadline >= 0) {
                return null;
            }
            TimeUnit.NANOSECONDS.sleep(pause);
        }
    }

    /**
     * One claim transaction: the locks (tried, never waited for), the counts on a snapshot taken after them, and the
     * claim itself; the claim statements join the transaction, so their tasks are claimed when it commits.
     */
    private Claimed transact(Session session, int maxLeases, int max, ClaimStrategy strategy, boolean shared,
            long claimedAt) {
        return tx.execute(status -> {
            Boolean locked = jdbc.sql("SELECT pg_try_advisory_xact_lock(" + WORKER_LOCK_CLASS + ", hashtext(:w)) AND "
                    + (shared ? "pg_try_advisory_xact_lock_shared(" : "pg_try_advisory_xact_lock(") + CLAIM_LOCK_CLASS
                    + ", hashtext(:c))")
                    .param("w", session.workerId()).param("c", session.credential()).query(Boolean.class).single();
            if (!Boolean.TRUE.equals(locked)) {
                status.setRollbackOnly();
                return Claimed.nothing(true, false);
            }
            Counts counts = counts(session);
            if (!counts.current()) {
                // Replaced or ended since the call looked it up; registering and ending take the worker's lock.
                throw new Problem(HttpStatus.CONFLICT, WorkerProblems.SESSION_REPLACED,
                        "this session was replaced or ended; the process must stop claiming");
            }
            if (shared && counts.possible() > maxLeases) {
                status.setRollbackOnly();
                return Claimed.nothing(false, true);
            }
            int free = Math.min(Math.min(max, properties.maxClaimBatch()),
                    Math.min(session.concurrency() - counts.ofWorker(), maxLeases - counts.ofCredential()));
            boolean capped = free < max;
            if (free <= 0) {
                return Claimed.nothing(false, false);
            }
            ClaimStrategy.Claim claim;
            ClaimSamples.Collected collected;
            samples.begin();
            try {
                claim = strategy.claim(free, claimedAt);
            } finally {
                collected = samples.end();
            }
            if (claim.unknownClaims() || System.nanoTime() - claimedAt > CLAIM_LIMIT.toNanos()) {
                // A follow-up statement failed and aborted the transaction, or the claim stalled for so long that its
                // session may no longer count among the live ones: nothing of this claim commits.
                status.setRollbackOnly();
                return Claimed.nothing(false, false);
            }
            return new Claimed(claim.tasks(), collected, capped, claimedAt, false, false);
        });
    }

    /**
     * The leases a claim is capped by. {@code possible}: the most leases the credential's workers can come to hold by
     * claiming within their concurrencies: per worker the larger of its live session's concurrency and the leases it
     * holds (those of a replaced or ended session, or of one that had more slots).
     */
    private record Counts(int ofWorker, int ofCredential, long possible, boolean current) {
    }

    private Counts counts(Session session) {
        return jdbc.sql("""
                WITH leases AS (
                    SELECT worker_id, count(*) AS n FROM task_instance
                    WHERE state = 'RUNNING' AND worker_id LIKE :prefix GROUP BY worker_id),
                sessions AS (
                    SELECT worker_id, session_id, concurrency FROM worker_session
                    WHERE credential = :c AND ended_at IS NULL AND replaced_at IS NULL
                      AND last_seen > now() - :window * interval '1 millisecond')
                SELECT coalesce(sum(l.n) FILTER (WHERE worker_id = :w), 0) AS of_worker,
                       coalesce(sum(l.n), 0) AS of_credential,
                       coalesce(sum(greatest(l.n, s.concurrency)), 0) AS possible,
                       coalesce(bool_or(s.session_id = :s), false) AS current
                FROM leases l FULL JOIN sessions s USING (worker_id)""")
                .param("prefix", session.credential() + ":%").param("c", session.credential())
                .param("w", session.workerId()).param("s", session.sessionId())
                .param("window", properties.sessionExpiry().plus(CLAIM_LIMIT).plus(CLAIM_LIMIT).toMillis())
                .query((rs, n) -> new Counts(rs.getInt("of_worker"), rs.getInt("of_credential"),
                        rs.getLong("possible"), rs.getBoolean("current")))
                .single();
    }

    /** Writes the start lines and builds the answer; holds no claim lock, so the next claim need not wait for it. */
    private ClaimResult answer(Session session, Claimed claimed) {
        if (claimed.samples() == null) {
            return new ClaimResult(List.of(), List.of(), 0, false, claimed.capped());
        }
        long claimedAt = claimed.claimedAt();
        List<ClaimedTask> tasks = claimed.tasks();
        if (!tasks.isEmpty()) {
            writeStartLines(session, tasks);
        }
        long elapsedMillis = Duration.ofNanos(System.nanoTime() - claimedAt).toMillis();
        List<ObjectNode> out = new ArrayList<>();
        for (ClaimedTask task : tasks) {
            out.add(taskJson(task, elapsedMillis));
        }
        return new ClaimResult(out, claimed.samples().millis(), claimed.samples().tailRows(),
                claimed.samples().fallback(), claimed.capped());
    }

    /**
     * The claim response's task. The remaining lease and attempt time are measured from the moment the claim was
     * sent, on this server's clock: the lease the claim wrote and the attempt's start are no earlier, so the worker's
     * deadlines are never later than the database's.
     */
    private ObjectNode taskJson(ClaimedTask task, long elapsedMillis) {
        ObjectNode node = mapper.createObjectNode();
        node.put("taskId", task.id().toString());
        node.put("runId", task.runId().toString());
        node.put("taskKey", task.taskKey());
        node.put("handler", task.handler());
        node.put("attempt", task.attempt());
        node.put("maxAttempts", task.maxAttempts());
        node.put("leaseToken", task.leaseToken().toString());
        node.put("leaseRemainingMillis", Math.max(0, properties.leaseDuration().toMillis() - elapsedMillis));
        node.put("timeoutRemainingMillis", Math.max(0, task.timeoutMillis() - elapsedMillis));
        node.put("timeoutMillis", task.timeoutMillis());
        node.put("idempotencyKey", task.idempotencyKey());
        node.putRawValue("input", new com.fasterxml.jackson.databind.util.RawValue(
                task.input() == null ? "null" : task.input()));
        node.putRawValue("params", new com.fasterxml.jackson.databind.util.RawValue(
                task.params() == null ? "{}" : task.params()));
        node.put("hasFanIn", task.fanIn() != null);
        node.put("traceParent", task.traceParent());
        node.put("tenant", task.tenant());
        if (task.priority() != null) {
            node.put("priority", task.priority());
        } else {
            node.putNull("priority");
        }
        node.put("queueWaitMillis", task.queueWaitMillis());
        return node;
    }

    /** "attempt N started on worker X" for every claimed task, in one fenced statement; best effort. */
    private void writeStartLines(Session session, List<ClaimedTask> tasks) {
        try {
            jdbc.sql("""
                    INSERT INTO task_log (task_instance_id, attempt, level, message)
                    SELECT t.id, t.attempt, 'INFO', 'attempt ' || t.attempt || ' started on worker ' || :w
                    FROM task_instance t
                    JOIN unnest(CAST(:ids AS uuid[]), CAST(:tokens AS uuid[])) AS l(id, token)
                      ON t.id = l.id AND t.lease_token = l.token
                    CROSS JOIN %s
                    ORDER BY t.id""".formatted(LeaseReceipts.WITHOUT_FLUSH_WAIT))
                    .param("w", session.workerId())
                    .param("ids", uuidArray(tasks.stream().map(ClaimedTask::id).toList()))
                    .param("tokens", uuidArray(tasks.stream().map(ClaimedTask::leaseToken).toList()))
                    .update();
        } catch (RuntimeException e) {
            log.warn("Could not write the start lines of {} claimed task(s): {}", tasks.size(),
                    LogText.clean(e.getMessage()));
        }
    }

    // ---- Heartbeat ----

    /** Renews every lease still the session's and within its deadline; classifies the others. */
    public Map<UUID, ObjectNode> heartbeat(Session session, List<Lease> leases) {
        Map<UUID, ObjectNode> results = new LinkedHashMap<>();
        if (leases.isEmpty()) {
            return results;
        }
        Map<UUID, Long> renewed = new LinkedHashMap<>();
        jdbc.sql("""
                UPDATE task_instance t
                SET lease_until = now() + :leaseMillis * interval '1 millisecond'
                FROM unnest(CAST(:ids AS uuid[]), CAST(:tokens AS uuid[])) AS l(id, token)
                WHERE t.id = l.id AND t.lease_token = l.token AND t.worker_id = :w AND t.state = 'RUNNING'
                  AND t.started_at + t.timeout_ms * interval '1 millisecond' > clock_timestamp()
                RETURNING t.id,
                          (EXTRACT(EPOCH FROM (t.lease_until - clock_timestamp())) * 1000)::bigint AS remaining""")
                .param("leaseMillis", properties.leaseDuration().toMillis())
                .param("ids", uuidArray(leases.stream().map(Lease::taskId).toList()))
                .param("tokens", uuidArray(leases.stream().map(Lease::leaseToken).toList()))
                .param("w", session.workerId())
                .query((rs, n) -> {
                    renewed.put(rs.getObject("id", UUID.class), rs.getLong("remaining"));
                    return null;
                }).list();
        for (Lease lease : leases) {
            if (results.containsKey(lease.taskId())) {
                continue;
            }
            ObjectNode item = mapper.createObjectNode();
            item.put("taskId", lease.taskId().toString());
            Long remaining = renewed.get(lease.taskId());
            if (remaining != null) {
                item.put("result", "renewed");
                item.put("leaseRemainingMillis", Math.max(0, remaining));
            } else {
                item.put("result", classify(session, lease));
            }
            results.put(lease.taskId(), item);
        }
        return results;
    }

    /** A lease the renewal did not return: timed out (recorded here), cancelled or lost. */
    private String classify(Session session, Lease lease) {
        Bound bound = bind(session, lease.taskId(), lease.leaseToken());
        if (bound == null) {
            return cancelled(lease.taskId()) ? CANCELLED : "lost";
        }
        if ("RUNNING".equals(bound.state()) && bound.overdue()) {
            ClaimedTask task = bound.task();
            String result = record(new Call(session.workerId(), List.of()), () -> timeout(task)).result();
            return SUCCEEDED.equals(result) || RETRY_SCHEDULED.equals(result) || DEAD.equals(result)
                    || RELEASED.equals(result) ? "timeout" : result.equals(CANCELLED) ? CANCELLED : "lost";
        }
        return "lost";
    }

    // ---- Task calls ----

    /** The fan-in of a running join; one read per lease in flight on this replica. */
    public ObjectNode fanIn(Session session, UUID taskId, UUID leaseToken) {
        Bound bound = bind(session, taskId, leaseToken);
        ObjectNode out = mapper.createObjectNode();
        if (bound == null || !"RUNNING".equals(bound.state())) {
            out.put("result", bound == null && cancelled(taskId) ? CANCELLED : LEASE_LOST);
            return out;
        }
        if (!fanInReads.add(leaseToken)) {
            throw new Problem(HttpStatus.TOO_MANY_REQUESTS, WorkerProblems.RATE_LIMITED,
                    "a fan-in read of this lease is already in progress", 1000L);
        }
        try {
            ObjectNode fanIn = bound.task().fanIn() == null ? mapper.createObjectNode() : store.loadFanIn(bound.task());
            out.put("result", "ok");
            out.set("fanIn", fanIn);
            return out;
        } finally {
            fanInReads.remove(leaseToken);
        }
    }

    /**
     * Appends task log lines; state-fenced and budgeted. With a {@code seq} the batch is written only once: its number
     * must be above the last one stored for the lease, otherwise the answer is the one of a written batch, marked as
     * replayed.
     */
    public ObjectNode logs(Session session, UUID taskId, UUID leaseToken, int attempt, Integer seq,
            List<LogLine> lines) {
        ObjectNode out = mapper.createObjectNode();
        Bound bound = bind(session, taskId, leaseToken);
        if (!running(bound, attempt)) {
            out.put("result", bound == null && cancelled(taskId) ? CANCELLED : LEASE_LOST);
            return out;
        }
        Reserved reserved = reserve(session, bound.task(), lines);
        Batch batch = write(session, bound.task(), reserved, seq);
        if (batch == Batch.LEASE_LOST) {
            out.put("result", cancelled(taskId) ? CANCELLED : LEASE_LOST);
            out.put("written", 0);
            return out;
        }
        boolean replayed = batch == Batch.REPLAYED;
        out.put("result", reserved.exhausted() && !replayed ? "budget_exhausted" : "written");
        out.put("written", reserved.exhausted() || replayed ? 0 : lines.size());
        if (replayed) {
            out.put("replayed", true);
        }
        return out;
    }

    /** Records a success, or what the output or the deadline turned it into. */
    public TaskResult complete(Session session, UUID taskId, UUID leaseToken, int attempt, JsonNode output,
            List<LogLine> lines) {
        Bound bound = bind(session, taskId, leaseToken);
        if (!running(bound, attempt)) {
            return completedBefore(session, taskId, leaseToken, attempt, bound, output);
        }
        ClaimedTask task = bound.task();
        Reserved reserved = reserve(session, task, lines);
        // A few lines commit with the success, which saves their own commit. Many would hold its locks for longer, and
        // a fan-out source holds the run's lock as well: those are written first.
        boolean withSuccess = task.fanOut() == null && reserved.lines().size() <= MAX_LINES_WITH_SUCCESS;
        if (!withSuccess) {
            write(session, task, reserved, LeaseReceipts.OUTCOME_BATCH);
        }
        Call call = new Call(session.workerId(), withSuccess ? reserved.lines() : List.of());
        long started = System.nanoTime();
        TaskResult result;
        try {
            // The store writes "attempt N succeeded" with the success, so the recorder's line goes nowhere.
            result = record(call, () -> bound.overdueWithGrace() ? timeout(task)
                    : outcomes.success(task, output, (level, message) -> { }));
        } finally {
            if (withSuccess && !call.linesWritten()) {
                reserved.giveBack();
            }
        }
        if (result.nothingRecorded()) {
            return completedBefore(session, taskId, leaseToken, attempt, bind(session, taskId, leaseToken), output);
        }
        if (SUCCEEDED.equals(result.result())) {
            return new TaskResult(SUCCEEDED, false, null, null, null, null,
                    Duration.ofNanos(System.nanoTime() - started).toMillis(), call.readied());
        }
        return result;
    }

    /** The answer to a {@code complete} that found no running attempt: what an earlier identical call recorded. */
    private TaskResult completedBefore(Session session, UUID taskId, UUID leaseToken, int attempt, Bound bound,
            JsonNode output) {
        if (bound == null || !"SUCCEEDED".equals(bound.state())) {
            return failedBefore(session, taskId, leaseToken, attempt);
        }
        boolean same = Boolean.TRUE.equals(jdbc.sql("""
                SELECT output IS NOT DISTINCT FROM CAST(:output AS jsonb) FROM task_instance WHERE id = :id""")
                .param("id", taskId).param("output", outputText(output)).query(Boolean.class).single());
        if (!same) {
            throw new Problem(HttpStatus.CONFLICT, WorkerProblems.OUTCOME_CONFLICT,
                    "this task already succeeded with another output");
        }
        return new TaskResult(SUCCEEDED, true, null, null, null, null, null, null);
    }

    /**
     * The answer to an outcome call whose lease has ended: the recorded failure of this attempt, whatever kind and
     * error the repeat names (the first call's stand), else {@code cancelled} or {@code lease_lost}.
     */
    private TaskResult failedBefore(Session session, UUID taskId, UUID leaseToken, int attempt) {
        return receipts.find(session.workerId(), taskId, leaseToken, attempt)
                .map(r -> new TaskResult(r.dead() ? DEAD : RETRY_SCHEDULED, true, r.retryInMillis(), r.attempt(),
                        r.maxAttempts(), null, null, null))
                .orElseGet(() -> TaskResult.of(cancelled(taskId) ? CANCELLED : LEASE_LOST));
    }

    /** Records a failed attempt under the retry policy. */
    public TaskResult fail(Session session, UUID taskId, UUID leaseToken, int attempt, FailureKind kind, String error,
            List<LogLine> lines) {
        Bound bound = bind(session, taskId, leaseToken);
        if (!running(bound, attempt)) {
            return failedBefore(session, taskId, leaseToken, attempt);
        }
        ClaimedTask task = bound.task();
        write(session, task, reserve(session, task, lines), LeaseReceipts.OUTCOME_BATCH);
        TaskResult result = record(new Call(session.workerId(), List.of()),
                () -> outcomes.failure(task, kind, error));
        return result.nothingRecorded() ? failedBefore(session, taskId, leaseToken, attempt) : result;
    }

    /**
     * Hands a task back without an outcome: {@code RELEASE_UNRECORDED} with its growing delay, and once the task was
     * released {@link OutcomeRecorder#MAX_UNRECORDED_RELEASES} times since its last counted attempt, a failed attempt.
     */
    public TaskResult release(Session session, UUID taskId, UUID leaseToken, int attempt, String reason) {
        Bound bound = bind(session, taskId, leaseToken);
        if (bound == null) {
            return TaskResult.of(cancelled(taskId) ? CANCELLED : LEASE_LOST);
        }
        if (!"RUNNING".equals(bound.state()) || bound.task().attempt() != attempt) {
            return TaskResult.of(LEASE_LOST);
        }
        ClaimedTask task = bound.task();
        if (task.releases() >= OutcomeRecorder.MAX_UNRECORDED_RELEASES) {
            return result(failures.capture(() -> outcomes.failure(task, FailureKind.HANDLER_ERROR,
                    "outcome could not be recorded after " + (task.releases() + 1) + " executions: released by "
                            + "worker " + session.workerId() + " (" + reason + ")")));
        }
        return result(failures.capture(() -> outcomes.releaseUnrecorded(task,
                OutcomeRecorder.unrecordedReleaseDelay(task.releases()))));
    }

    // ---- Shared steps ----

    /** The binding read: the task's row when {@code leaseToken} was issued to the session's worker id, else null. */
    Bound bind(Session session, UUID taskId, UUID leaseToken) {
        if (leaseToken == null) {
            return null;
        }
        return jdbc.sql("""
                SELECT t.id, t.run_id, t.task_key, t.handler, t.attempt, t.max_attempts, t.lease_token,
                       t.idempotency_key, t.timeout_ms, t.release_count, t.trace_parent, t.fan_out::text AS fan_out,
                       t.fan_in::text AS fan_in, t.state,
                       clock_timestamp() >= t.started_at + t.timeout_ms * interval '1 millisecond' AS overdue,
                       clock_timestamp() >= t.started_at + (t.timeout_ms + :grace) * interval '1 millisecond'
                           AS overdue_with_grace
                FROM task_instance t
                WHERE t.id = :id AND t.lease_token = :token AND t.worker_id = :w""")
                .param("id", taskId).param("token", leaseToken).param("w", session.workerId())
                .param("grace", properties.heartbeatInterval().toMillis())
                .query((rs, n) -> new Bound(new ClaimedTask(rs.getObject("id", UUID.class),
                        rs.getObject("run_id", UUID.class), rs.getString("task_key"), rs.getString("handler"),
                        rs.getInt("attempt"), rs.getInt("max_attempts"), rs.getObject("lease_token", UUID.class),
                        rs.getString("idempotency_key"), null, null, rs.getLong("timeout_ms"),
                        rs.getInt("release_count"), 0, rs.getString("trace_parent"), rs.getString("fan_out"),
                        rs.getString("fan_in")), rs.getString("state"), rs.getBoolean("overdue"),
                        rs.getBoolean("overdue_with_grace")))
                .optional().orElse(null);
    }

    /** Whether the bound lease is the one of this attempt, still running. */
    private static boolean running(Bound bound, int attempt) {
        return bound != null && "RUNNING".equals(bound.state()) && bound.task().attempt() == attempt;
    }

    private boolean cancelled(UUID taskId) {
        return Boolean.TRUE.equals(jdbc.sql("SELECT state = 'CANCELLED' FROM task_instance WHERE id = :id")
                .param("id", taskId).query(Boolean.class).optional().orElse(false));
    }

    /** Records the outcome of {@code call}: with its lines, and with a receipt when the attempt failed. */
    private TaskResult record(Call call, Supplier<String> outcome) {
        return result(store.during(call, () -> failures.capture(outcome)));
    }

    private String timeout(ClaimedTask task) {
        return outcomes.failure(task, FailureKind.ATTEMPT_TIMEOUT,
                "attempt timed out after " + task.timeoutMillis() + " ms");
    }

    /**
     * Lines counted against an attempt's budget and the credential's line rate but not written yet. {@code lines}: what
     * to write, ready to be stored; {@code exhausted}: the budget does not cover the call's lines, {@code lines} holds
     * at most the one that says so; {@code release}: undoes the counting.
     */
    private record Reserved(List<LogLine> lines, boolean exhausted, Runnable release) {

        static Reserved nothing(boolean exhausted) {
            return new Reserved(List.of(), exhausted, () -> { });
        }

        /** The lines were not written by this call: the attempt and the credential may write as many again. */
        void giveBack() {
            release.run();
        }
    }

    /**
     * Reserves lines for a running attempt of the session within the attempt's budget (counted in memory per lease
     * token on this replica) and the credential's line rate. The first {@link #FREE_LOG_LINES} lines of an attempt do
     * not count against the rate: they are bounded by the attempts there are, and the rate must not decide how many
     * short tasks a fleet can finish.
     */
    private Reserved reserve(Session session, ClaimedTask task, List<LogLine> lines) {
        if (lines == null || lines.isEmpty()) {
            return Reserved.nothing(false);
        }
        AtomicInteger count = logLines.computeIfAbsent(task.leaseToken(), t -> new AtomicInteger());
        int budget = properties.maxLogLinesPerAttempt();
        // The lines are reserved in the attempt's counter before the rate is asked, so of calls at the same time each
        // sees the lines of the others and only one of them gets the free ones.
        int before = count.getAndUpdate(n -> n + lines.size() <= budget ? n + lines.size() : budget + 1);
        if (before > budget) {
            return Reserved.nothing(true);
        }
        boolean fits = before + lines.size() <= budget;
        List<LogLine> toWrite = fits ? lines
                : List.of(new LogLine("WARN", "log budget of " + budget + " lines exhausted"));
        int reserved = fits ? lines.size() : budget + 1 - before;
        int charged = Math.min(toWrite.size(), Math.max(0, before + toWrite.size() - FREE_LOG_LINES));
        WorkerAuthFilter.TokenBucket rate = logRates.computeIfAbsent(session.credential(),
                c -> new WorkerAuthFilter.TokenBucket(properties.maxLogLinesPerSecond(),
                        2.0 * properties.maxLogLinesPerSecond()));
        long wait = charged == 0 ? 0 : rate.tryTake(charged);
        if (wait > 0) {
            count.addAndGet(-reserved);
            metrics.rejected("log_rate");
            throw new Problem(HttpStatus.TOO_MANY_REQUESTS, WorkerProblems.RATE_LIMITED,
                    "over the credential's task log line rate", wait);
        }
        return new Reserved(toWrite.stream().map(l -> new LogLine(l.level(), storable(l.message()))).toList(), !fits,
                () -> {
                    count.addAndGet(-reserved);
                    rate.giveBack(charged);
                });
    }

    /** A message as it can be stored, within the length limit; never half of a character beyond U+FFFF at its end. */
    private String storable(String message) {
        String text = AttemptFailures.storable(message);
        int end = Math.min(text.length(), properties.maxLogMessageChars());
        if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(0, end);
    }

    /** Writes reserved lines in a statement of their own; they are given back unless this call stored them. */
    private Batch write(Session session, ClaimedTask task, Reserved reserved, Integer seq) {
        if (reserved.lines().isEmpty()) {
            return Batch.WRITTEN;
        }
        Batch batch = null;
        try {
            batch = receipts.insert(session.workerId(), task, seq, reserved.lines());
            return batch;
        } finally {
            if (batch != Batch.WRITTEN) {
                reserved.giveBack();
            }
        }
    }

    /** The output as stored text; null for an absent or null output. */
    String outputText(JsonNode output) {
        if (output == null || output.isNull() || output.isMissingNode()) {
            return null;
        }
        try {
            return mapper.writeValueAsString(output);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The protocol result of an outcome of {@link OutcomeRecorder}, with what the retry policy answered. */
    private TaskResult result(String outcome) {
        Outcome failed = failures.last();
        return switch (outcome) {
            case WorkerTelemetry.SUCCEEDED -> TaskResult.of(SUCCEEDED);
            case WorkerTelemetry.RELEASED -> TaskResult.of(RELEASED);
            case WorkerTelemetry.CANCELLED -> TaskResult.of(CANCELLED);
            case WorkerTelemetry.LOST_LEASE -> TaskResult.of(LEASE_LOST);
            default -> {
                if (failed == null) {
                    // The failure could not be recorded; the task was handed back with the attempt counted.
                    yield TaskResult.of(RELEASED);
                }
                yield switch (failed.result()) {
                    case RETRY_SCHEDULED -> new TaskResult(RETRY_SCHEDULED, null, failed.delayMillis(),
                            failed.attempt(), failed.maxAttempts(), null, null, null);
                    case DEAD -> new TaskResult(DEAD, null, null, failed.attempt(), failed.maxAttempts(), null, null,
                            null);
                    case LEASE_LOST -> TaskResult.of(LEASE_LOST);
                };
            }
        };
    }

    static String uuidArray(List<UUID> ids) {
        return ids.stream().map(UUID::toString).collect(Collectors.joining(",", "{", "}"));
    }

    /** Collects the claim samples of the claim running on this thread (claims of one worker id are serialised). */
    static final class ClaimSamples implements ClaimStrategy.Listener {

        record Collected(List<Long> millis, int tailRows, boolean fallback) {
        }

        private static final class Acc {
            final List<Long> millis = new ArrayList<>();
            int tailRows;
            boolean fallback;
        }

        private final ThreadLocal<Acc> current = new ThreadLocal<>();

        void begin() {
            current.set(new Acc());
        }

        Collected end() {
            Acc acc = current.get();
            current.remove();
            return acc == null ? new Collected(List.of(), 0, false)
                    : new Collected(List.copyOf(acc.millis), acc.tailRows, acc.fallback);
        }

        @Override
        public void claimed(long nanos, int count) {
            Acc acc = current.get();
            if (acc != null) {
                acc.millis.add(Duration.ofNanos(nanos).toMillis());
            }
        }

        @Override
        public void claimTailRows(int count) {
            Acc acc = current.get();
            if (acc != null) {
                acc.tailRows += count;
            }
        }

        @Override
        public void claimFallback() {
            Acc acc = current.get();
            if (acc != null) {
                acc.fallback = true;
            }
        }
    }

    /** The outcome recorder's listener: spans and timers of the API, plus the retry policy's last answer. */
    static final class FailureCapture implements OutcomeRecorder.Listener {

        private final WorkerTelemetry telemetry;
        private final ThreadLocal<Outcome> last = new ThreadLocal<>();

        FailureCapture(WorkerTelemetry telemetry) {
            this.telemetry = telemetry;
        }

        String capture(Supplier<String> call) {
            last.remove();
            return call.get();
        }

        Outcome last() {
            Outcome outcome = last.get();
            last.remove();
            return outcome;
        }

        @Override
        public <T> T db(String operation, Supplier<T> call) {
            return telemetry.db(operation, call);
        }

        @Override
        public <T> T completion(Supplier<T> call) {
            return telemetry.completion(call);
        }

        @Override
        public void failureRecorded(ClaimedTask task, Outcome outcome) {
            last.set(outcome);
        }
    }
}
