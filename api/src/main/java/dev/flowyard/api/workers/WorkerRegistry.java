package dev.flowyard.api.workers;

import dev.flowyard.api.web.ServiceUnavailableException;
import dev.flowyard.api.workerapi.WorkerApiProperties;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The workers the database knows (ADR 0012, "Worker registry"): the processes of {@code worker_process}, which use the
 * database directly, and the sessions of {@code worker_session}, which use the worker API. Every age is measured on
 * the database clock. {@code kind} and {@code version} are what the worker said about itself; only the table a row
 * comes from decides its {@code connection}.
 */
@Repository
public class WorkerRegistry {

    /** Rows one answer holds at most. */
    static final int MAX_WORKERS = 500;
    /** Rows of one credential: it can register any number of instances and must not push the other workers out. */
    static final int MAX_PER_CREDENTIAL = 100;
    /** Handler names one row lists: a remote worker may register 1,000 long ones. */
    static final int MAX_HANDLERS = 50;
    /** How long a worker that is lost or ended is still listed. */
    static final Duration SHOW_GONE = Duration.ofMinutes(15);

    static final String DATABASE = "database";
    static final String WORKER_API = "worker-api";

    /** Every value of the {@code worker_kind} label of {@code flowyard_workers}. */
    public static final List<String> KIND_LABELS = List.of("java", "go", "other");

    private static final Logger log = LoggerFactory.getLogger(WorkerRegistry.class);

    /** Both tables in one shape with the state of each row, as the last CTE {@code stated}. */
    private static final String STATED = """
            WITH registered AS (
                SELECT worker_id, 'database' AS connection, kind, version, NULL::text AS credential, handlers,
                       concurrency, started_at, last_seen, ended_at, report_millis::bigint * 3 AS expiry_millis
                FROM worker_process
                UNION ALL
                SELECT worker_id, 'worker-api', kind, version, credential, handlers,
                       concurrency, started_at, last_seen, ended_at, CAST(:sessionExpiryMillis AS bigint)
                FROM worker_session WHERE replaced_at IS NULL
            ), stated AS (
                SELECT r.*, CASE WHEN ended_at IS NOT NULL THEN 'ended'
                                 WHEN last_seen + expiry_millis * interval '1 millisecond' > now() THEN 'live'
                                 ELSE 'lost' END AS state
                FROM registered r
            )""";

    /**
     * The rows worth showing: live ones, and those that went less than {@link #SHOW_GONE} ago unless a live process
     * with the same worker id started later (a restart). Older rows are dropped first, so that the windows and the sort
     * see the workers of a quarter of an hour and not all that are stored.
     */
    private static final String SHOWN = STATED + """
            , recent AS (
                SELECT * FROM stated
                WHERE state = 'live'
                   OR coalesce(ended_at, last_seen + expiry_millis * interval '1 millisecond')
                          > now() - :goneMillis * interval '1 millisecond'
            ), ranked AS (
                SELECT r.*, count(*) FILTER (WHERE state = 'live') OVER same_id AS live_count,
                       max(started_at) FILTER (WHERE state = 'live') OVER same_id AS live_since
                FROM recent r WINDOW same_id AS (PARTITION BY worker_id)
            ), shown AS (
                SELECT * FROM ranked WHERE state = 'live' OR live_since IS NULL OR live_since < started_at
            )
            """;

    /** Live before lost before ended, the workers of the database first in each state. */
    private static final String ORDER = " ORDER BY array_position(ARRAY['live', 'lost', 'ended'], state), "
            + "connection = 'worker-api', worker_id, started_at DESC";

