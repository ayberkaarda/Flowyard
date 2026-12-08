package dev.flowyard.api.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class EventHubTest {

    private EventHub hub;

    @BeforeEach
    void start() {
        hub = new EventHub(new EventsProperties(true, Duration.ofSeconds(15), 4, 3, Duration.ofMillis(100),
                Duration.ofSeconds(1), Duration.ofMillis(20), Duration.ofMillis(500), Duration.ofSeconds(30),
                Duration.ofSeconds(10), 10_000, 10));
        hub.start();
    }

    private static List<StreamEvent> drain(Subscription subscription) {
        List<StreamEvent> events = new ArrayList<>();
        for (StreamEvent e = subscription.nextNow(); e != null; e = subscription.nextNow()) {
            events.add(e);
        }
        return events;
    }

    @Test
    void slowSubscriberIsDroppedWithoutAffectingOthers() throws InterruptedException {
        Subscription slow = hub.subscribe(null);
        Subscription fast = hub.subscribe(null);
        List<StreamEvent> received = new ArrayList<>();

        for (int i = 0; i < 10; i++) {
            hub.publish("task.log", UUID.randomUUID(), "{\"n\":" + i + "}");
            received.addAll(drain(fast));
        }

        assertThat(received).hasSize(10);
        assertThat(received).extracting(StreamEvent::id).containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L);
        assertThat(hub.subscriberCount()).isEqualTo(1);
        assertThat(slow.closeReason()).isEqualTo("subscriber too slow");
        assertThatThrownBy(() -> slow.next(TimeUnit.SECONDS.toNanos(1))).isInstanceOf(Subscription.ClosedException.class);
    }

    @Test
    void subscribersOnlySeeTheirRunAndStreamLevelEvents() {
        UUID mine = UUID.randomUUID();
        Subscription filtered = hub.subscribe(mine);
        Subscription all = hub.subscribe(null);

        hub.publish("task.log", UUID.randomUUID(), "{}");
        hub.publish("task.log", mine, "{}");
        hub.publish("stream.resync", null, "{}");

        assertThat(drain(filtered)).extracting(StreamEvent::id).containsExactly(2L, 3L);
        assertThat(drain(all)).extracting(StreamEvent::id).containsExactly(1L, 2L, 3L);
    }

    @Test
    void closedSubscriptionsAreRemovedAndTheLimitIsEnforced() {
        Subscription first = hub.subscribe(null);
        hub.subscribe(null);
        hub.subscribe(null);
        assertThatThrownBy(() -> hub.subscribe(null)).isInstanceOf(EventHub.TooManySubscribersException.class);

        first.close();

        assertThat(hub.subscriberCount()).isEqualTo(2);
        hub.subscribe(null);
        assertThat(hub.subscriberCount()).isEqualTo(3);
    }

    @Test
    void stopEndsEveryStream() {
        Subscription subscription = hub.subscribe(null);

        hub.stop();

        assertThatThrownBy(() -> subscription.next(TimeUnit.SECONDS.toNanos(1)))
                .isInstanceOf(Subscription.ClosedException.class);
        assertThat(hub.subscriberCount()).isZero();
    }

    @Test
    void eventsUseTheServerSentEventsWireFormat() {
        assertThat(new StreamEvent(7, "run.finished", null, "{\"state\":\"SUCCEEDED\"}").format())
                .isEqualTo("id: 7\nevent: run.finished\ndata: {\"state\":\"SUCCEEDED\"}\n\n");
    }
}
