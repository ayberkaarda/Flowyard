package dev.flowyard.api.leader;

import dev.flowyard.api.web.ServiceUnavailableException;
import java.lang.management.ManagementFactory;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * {@code GET /cluster}: the replicas, the leader and the last term, read from the database's own session state. A
 * replica is a session whose {@code application_name} is {@code flowyard-control/<instanceId>}; the leader is the
 * session holding the leader lock. One read on a pooled connection with a 1 s statement timeout.
 */
public class ClusterService {

    /** At most this many replicas are listed. */
    static final int MAX_INSTANCES = 50;

    static final String INSTANCES = """
            SELECT substr(a.application_name, %d) AS instance_id, a.backend_start, l.pid IS NOT NULL AS leader
            FROM pg_stat_activity a
            LEFT JOIN pg_locks l ON l.pid = a.pid AND %s
            WHERE a.datname = current_database() AND starts_with(a.application_name, '%s')
            ORDER BY leader DESC, a.backend_start, a.pid
            LIMIT %d""".formatted(LeaderElector.APPLICATION_PREFIX.length() + 1,
            AdvisoryLocks.heldInThisDatabase(AdvisoryLocks.LEADER), LeaderElector.APPLICATION_PREFIX, MAX_INSTANCES);

    static final String LAST_TERM =
            "SELECT epoch, instance_id, acquired_at FROM control_plane_leader WHERE id = 1";

    public record Instance(String instanceId, String role, OffsetDateTime connectedAt) {
    }

    public record TermView(long epoch, String instanceId, OffsetDateTime since) {
    }

    public record Timing(long acquireIntervalMillis, long demoteAfterMillis, long sessionTimeoutMillis) {
    }

    public record Cluster(String servedBy, String leaderInstanceId, TermView term, List<Instance> instances,
            Timing timing) {
    }

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final String instanceId;
    private final LeaderProperties properties;
    private final OffsetDateTime startedAt = Instant.ofEpochMilli(ManagementFactory.getRuntimeMXBean().getStartTime())
            .atOffset(ZoneOffset.UTC);

    public ClusterService(JdbcClient jdbc, TransactionTemplate tx, String instanceId, LeaderProperties properties) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.instanceId = instanceId;
        this.properties = properties;
    }

    public Cluster read() {
        Timing timing = new Timing(properties.acquireInterval().toMillis(), properties.demoteAfter().toMillis(),
                properties.sessionTimeout().toMillis());
        if (!properties.enabled()) {
            return new Cluster(instanceId, instanceId, null, List.of(new Instance(instanceId, "leader", startedAt)),
                    timing);
        }
        try {
            return tx.execute(status -> {
                jdbc.sql("SELECT set_config('statement_timeout', '1s', true)").query().singleValue();
                List<Instance> instances = new ArrayList<>();
                String[] leader = {null};
                jdbc.sql(INSTANCES).query((rs, row) -> {
                    boolean leads = rs.getBoolean("leader");
                    String id = rs.getString("instance_id");
                    if (leads && leader[0] == null) {
                        leader[0] = id;
                    }
                    instances.add(new Instance(id, leads ? "leader" : "standby",
                            rs.getObject("backend_start", OffsetDateTime.class)));
                    return null;
                }).list();
                TermView term = jdbc.sql(LAST_TERM).query((rs, row) -> rs.getLong("epoch") == 0 ? null
                        : new TermView(rs.getLong("epoch"), rs.getString("instance_id"),
                                rs.getObject("acquired_at", OffsetDateTime.class))).optional().orElse(null);
                return new Cluster(instanceId, leader[0], term, instances, timing);
            });
        } catch (DataAccessException | TransactionException e) {
            throw new ServiceUnavailableException("the cluster state could not be read from the database", e);
        }
    }
}