    /**
     * At most {@link #MAX_PER_CREDENTIAL} rows of each credential and {@code :limit} in all; {@code more} marks the rows
     * of a credential that has others. The handlers are read, sorted and cut for the listed rows only.
     */
    static final String REGISTERED = SHOWN + """
            , numbered AS (
                SELECT *, row_number() OVER (PARTITION BY credential""" + ORDER + """
            ) AS nth, count(*) OVER (PARTITION BY credential) AS of_credential
                FROM shown
            )
            SELECT worker_id, connection, kind, version, credential, state,
                   state = 'live' AND live_count > 1 AS duplicate, concurrency,
                   ARRAY(SELECT h FROM unnest(handlers) h ORDER BY h COLLATE "C" LIMIT :maxHandlers) AS handlers,
                   cardinality(handlers) AS handler_count, started_at, last_seen,
                   greatest(0, floor(extract(epoch FROM now() - last_seen) * 1000))::bigint AS ago_millis,
                   expiry_millis, ended_at, credential IS NOT NULL AND of_credential > :maxPerCredential AS more
            FROM (SELECT * FROM numbered WHERE credential IS NULL OR nth <= :maxPerCredential
            """ + ORDER + " LIMIT :limit) listed" + ORDER;

    static final String SHOWN_IDS = SHOWN + "SELECT DISTINCT worker_id FROM shown WHERE worker_id IN (:ids)";

    /** The predicate is the one of {@code ix_task_instance_lease}, so the cost follows the running tasks. */
    public static final String RUNNING_TASKS = """
            SELECT worker_id, count(*)::int AS n FROM task_instance
            WHERE state = 'RUNNING' AND worker_id IS NOT NULL GROUP BY worker_id""";

    private static final String LIVE_BY_KIND = STATED + """

            SELECT CASE WHEN connection = 'database' THEN 'java' WHEN kind = 'go' THEN 'go' ELSE 'other' END AS label,
                   count(*) AS n
            FROM stated WHERE state = 'live' GROUP BY 1""";

    /** One worker process; everything the registry supplies is {@code null} for an unregistered one. */
    public record Worker(String workerId, String connection, String kind, String version, String credential,
            String state, boolean duplicateId, Integer concurrency, Integer runningTasks, List<String> handlers,
            Integer handlerCount, OffsetDateTime startedAt, OffsetDateTime lastSeenAt, Long lastSeenAgoMillis,
            Long expiresAfterMillis, OffsetDateTime endedAt) {

        private static Worker unregistered(String workerId, int running) {
            // Java workers refuse ids with ':' at startup; the worker API always builds <credential>:<instance>.
            return new Worker(workerId, workerId.indexOf(':') >= 0 ? WORKER_API : DATABASE, null, null, null,
                    "unregistered", false, null, running, null, null, null, null, null, null, null);
        }

        private Worker running(Integer tasks) {
            return new Worker(workerId, connection, kind, version, credential, state, duplicateId, concurrency, tasks,
                    handlers, handlerCount, startedAt, lastSeenAt, lastSeenAgoMillis, expiresAfterMillis, endedAt);
        }
    }

    public record Workers(OffsetDateTime sampledAt, boolean truncated, List<Worker> workers) {
    }

    private record Row(Worker worker, boolean more) {
    }

    /** The listed rows; {@code cut} when there are others. */
    private record Registered(OffsetDateTime sampledAt, List<Worker> rows, boolean cut) {
    }

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final long sessionExpiryMillis;

