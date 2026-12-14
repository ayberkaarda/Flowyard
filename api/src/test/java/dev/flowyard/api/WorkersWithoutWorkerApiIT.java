package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

/** {@code GET /workers} on a replica whose worker API is off: the route exists and lists the database's workers. */
class WorkersWithoutWorkerApiIT extends PostgresIT {

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void theRegistryAnswersWithoutTheWorkerApi() {
        String id = uniqueName("process");
        jdbc.update("""
                INSERT INTO worker_process (incarnation, worker_id, kind, handlers, concurrency, report_millis,
                                            started_at)
                VALUES (gen_random_uuid(), ?, 'java', '{echo}', 2, 10000, now())""", id);
        try {
            ResponseEntity<String> response = get("/workers");
            assertThat(response.getStatusCode().value()).isEqualTo(200);
            assertThat(json(response).path("workers")).filteredOn(w -> w.path("workerId").asText().equals(id))
                    .singleElement().satisfies((JsonNode worker) -> {
                        assertThat(worker.path("connection").asText()).isEqualTo("database");
                        assertThat(worker.path("state").asText()).isEqualTo("live");
                        assertThat(worker.get("version").isNull()).isTrue();
                        assertThat(worker.get("credential").isNull()).isTrue();
                    });
        } finally {
            jdbc.update("DELETE FROM worker_process WHERE worker_id = ?", id);
        }
    }
}
