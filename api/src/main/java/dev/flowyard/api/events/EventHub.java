package dev.flowyard.api.events;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * In-memory fan-out of database events to the open streams of this API instance. Events get a monotonic id here,
 * so every stream of one instance sees the same ids in the same order (filtered by run).
 *
 * <p>Stopped before the web server's graceful shutdown (higher lifecycle phase), so open streams end at once
 * instead of holding the shutdown for its whole timeout.
 */
@Component
public class EventHub implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(EventHub.class);

    /**
     * Events every stream receives, also one filtered on a run (ADR 0008, "Event routing"). Any other event without a
     * run id (trigger events) only reaches unfiltered streams.
     */
    public static final Set<String> BROADCAST = Set.of("stream.resync", "chaos.injected", "leader.changed");

    private final Set<Subscription> subscriptions = ConcurrentHashMap.newKeySet();
    private final List<BiConsumer<String, String>> listeners = new CopyOnWriteArrayList<>();
    private final AtomicLong sequence = new AtomicLong();
    private final EventsProperties properties;
    private volatile boolean running;

    public EventHub(EventsProperties properties) {
        this.properties = properties;
    }

    /** Opens a stream for one run ({@code runId}) or all runs ({@code null}). */
    public Subscription subscribe(UUID runId) {
        if (!running) {
            throw new TooManySubscribersException("the event stream is shutting down");
        }
        Subscription subscription = new Subscription(this, runId, properties.queueCapacity());
        subscriptions.add(subscription);
        if (subscriptions.size() > properties.maxSubscribers()) {
            subscriptions.remove(subscription);
            throw new TooManySubscribersException("at most " + properties.maxSubscribers() + " event streams");
        }
        return subscription;
    }

    void unsubscribe(Subscription subscription) {
        subscriptions.remove(subscription);
    }

    /** Called with every published event's name and data (on the publishing thread; must not block). */
    public void addListener(BiConsumer<String, String> listener) {
        listeners.add(listener);
    }

    public int subscriberCount() {
        return subscriptions.size();
    }

    /** Events published since start (metrics). */
    public long publishedCount() {
        return sequence.get();
    }

    /**
     * Hands an event to every matching subscriber without blocking. A subscriber whose queue is full is dropped:
     * its stream ends and the client reconnects (and should reload the state it shows).
     */
    public void publish(String name, UUID runId, String data) {
        publish(name, runId, data, null);
    }

    /** Like {@link #publish(String, UUID, String)}, also routed to the streams filtered on {@code sourceRunId}. */
    public void publish(String name, UUID runId, String data, UUID sourceRunId) {
        for (BiConsumer<String, String> listener : listeners) {
            try {
                listener.accept(name, data);
            } catch (RuntimeException e) {
                log.debug("Event listener failed: {}", e.getMessage());
            }
        }
        StreamEvent event = new StreamEvent(sequence.incrementAndGet(), name, runId, data, sourceRunId);
        for (Subscription subscription : subscriptions) {
            if (subscription.matches(event) && !subscription.offer(event)) {
                subscriptions.remove(subscription);
                subscription.terminate("subscriber too slow");
                log.warn("Dropped a slow event stream subscriber (run filter {}): {} events queued",
                        subscription.runId(), properties.queueCapacity());
            }
        }
    }

    @Override
    public void start() {
        running = true;
    }

    @Override
    public void stop() {
        running = false;
        for (Subscription subscription : subscriptions) {
            subscription.terminate("server shutting down");
        }
        subscriptions.clear();
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /** No more streams can be opened. */
    public static final class TooManySubscribersException extends RuntimeException {

        TooManySubscribersException(String message) {
            super(message);
        }
    }
}
