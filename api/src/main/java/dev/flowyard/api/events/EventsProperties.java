package dev.flowyard.api.events;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Live event stream settings ({@code flowyard.events.*}).
 *
 * @param enabled               read the event outbox (without it {@code /events} only sends keepalives)
 * @param keepalive             interval of the {@code : keepalive} comment on every stream
 * @param queueCapacity         events buffered per subscriber; a subscriber that falls this far behind is dropped
 * @param maxSubscribers        concurrent streams per API instance; further requests get 503
 * @param reconnectMinBackoff   first wait before the reader connection is re-opened after a failure
 * @param reconnectMaxBackoff   cap of the doubling reconnect wait
 * @param pollInterval          how often the outbox is read while at least one stream is open
 * @param idlePollInterval      how often the reader only advances its snapshot while no stream is open
 * @param outboxRetention       minimum age of an outbox row before the cleaner may delete it
 * @param outboxCleanupInterval pause between two cleaner passes; a reader that does not poll within half of it
 *                              tells its streams to resync
 * @param outboxCleanupBatch    rows deleted per statement of a cleaner pass
 * @param outboxCleanupMaxBatches statements per cleaner pass at most; a larger backlog is finished by the next passes
 */
@ConfigurationProperties(prefix = "flowyard.events")
public record EventsProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("15s") Duration keepalive,
        @DefaultValue("1024") int queueCapacity,
        @DefaultValue("1000") int maxSubscribers,
        @DefaultValue("200ms") Duration reconnectMinBackoff,
        @DefaultValue("5s") Duration reconnectMaxBackoff,
        @DefaultValue("20ms") Duration pollInterval,
        @DefaultValue("500ms") Duration idlePollInterval,
        @DefaultValue("30s") Duration outboxRetention,
        @DefaultValue("10s") Duration outboxCleanupInterval,
        @DefaultValue("10000") int outboxCleanupBatch,
        @DefaultValue("10") int outboxCleanupMaxBatches) {

    /** Shortest allowed {@link #outboxCleanupInterval()}. */
    public static final Duration MIN_CLEANUP_INTERVAL = Duration.ofSeconds(2);

    public EventsProperties {
        if (outboxCleanupInterval.compareTo(MIN_CLEANUP_INTERVAL) < 0) {
            throw new IllegalArgumentException("flowyard.events.outbox-cleanup-interval must be at least "
                    + MIN_CLEANUP_INTERVAL + ", is " + outboxCleanupInterval);
        }
        Duration stall = outboxCleanupInterval.dividedBy(2);
        if (pollInterval.isNegative() || pollInterval.isZero() || pollInterval.compareTo(stall) >= 0) {
            throw new IllegalArgumentException("flowyard.events.poll-interval must be positive and below half of "
                    + "flowyard.events.outbox-cleanup-interval (" + stall + "), is " + pollInterval);
        }
        if (idlePollInterval.isNegative() || idlePollInterval.isZero() || idlePollInterval.compareTo(stall) >= 0) {
            throw new IllegalArgumentException("flowyard.events.idle-poll-interval must be positive and below half "
                    + "of flowyard.events.outbox-cleanup-interval (" + stall + "), is " + idlePollInterval);
        }
        if (outboxRetention.isNegative()) {
            throw new IllegalArgumentException("flowyard.events.outbox-retention must not be negative");
        }
        if (outboxCleanupBatch < 1) {
            throw new IllegalArgumentException("flowyard.events.outbox-cleanup-batch must be at least 1");
        }
        if (outboxCleanupMaxBatches < 1) {
            throw new IllegalArgumentException("flowyard.events.outbox-cleanup-max-batches must be at least 1");
        }
    }

    /** A reader whose successful polls start further apart than this may have missed rows (see the cleaner). */
    public Duration stallThreshold() {
        return outboxCleanupInterval.dividedBy(2);
    }
}
