package dev.flowyard.api.workerapi;

import dev.flowyard.api.workerapi.WorkerProblems.Problem;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Sessions of remote workers (ADR 0012). A session belongs to the credential that registered it: every lookup is
 * by session id <em>and</em> credential, so a session id presented with another credential does not exist. One worker
 * id ({@code <credential>:<instance>}) has at most one current session; a new incarnation takes over only after the
 * current one expired ({@code 3 x heartbeat-interval} without a heartbeat).
 */
public class SessionService {

    /** A session as the worker API uses it. {@code current}: neither ended nor replaced; {@code live}: not expired. */
    public record Session(UUID sessionId, String workerId, String credential, UUID incarnation, int concurrency,
            boolean current, boolean live) {
    }

    /** What a registration carries. */
    public record Registration(String instance, UUID incarnation, String kind, String version, List<String> handlers,
            int concurrency) {
    }

    private static final int CACHE = 10_000;

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final WorkerApiProperties properties;
    private final Set<String> requiredHandlers;
    /** Session id to its worker id and credential, which never change: task calls need nothing else. */
    private final Map<UUID, Session> identities = Collections.synchronizedMap(
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<UUID, Session> eldest) {
                    return size() > CACHE;
                }
            });
    private final Map<UUID, Long> seenAt = Collections.synchronizedMap(
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<UUID, Long> eldest) {
                    return size() > CACHE;
                }
            });

    public SessionService(WorkerApiDatabase database, WorkerApiProperties properties, Set<String> requiredHandlers) {
        this.jdbc = database.jdbc();
        this.tx = database.tx();
        this.properties = properties;
        this.requiredHandlers = Set.copyOf(requiredHandlers);
    }

    /** Registers a process; the same incarnation registering again gets its session back. */
    public Session register(String credential, Registration registration) {
        Set<String> missing = new TreeSet<>(requiredHandlers);
        registration.handlers().forEach(missing::remove);
        if (!missing.isEmpty()) {
            throw new Problem(HttpStatus.CONFLICT, WorkerProblems.HANDLERS_MISSING,
                    "this server runs handlers the worker does not: " + String.join(", ", missing));
        }
        String workerId = credential + ":" + registration.instance();
        long expiryMillis = properties.sessionExpiry().toMillis();
        try {
            return tx.execute(status -> {
                lockWorker(workerId);
                jdbc.sql("DELETE FROM worker_session WHERE credential = :c AND last_seen < now() - interval '1 hour'")
                        .param("c", credential).update();
                Map<String, Object> current = jdbc.sql("""
                        SELECT session_id, incarnation,
                               last_seen > now() - :expiry * interval '1 millisecond' AS live
                        FROM worker_session
                        WHERE worker_id = :w AND ended_at IS NULL AND replaced_at IS NULL
                        FOR UPDATE""")
                        .param("w", workerId).param("expiry", expiryMillis)
                        .query().listOfRows().stream().findFirst().orElse(null);
                if (current != null) {
                    UUID id = (UUID) current.get("session_id");
                    if (registration.incarnation().equals(current.get("incarnation"))) {
                        jdbc.sql("UPDATE worker_session SET last_seen = now() WHERE session_id = :s")
                                .param("s", id).update();
                        return session(id, workerId, credential, registration);
                    }
                    if (Boolean.TRUE.equals(current.get("live"))) {
                        throw new Problem(HttpStatus.CONFLICT, WorkerProblems.WORKER_ID_IN_USE, "worker id '"
                                + workerId + "' has a live session of another process; retry after it expires ("
                                + expiryMillis + " ms without a heartbeat)", expiryMillis);
                    }
                    jdbc.sql("UPDATE worker_session SET replaced_at = now() WHERE session_id = :s")
                            .param("s", id).update();
                }
                UUID id = UUID.randomUUID();
                jdbc.sql("""
                        INSERT INTO worker_session (session_id, worker_id, credential, incarnation, kind, version,
                                                    handlers, concurrency)
                        VALUES (:s, :w, :c, :i, :kind, :version, CAST(:handlers AS text[]), :concurrency)""")
                        .param("s", id).param("w", workerId).param("c", credential)
                        .param("i", registration.incarnation()).param("kind", registration.kind())
                        .param("version", registration.version())
                        .param("handlers", textArray(registration.handlers()))
                        .param("concurrency", registration.concurrency()).update();
                return session(id, workerId, credential, registration);
            });
        } catch (DuplicateKeyException e) {
            // A concurrent registration of the same worker id won the unique index.
            throw new Problem(HttpStatus.CONFLICT, WorkerProblems.WORKER_ID_IN_USE,
                    "worker id '" + workerId + "' is being registered by another process", expiryMillis);
        }
    }

    private Session session(UUID id, String workerId, String credential, Registration registration) {
        Session session = new Session(id, workerId, credential, registration.incarnation(),
                registration.concurrency(), true, true);
        identities.put(id, session);
        seenAt.put(id, System.nanoTime());
        return session;
    }

    /**
     * The session for task calls: any session of this credential, current or not (a replaced process's in-flight
     * outcome is still recorded; its lease tokens are bound to the same worker id).
     */
    public Session identify(UUID sessionId, String credential) {
        Session cached = sessionId == null ? null : identities.get(sessionId);
        if (cached != null) {
            if (!cached.credential().equals(credential)) {
                throw unknown();
            }
            return cached;
        }
        Session session = load(sessionId, credential);
        identities.put(sessionId, session);
        return session;
    }

    /** The session for claims and reconciliation: the current, live session of this credential. */
    public Session requireCurrent(UUID sessionId, String credential) {
        Session session = load(sessionId, credential);
        if (!session.current()) {
            throw new Problem(HttpStatus.CONFLICT, WorkerProblems.SESSION_REPLACED,
                    "this session was replaced or ended; the process must stop claiming");
        }
        if (!session.live()) {
            throw unknown();
        }
        return session;
    }

    /** Keeps the session alive; written at most once per half heartbeat interval per session and replica. */
    public void seen(Session session) {
        long now = System.nanoTime();
        Long last = seenAt.get(session.sessionId());
        if (last != null && now - last < properties.heartbeatInterval().toNanos() / 2) {
            return;
        }
        seenAt.put(session.sessionId(), now);
        jdbc.sql("UPDATE worker_session SET last_seen = now() WHERE session_id = :s AND credential = :c")
                .param("s", session.sessionId()).param("c", session.credential()).update();
    }

    public void end(Session session) {
        tx.executeWithoutResult(status -> {
            lockWorker(session.workerId());
            jdbc.sql("UPDATE worker_session SET ended_at = coalesce(ended_at, now()) WHERE session_id = :s "
                    + "AND credential = :c").param("s", session.sessionId()).param("c", session.credential()).update();
        });
    }

    /**
     * Waits for a claim of this worker id that is under way: a session is never replaced or ended in the middle of its
     * claim, so the claims of other workers may count on its concurrency ({@link WorkerApiService#claim}). Unlike a
     * claim this waits in the database, holding a connection, for at most the one claim transaction in front of it.
     */
    private void lockWorker(String workerId) {
        jdbc.sql("SELECT pg_advisory_xact_lock(" + WorkerApiService.WORKER_LOCK_CLASS + ", hashtext(:w))")
                .param("w", workerId).query().listOfRows();
    }

    private Session load(UUID sessionId, String credential) {
        if (sessionId == null) {
            throw unknown();
        }
        return jdbc.sql("""
                SELECT session_id, worker_id, credential, incarnation, concurrency,
                       ended_at IS NULL AND replaced_at IS NULL AS current,
                       last_seen > now() - :expiry * interval '1 millisecond' AS live
                FROM worker_session WHERE session_id = :s AND credential = :c""")
                .param("s", sessionId).param("c", credential)
                .param("expiry", properties.sessionExpiry().toMillis())
                .query((rs, n) -> new Session(rs.getObject("session_id", UUID.class), rs.getString("worker_id"),
                        rs.getString("credential"), rs.getObject("incarnation", UUID.class), rs.getInt("concurrency"),
                        rs.getBoolean("current"), rs.getBoolean("live")))
                .optional().orElseThrow(SessionService::unknown);
    }

    private static Problem unknown() {
        return new Problem(HttpStatus.NOT_FOUND, WorkerProblems.SESSION_UNKNOWN,
                "no such session for this credential; register again");
    }

    static String textArray(List<String> values) {
        StringBuilder out = new StringBuilder("{");
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) {
                out.append(',');
            }
            out.append('"').append(values.get(i).replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
        }
        return out.append('}').toString();
    }
}
