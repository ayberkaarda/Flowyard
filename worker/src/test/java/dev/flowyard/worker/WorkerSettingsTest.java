package dev.flowyard.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import dev.flowyard.worker.exec.ClaimPolicy;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/** Worker settings are validated at startup with messages that name the property. */
class WorkerSettingsTest {

    private static WorkerProperties props(int concurrency, Duration lease, Duration heartbeat) {
        return new WorkerProperties("w", true, concurrency, Duration.ofMillis(200), Duration.ofSeconds(2), lease,
                heartbeat, Duration.ofSeconds(20), null, ClaimPolicy.FAIR, 16, 64, Duration.ofMillis(100));
    }

    @Test
    void heartbeatMustBeShorterThanHalfTheLease() {
        assertThatCode(() -> props(8, Duration.ofSeconds(30), Duration.ofSeconds(10))).doesNotThrowAnyException();
        assertThatThrownBy(() -> props(8, Duration.ofSeconds(30), Duration.ofSeconds(15)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("flowyard.worker.heartbeat-interval (PT15S)")
                .hasMessageContaining("half of lease-duration (PT30S)");
        assertThatThrownBy(() -> props(8, Duration.ofSeconds(30), Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void poolMustHoldAHeartbeatAndALogWritePerSlotPlusTheClaim() {
        WorkerProperties properties = props(8, Duration.ofSeconds(30), Duration.ofSeconds(10));
        assertThat(properties.requiredPoolSize()).isEqualTo(17);
        try (HikariDataSource small = new HikariDataSource()) {
            small.setMaximumPoolSize(12);
            assertThatThrownBy(() -> WorkerConfig.checkPool(small, properties))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("maximum-pool-size (FLOWYARD_DB_POOL_SIZE) is 12")
                    .hasMessageContaining("needs at least 17");
        }
        try (HikariDataSource enough = new HikariDataSource()) {
            enough.setMaximumPoolSize(17);
            enough.addDataSourceProperty("socketTimeout", "10");
            assertThatCode(() -> WorkerConfig.checkPool(enough, properties)).doesNotThrowAnyException();
        }
    }
}
