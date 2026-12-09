package dev.flowyard.api.trigger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.flowyard.api.leader.LeaderProperties;
import dev.flowyard.api.workflow.LimitsProperties;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.UUID;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;

/** Startup validation of {@code flowyard.triggers.*} and the secret box (ADR 0008, tests 16 and 19). */
class TriggerSettingsTest {

    private static final LeaderProperties LEADER = LeaderProperties.defaults();
    private static final LimitsProperties LIMITS = Replica.limits();

    private record P(boolean enabled, Duration poll, Duration misfire, Duration minCron, Duration statement,
            Duration idle, Duration lock, Duration retention, int maxBody, String key) {

        static P defaults() {
            return new P(true, Duration.ofSeconds(1), Duration.ofSeconds(60), Duration.ofSeconds(10),
                    Duration.ofSeconds(10), Duration.ofSeconds(5), Duration.ofSeconds(2), Duration.ofDays(30), 65536,
                    null);
        }

        TriggerProperties build() {
            TriggerProperties.Webhook w = TriggerProperties.Webhook.defaults();
            return new TriggerProperties(enabled, poll, misfire, minCron, statement, idle, lock, 1000, retention,
                    1000, Duration.ofMinutes(10), key, null, new TriggerProperties.Webhook(maxBody,
                            w.timestampTolerance(), w.defaultRateLimitPerMinute(), w.preauthPerSecond(),
                            w.preauthGlobalPerSecond(), w.secretRotationGrace(), w.secretCacheTtl()));
        }
    }

    private static void refused(UnaryOperator<P> change, String message) {
        assertThatThrownBy(() -> change.apply(P.defaults()).build().validate(LEADER, LIMITS))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining(message);
    }

    @Test
    void theDefaultsAreValidAndMeetTheTimingBound() {
        P.defaults().build().validate(LEADER, LIMITS);
        assertThat(TriggerProperties.defaults().minimumMisfireThreshold(LEADER)).isEqualTo(Duration.ofSeconds(34));
    }

    @Test
    void everyRefusedConfigurationIsRefused() {
        refused(p -> new P(p.enabled(), Duration.ofMillis(100), p.misfire(), p.minCron(), p.statement(), p.idle(),
                p.lock(), p.retention(), p.maxBody(), p.key()), "poll-interval");
        refused(p -> new P(p.enabled(), p.poll(), Duration.ofSeconds(33), p.minCron(), p.statement(), p.idle(),
                p.lock(), p.retention(), p.maxBody(), p.key()), "misfire-threshold");
        refused(p -> new P(p.enabled(), p.poll(), p.misfire(), Duration.ofMillis(500), p.statement(), p.idle(),
                p.lock(), p.retention(), p.maxBody(), p.key()), "min-cron-interval");
        refused(p -> new P(p.enabled(), p.poll(), p.misfire(), p.minCron(), p.statement(), Duration.ofMillis(500),
                p.lock(), p.retention(), p.maxBody(), p.key()), "firing-idle-timeout");
        refused(p -> new P(p.enabled(), p.poll(), p.misfire(), p.minCron(), p.statement(), p.idle(),
                Duration.ofSeconds(10), p.retention(), p.maxBody(), p.key()), "firing-lock-timeout");
        refused(p -> new P(p.enabled(), p.poll(), p.misfire(), p.minCron(), p.statement(), p.idle(), p.lock(),
                Duration.ofMinutes(5), p.maxBody(), p.key()), "history-retention");
        refused(p -> new P(p.enabled(), p.poll(), p.misfire(), p.minCron(), p.statement(), p.idle(), p.lock(),
                p.retention(), 2_000_000, p.key()), "max-body-bytes");
        refused(p -> new P(p.enabled(), p.poll(), p.misfire(), p.minCron(), p.statement(), p.idle(), p.lock(),
                p.retention(), p.maxBody(), Base64.getEncoder().encodeToString(new byte[16])), "32 random bytes");
        refused(p -> new P(p.enabled(), p.poll(), p.misfire(), p.minCron(), p.statement(), p.idle(), p.lock(),
                p.retention(), p.maxBody(), "not base64 !!"), "32 random bytes");
        refused(p -> new P(p.enabled(), p.poll(), p.misfire(), p.minCron(), p.statement(), p.idle(), p.lock(),
                p.retention(), p.maxBody(), SecretBox.DOCUMENTED_EXAMPLES.iterator().next()), "example");
    }

