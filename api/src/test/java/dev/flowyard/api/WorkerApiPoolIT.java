package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import dev.flowyard.api.WorkerClient.Response;
import dev.flowyard.api.workerapi.WorkerApiDatabase;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

/** A worker API whose pool of two connections is used up in the middle of a call. */
@TestPropertySource(properties = {"flowyard.worker-api.db-pool-size=2", "flowyard.worker-api.connection-timeout=1s"})
class WorkerApiPoolIT extends WorkerApiITBase {

    @Autowired
    private WorkerApiDatabase database;

    @Autowired
    private MeterRegistry meters;

    private static void await(String what, BooleanSupplier condition) {
        long until = System.nanoTime() + 10_000_000_000L;
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as(what).isLessThan(until);
            sleep(5);
        }
    }

    private CompletableFuture<Connection> takeConnection() {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return database.pool().getConnection();
            } catch (java.sql.SQLException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    private double timeouts() {
        return meters.get("hikaricp.connections.timeout").tag("pool", "worker-api").counter().count();
    }

    /** The success is not at fault: its last attempt must not end in the dead-letter queue. */
    @Test
    void aSuccessWhoseTransactionGetsNoConnectionIsHandedBack() throws Exception {
        WorkerClient client = registered("pool", 1);
        UUID run = startOneTask("echo", "1", "\"maxAttempts\":1");
        JsonNode task = claimTaskOf(client, run);
        String id = task.path("taskId").asText();
        double timeouts = timeouts();
        CompletableFuture<Response> complete;
        CompletableFuture<Connection> first;
        CompletableFuture<Connection> second;
        try (Connection holder = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword())) {
            holder.setAutoCommit(false);
            try (PreparedStatement lock = holder.prepareStatement(
                    "SELECT 1 FROM task_instance WHERE id = ?::uuid FOR UPDATE")) {
                lock.setString(1, id);
                lock.execute();
            }
            // So many lines are written before the outcome, and wait here for the task's row.
            complete = CompletableFuture.supplyAsync(() -> client.post("/worker/v1/tasks/" + id + "/complete",
                    "{\"leaseToken\":\"" + task.path("leaseToken").asText() + "\",\"attempt\":1,\"output\":1,\"logs\":["
                            + String.join(",", Collections.nCopies(20, "{\"level\":\"INFO\",\"message\":\"x\"}"))
                            + "]}"));
            // The leader's loops may wait for the same row, so only the statement that writes the lines counts.
            await("the lines wait for the row", () -> jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity "
                    + "WHERE wait_event_type = 'Lock' AND datname = current_database() "
                    + "AND query LIKE '%INSERT INTO task_log%'", Integer.class) > 0);
            first = takeConnection();
            first.get(5, TimeUnit.SECONDS);
            // Waits for the connection of the lines and gets it before the call can ask for another one.
            second = takeConnection();
            await("the next in line", () -> database.pool().getHikariPoolMXBean().getThreadsAwaitingConnection() == 1);
            holder.commit();
        }
        Connection taken = second.get(5, TimeUnit.SECONDS);
        await("the transaction of the success gives up", () -> timeouts() > timeouts);
        taken.close();
        first.get().close();

        assertThat(complete.get(10, TimeUnit.SECONDS).result()).isEqualTo("released");
        assertThat(jdbc.queryForList("SELECT state || ' attempt ' || attempt || ' releases ' || release_count "
                + "FROM task_instance WHERE id = ?::uuid", String.class, id))
                .isEqualTo(List.of("READY attempt 0 releases 1"));
        assertThat(client.complete(claimTaskOf(client, run), "1").result()).isEqualTo("succeeded");
    }
}