    public WorkerRegistry(JdbcClient jdbc, TransactionTemplate tx, WorkerApiProperties workerApi) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.sessionExpiryMillis = workerApi.sessionExpiry().toMillis();
    }

    /**
     * The workers, live first. Two reads: the registry, which must answer within a second, and the running tasks, which
     * may be out of reach while {@code task_instance} is locked. Without the second the list still answers, with
     * {@code runningTasks} null and without unregistered workers, which only their tasks reveal.
     */
    public Workers read() {
        Registered registered;
        try {
            registered = tx.execute(status -> registered());
        } catch (DataAccessException | TransactionException e) {
            throw new ServiceUnavailableException("the worker registry could not be read from the database", e);
        }
        List<Worker> live = new ArrayList<>();
        List<Worker> gone = new ArrayList<>();
        List<Worker> unregistered = List.of();
        Map<String, Integer> running = null;
        try {
            running = tx.execute(status -> runningTasks());
            unregistered = unregistered(registered, running);
        } catch (DataAccessException | TransactionException e) {
            log.warn("The running tasks of the workers could not be counted: {}", e.getMessage());
        }
        for (Worker worker : registered.rows()) {
            Integer tasks = running == null ? null : running.getOrDefault(worker.workerId(), 0);
            (worker.state().equals("live") ? live : gone).add(worker.running(tasks));
        }
        List<Worker> all = new ArrayList<>(live);
        all.addAll(unregistered);
        all.addAll(gone);
        return new Workers(registered.sampledAt(), registered.cut() || all.size() > MAX_WORKERS,
                List.copyOf(all.subList(0, Math.min(all.size(), MAX_WORKERS))));
    }

    /** Live worker processes by the fixed labels {@link #KIND_LABELS}; a kind is never a label by itself. */
    public Map<String, Long> liveByKind() {
        Map<String, Long> counts = new HashMap<>();
        jdbc.sql(LIVE_BY_KIND).param("sessionExpiryMillis", sessionExpiryMillis)
                .query((rs, row) -> counts.put(rs.getString("label"), rs.getLong("n"))).list();
        return counts;
    }

    private Registered registered() {
        OffsetDateTime sampledAt = jdbc.sql("SELECT now(), set_config('statement_timeout', '1s', true)")
                .query((rs, row) -> rs.getObject(1, OffsetDateTime.class)).single();
        // One row more than fits tells a full answer from a cut one.
        List<Row> rows = jdbc.sql(REGISTERED)
                .param("sessionExpiryMillis", sessionExpiryMillis)
                .param("goneMillis", SHOW_GONE.toMillis())
                .param("maxHandlers", MAX_HANDLERS)
                .param("maxPerCredential", MAX_PER_CREDENTIAL)
                .param("limit", MAX_WORKERS + 1)
                .query((rs, n) -> new Row(worker(rs), rs.getBoolean("more"))).list();
        return new Registered(sampledAt, rows.stream().map(Row::worker).toList(),
                rows.size() > MAX_WORKERS || rows.stream().anyMatch(Row::more));
    }

    private Map<String, Integer> runningTasks() {
        jdbc.sql("SELECT set_config('lock_timeout', '500ms', true), set_config('statement_timeout', '1s', true)")
                .query((rs, row) -> 1).single();
        Map<String, Integer> counts = new TreeMap<>();
        jdbc.sql(RUNNING_TASKS).query((rs, row) -> counts.put(rs.getString("worker_id"), rs.getInt("n"))).list();
        return counts;
    }

    /** Workers that hold running tasks while the registry has nothing to show for them, those of the database first. */
    private List<Worker> unregistered(Registered registered, Map<String, Integer> running) {
        Set<String> known = new HashSet<>();
        registered.rows().forEach(worker -> known.add(worker.workerId()));
        List<String> ids = running.keySet().stream().filter(id -> !known.contains(id)).toList();
        if (registered.cut() && !ids.isEmpty()) {
            // The registry's rows were cut: an id that is missing from them may still have one.
            known.addAll(tx.execute(status -> shownIds(ids)));
        }
        return ids.stream().filter(id -> !known.contains(id)).map(id -> Worker.unregistered(id, running.get(id)))
                .sorted(Comparator.comparing(Worker::connection)).limit(MAX_WORKERS + 1L).toList();
    }

    private Set<String> shownIds(Collection<String> ids) {
        jdbc.sql("SELECT set_config('statement_timeout', '1s', true)").query().singleValue();
        return Set.copyOf(jdbc.sql(SHOWN_IDS)
                .param("sessionExpiryMillis", sessionExpiryMillis)
                .param("goneMillis", SHOW_GONE.toMillis())
                .param("ids", ids)
                .query(String.class).list());
    }

    private static Worker worker(ResultSet rs) throws SQLException {
        return new Worker(rs.getString("worker_id"), rs.getString("connection"), rs.getString("kind"),
                rs.getString("version"), rs.getString("credential"), rs.getString("state"),
                rs.getBoolean("duplicate"), rs.getInt("concurrency"), null,
                Arrays.asList((String[]) rs.getArray("handlers").getArray()), rs.getInt("handler_count"),
                rs.getObject("started_at", OffsetDateTime.class), rs.getObject("last_seen", OffsetDateTime.class),
                rs.getLong("ago_millis"), rs.getLong("expiry_millis"), rs.getObject("ended_at", OffsetDateTime.class));
    }
}
