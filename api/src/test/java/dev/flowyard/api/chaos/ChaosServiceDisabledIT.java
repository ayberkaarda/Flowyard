package dev.flowyard.api.chaos;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.flowyard.api.PostgresIT;
import dev.flowyard.api.web.NotFoundException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Chaos off in the API refuses every action by itself, not only through the route filter: even for a worker that
 * reports itself (started with chaos on, sharing the database).
 */
class ChaosServiceDisabledIT extends PostgresIT {

    @Autowired
    private ChaosService service;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void actionsAreRefusedWhileChaosIsOffEvenForALiveWorker() {
        jdbc.update("INSERT INTO chaos_worker (worker_id, incarnation, last_seen) VALUES ('svc-w1', gen_random_uuid(), "
                + "now()) ON CONFLICT (worker_id) DO UPDATE SET last_seen = now()");
        try {
            assertThatThrownBy(() -> service.killWorker("svc-w1", null)).isInstanceOf(NotFoundException.class);
            assertThatThrownBy(() -> service.stallDatabase(5)).isInstanceOf(NotFoundException.class);
            org.assertj.core.api.Assertions.assertThat(jdbc.queryForObject(
                    "SELECT count(*) FROM chaos_command WHERE worker_id = 'svc-w1'", Long.class)).isZero();
        } finally {
            jdbc.update("DELETE FROM chaos_worker WHERE worker_id = 'svc-w1'");
        }
    }
}
