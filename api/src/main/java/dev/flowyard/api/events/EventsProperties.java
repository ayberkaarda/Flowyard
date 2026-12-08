package dev.flowyard.api.events;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Live event stream settings ({@code flowyard.events.*}).
 *
 * @param enabled             listen for database notifications (without it {@code /events} only sends keepalives)
 * @param keepalive           interval of the {@code : keepalive} comment on every stream
 * @param queueCapacity       events buffered per subscriber; a subscriber that falls this far behind is dropped
 * @param maxSubscribers      concurrent streams per API instance; further requests get 503
 * @param reconnectMinBackoff first wait before the listener connection is re-opened after a failure
 * @param reconnectMaxBackoff cap of the doubling reconnect wait
 * @param checkInterval       how often the idle listener connection is probed with {@code SELECT 1}
 */
@ConfigurationProperties(prefix = "flowyard.events")
public record EventsProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("15s") Duration keepalive,
        @DefaultValue("1024") int queueCapacity,
        @DefaultValue("1000") int maxSubscribers,
        @DefaultValue("200ms") Duration reconnectMinBackoff,
        @DefaultValue("5s") Duration reconnectMaxBackoff,
        @DefaultValue("10s") Duration checkInterval) {
}
