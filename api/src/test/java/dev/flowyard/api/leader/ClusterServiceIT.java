package dev.flowyard.api.leader;

import static dev.flowyard.api.leader.TestDatabases.await;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.flowyard.api.leader.ClusterService.Cluster;
import dev.flowyard.api.leader.ClusterService.Instance;
import dev.flowyard.api.leader.TestDatabases.Db;
import dev.flowyard.api.web.ServiceUnavailableException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** {@code GET /cluster} with one and two electors, during a vacancy and without election (ADR 0007, test 14). */
@Timeout(60)
class ClusterServiceIT {

    private final List<LeaderElector> electors = new ArrayList<>();
    private Db db;

    @AfterEach
    void cleanUp() {
        electors.forEach(LeaderElector::stop);
        if (db != null) {
            db.close();
        }
    }

    private LeaderElector elector(String id) {
        LeaderElector elector = new LeaderElector(db.details(), LeaderElectionIT.FAST, id, List.of(),
                new SimpleMeterRegistry());
        electors.add(elector);
        elector.start();
        return elector;
    }

    private ClusterService service(String servedBy, LeaderProperties properties) {
        return new ClusterService(db.client(), db.tx(), servedBy, properties);
    }

    @Test
    void oneAndTwoElectors() {
        db = TestDatabases.create();
        LeaderElector a = elector("replica-a");
        await("a leads", Duration.ofSeconds(5), a::isLeader);
        Cluster one = service("replica-a", LeaderElectionIT.FAST).read();
        assertThat(one.servedBy()).isEqualTo("replica-a");
        assertThat(one.leaderInstanceId()).isEqualTo("replica-a");
        assertThat(one.term().epoch()).isEqualTo(1);
        assertThat(one.term().instanceId()).isEqualTo("replica-a");
        assertThat(one.term().since()).isNotNull();
        assertThat(one.instances()).extracting(Instance::instanceId, Instance::role)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("replica-a", "leader"));
        assertThat(one.timing().acquireIntervalMillis()).isEqualTo(200);
        assertThat(one.timing().demoteAfterMillis()).isEqualTo(1400);
        assertThat(one.timing().sessionTimeoutMillis()).isEqualTo(2400);

        elector("replica-b");
        Cluster two = service("replica-b", LeaderElectionIT.FAST).read();
        assertThat(two.servedBy()).isEqualTo("replica-b");
        assertThat(two.leaderInstanceId()).isEqualTo("replica-a");
        assertThat(two.instances()).extracting(Instance::instanceId, Instance::role).containsExactly(
                org.assertj.core.groups.Tuple.tuple("replica-a", "leader"),
                org.assertj.core.groups.Tuple.tuple("replica-b", "standby"));
        assertThat(two.instances()).allSatisfy(instance -> assertThat(instance.connectedAt()).isNotNull());
    }

    @Test
    void duringAVacancyNobodyIsLeader() throws Exception {
        db = TestDatabases.create();
        // A foreign session holds the lock: the replicas are connected but none can lead.
        try (Connection foreign = DriverManager.getConnection(db.url(), TestDatabases.POSTGRES.getUsername(),
                TestDatabases.POSTGRES.getPassword()); Statement s = foreign.createStatement()) {
            s.execute("SELECT pg_advisory_lock(1179408708, 1)");
            elector("replica-a");
            elector("replica-b");
            Cluster vacancy = service("replica-a", LeaderElectionIT.FAST).read();
            assertThat(vacancy.leaderInstanceId()).isNull();
            assertThat(vacancy.term()).isNull();
            assertThat(vacancy.instances()).extracting(Instance::role).containsExactly("standby", "standby");
        }
        await("someone leads once the lock is free", Duration.ofSeconds(5),
                () -> electors.stream().anyMatch(LeaderElector::isLeader));
        assertThat(service("replica-a", LeaderElectionIT.FAST).read().leaderInstanceId()).isNotNull();
    }

    @Test
    void withoutElectionTheReplicaIsItsOwnLeader() {
        db = TestDatabases.create();
        LeaderProperties disabled = new LeaderProperties(false, Duration.ofSeconds(1), Duration.ofSeconds(1),
                Duration.ofSeconds(4), Duration.ofSeconds(6));
        Cluster cluster = service("solo", disabled).read();
        assertThat(cluster.leaderInstanceId()).isEqualTo("solo");
        assertThat(cluster.term()).isNull();
        assertThat(cluster.instances()).singleElement().satisfies(instance -> {
            assertThat(instance.instanceId()).isEqualTo("solo");
            assertThat(instance.role()).isEqualTo("leader");
        });
    }

    @Test
    void anUnreachableDatabaseIsUnavailable() {
        db = TestDatabases.create();
        ClusterService service = service("replica-a", LeaderElectionIT.FAST);
        db.close();
        assertThatThrownBy(service::read).isInstanceOf(ServiceUnavailableException.class);
        db = null;
    }
}