    @Test
    void theSecretBoxBindsCiphertextsToTriggerAndRevisionAndPicksTheKeyById() {
        String k1 = Replica.KEY;
        String k2 = Replica.OTHER_KEY;
        SecretBox first = new SecretBox(k1, null);
        UUID id = UUID.randomUUID();
        String secret = SecretBox.generateSecret();
        assertThat(secret).startsWith("fys_").hasSize(47);
        SecretBox.Sealed sealed = first.seal(id, 3, secret);
        assertThat(sealed.keyId()).hasSize(8);
        assertThat(first.open(id, 3, sealed.ciphertext(), sealed.keyId())).isEqualTo(secret);
        assertThat(first.open(id, 4, sealed.ciphertext(), sealed.keyId())).isNull();
        assertThat(first.open(UUID.randomUUID(), 3, sealed.ciphertext(), sealed.keyId())).isNull();
        SecretBox rotated = new SecretBox(k2, k1);
        assertThat(rotated.open(id, 3, sealed.ciphertext(), sealed.keyId())).isEqualTo(secret);
        assertThat(rotated.isCurrent(sealed.keyId())).isFalse();
        assertThat(new SecretBox(k2, null).open(id, 3, sealed.ciphertext(), sealed.keyId())).isNull();
        assertThat(new String(Base64.getDecoder().decode(SecretBox.DOCUMENTED_EXAMPLES.iterator().next()),
                StandardCharsets.US_ASCII)).hasSize(32);
    }

    /** Review findings: sub-millisecond timeouts truncate to 0 ("no timeout") or to equal values in SET LOCAL. */
    @Test
    void timeoutsAreValidatedInTheMillisecondsPostgresReceives() {
        refused(p -> new P(p.enabled(), p.poll(), p.misfire(), p.minCron(), p.statement(), p.idle(),
                Duration.ofNanos(500_000), p.retention(), p.maxBody(), p.key()), "firing-lock-timeout");
        refused(p -> new P(p.enabled(), p.poll(), p.misfire(), p.minCron(), Duration.ofNanos(1_900_000), p.idle(),
                Duration.ofNanos(1_500_000), p.retention(), p.maxBody(), p.key()), "firing-lock-timeout");
        refused(p -> new P(p.enabled(), p.poll(), Duration.ofDays(60), p.minCron(), Duration.ofDays(30), p.idle(),
                p.lock(), Duration.ofDays(60), p.maxBody(), p.key()), "between 1ms");
    }

    /** Review finding: the public example key is refused however it is spelled. */
    @Test
    void theExampleKeyIsRefusedWithAndWithoutPadding() {
        String padded = SecretBox.DOCUMENTED_EXAMPLES.iterator().next();
        String unpadded = padded.replace("=", "");
        assertThat(Base64.getDecoder().decode(unpadded)).hasSize(32);
        refused(p -> new P(p.enabled(), p.poll(), p.misfire(), p.minCron(), p.statement(), p.idle(), p.lock(),
                p.retention(), p.maxBody(), unpadded), "example");
        assertThatThrownBy(() -> SecretBox.parseKey(unpadded, "FLOWYARD_TRIGGERS_SECRET_KEY_PREVIOUS"))
                .hasMessageContaining("example");
        assertThatThrownBy(() -> new SecretBox(Replica.KEY, " " + padded + " ")).hasMessageContaining("example");
    }
}
