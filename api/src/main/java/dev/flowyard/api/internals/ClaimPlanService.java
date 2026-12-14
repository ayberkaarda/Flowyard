package dev.flowyard.api.internals;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.flowyard.common.execution.ExecutionSql;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Semaphore;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/**
 * {@code EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON)} of the claim's row selection ({@link ExecutionSql#CLAIM_CANDIDATES}
 * with {@code LIMIT 1}), run inside a transaction that is always rolled back. {@code ANALYZE} executes the
 * selection, so it may lock one READY row ({@code FOR UPDATE SKIP LOCKED}) for the microseconds until the rollback:
 * nothing is updated, no event is written, and a concurrent claimer simply skips that row. The statement is a
 * constant; no request input reaches SQL.
 */
@Service
class ClaimPlanService {

    /** The text that is explained: the worker's candidate selection with a fixed limit of 1. */
    static final String QUERY = ExecutionSql.CLAIM_CANDIDATES.replace(":limit", "1");

    /**
     * The fair claim's selection (ADR 0010) with a limit of 1, the default slack and walk, from the first tenant;
     * the worker id only seeds the tie hash.
     */
    static final String FAIR_QUERY = ExecutionSql.CLAIM_FAIR_CANDIDATES
            .replace(":workerId", "'claim-plan'")
            .replace(":startKey", "''")
            .replace(":maxTenants", "32")
            .replace(":slack", "16")
            .replace(":limit", "1");

    private static final String EXPLAIN = "EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) ";
    private static final Set<String> INDEX_NODES = Set.of("Index Scan", "Index Only Scan", "Bitmap Index Scan");

    /**
     * {@code policy}: {@code fifo} or {@code fair}; {@code lanesWalked}: the lanes the fair claim's walk visited
     * (null for {@code fifo}).
     */
    record ClaimPlan(String query, JsonNode plan, boolean usesPartialIndex, List<String> partialIndexes,
            List<String> indexesUsed, long readyCount, double planningTimeMs, double executionTimeMs,
            Instant capturedAt, String policy, Long lanesWalked) {
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ObjectMapper mapper;
    /** One plan at a time: the endpoint is a diagnostic, not something to hammer the database with. */
    private final Semaphore permit = new Semaphore(1);

    ClaimPlanService(JdbcTemplate jdbc, TransactionTemplate tx, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.mapper = mapper;
    }

    ClaimPlan capture() {
        return capture("fifo");
    }

    /** Explains the selection of {@code policy} ({@code fifo} or {@code fair}). */
    ClaimPlan capture(String policy) {
        boolean fair = "fair".equals(policy);
        String query = fair ? FAIR_QUERY : QUERY;
        if (!permit.tryAcquire()) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "a claim plan is already being captured");
        }
        try {
            return tx.execute(status -> {
                status.setRollbackOnly();
                jdbc.queryForObject("SELECT set_config('statement_timeout', '5s', true)", String.class);
                jdbc.queryForObject("SELECT set_config('lock_timeout', '1s', true)", String.class);
                List<String> partial = readyPartialIndexes();
                long ready = jdbc.queryForObject("SELECT count(*) FROM task_instance WHERE state = 'READY'",
                        Long.class);
                String json = jdbc.queryForObject(EXPLAIN + query, String.class);
                JsonNode root = parse(json).path(0);
                List<String> used = new ArrayList<>(indexesUsed(root.path("Plan")));
                boolean usesPartial = used.stream().anyMatch(partial::contains);
                return new ClaimPlan(query, root, usesPartial, partial, used, ready,
                        root.path("Planning Time").asDouble(), root.path("Execution Time").asDouble(),
                        Instant.now(), fair ? "fair" : "fifo", fair ? lanesWalked(root.path("Plan")) : null);
            });
        } catch (DataAccessException | TransactionException e) {
            // A held table lock (for example a chaos stall), a slow database or no free connection: try again later.
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "the claim plan could not be captured now (database busy); retry later");
        } finally {
            permit.release();
        }
    }

    /** Partial indexes of task_instance whose predicate is exactly {@code state = 'READY'}, whatever their name. */
    private List<String> readyPartialIndexes() {
        List<String> names = new ArrayList<>();
        jdbc.query("""
                        SELECT c.relname, pg_get_expr(i.indpred, i.indrelid) AS predicate
                        FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
                        WHERE i.indrelid = 'task_instance'::regclass AND i.indpred IS NOT NULL
                        ORDER BY c.relname""",
                rs -> {
                    if (isReadyPredicate(rs.getString("predicate"))) {
                        names.add(rs.getString("relname"));
                    }
                });
        return names;
    }

    /** {@code (state = 'READY'::text)} as PostgreSQL prints it, ignoring parentheses, spaces and the cast. */
    static boolean isReadyPredicate(String predicate) {
        if (predicate == null) {
            return false;
        }
        String normalized = predicate.replaceAll("[()\\s]", "").replaceAll("::[a-z]+(varying)?", "");
        return normalized.equals("state='READY'");
    }

    /** Rows of the walk's {@code Recursive Union} node: the lanes the fair claim visited. */
    static Long lanesWalked(JsonNode plan) {
        if (plan == null || !plan.isObject()) {
            return null;
        }
        if ("Recursive Union".equals(plan.path("Node Type").asText())) {
            return plan.path("Actual Rows").asLong();
        }
        for (JsonNode child : plan.path("Plans")) {
            Long found = lanesWalked(child);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    /** Index names of every index scan node in the plan tree, in plan order. */
    static Set<String> indexesUsed(JsonNode plan) {
        Set<String> names = new LinkedHashSet<>();
        collect(plan, names);
        return names;
    }

    private static void collect(JsonNode node, Set<String> names) {
        if (node == null || !node.isObject()) {
            return;
        }
        if (INDEX_NODES.contains(node.path("Node Type").asText()) && node.hasNonNull("Index Name")) {
            names.add(node.get("Index Name").asText());
        }
        for (JsonNode child : node.path("Plans")) {
            collect(child, names);
        }
    }

    private JsonNode parse(String json) {
        try {
            return mapper.readTree(json);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("EXPLAIN returned no JSON", e);
        }
    }
}
