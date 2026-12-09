package dev.flowyard.api.events;

import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * One open event stream: a bounded queue the hub fills and the stream's request thread drains. The hub never
 * blocks on a subscriber; when the queue is full the subscriber is closed instead, so one slow client can neither
 * stall the others nor make the server buffer without limit.
 */
public final class Subscription implements AutoCloseable {

    /** Marks the end of the stream in the queue, waking the reader. */
    private static final StreamEvent END = new StreamEvent(-1, "", null, "");

    private final EventHub hub;
    private final UUID runId;
    private final BlockingQueue<StreamEvent> queue;
    private volatile String closeReason;

    Subscription(EventHub hub, UUID runId, int capacity) {
        this.hub = hub;
        this.runId = runId;
        this.queue = new ArrayBlockingQueue<>(capacity + 1);
    }

    /** The run this stream is filtered to, or {@code null} for all runs. */
    public UUID runId() {
        return runId;
    }

    /**
     * Unfiltered: every event. Filtered on a run: that run's events and the broadcast events
     * ({@link EventHub#BROADCAST}); other events without a run id (trigger events) are not sent. An event with a
     * {@code sourceRunId} ({@code run.rerun_created}) also reaches the streams filtered on that run.
     */
    boolean matches(StreamEvent event) {
        if (runId == null) {
            return true;
        }
        if (event.runId() == null) {
            return EventHub.BROADCAST.contains(event.name());
        }
        return runId.equals(event.runId()) || runId.equals(event.sourceRunId());
    }

    /** Called by the hub's single publishing thread. Returns false when the queue is full. */
    boolean offer(StreamEvent event) {
        if (closeReason != null) {
            return true;
        }
        // One slot stays free for END.
        return queue.remainingCapacity() > 1 && queue.offer(event);
    }

    /**
     * The next event, waiting at most {@code timeoutNanos}; {@code null} on timeout. Throws
     * {@link ClosedException} once the subscription was closed (dropped, or the server is shutting down).
     */
    public StreamEvent next(long timeoutNanos) throws InterruptedException {
        StreamEvent event = queue.poll(timeoutNanos, TimeUnit.NANOSECONDS);
        if (event == END || (event == null && closeReason != null)) {
            throw new ClosedException(closeReason);
        }
        return event;
    }

    /** The next event if one is already queued, without waiting. */
    public StreamEvent nextNow() {
        StreamEvent event = queue.poll();
        if (event == END) {
            throw new ClosedException(closeReason);
        }
        return event;
    }

    /** Ends the stream: pending events are discarded and the reader is woken. */
    void terminate(String reason) {
        if (closeReason != null) {
            return;
        }
        closeReason = reason;
        queue.clear();
        queue.offer(END);
    }

    public String closeReason() {
        return closeReason;
    }

    /** Unregisters the subscription; called when its request ends for any reason. */
    @Override
    public void close() {
        hub.unsubscribe(this);
        terminate("closed");
    }

    /** The subscription ended while its reader waited. */
    public static final class ClosedException extends RuntimeException {

        ClosedException(String reason) {
            super(reason, null, false, false);
        }
    }
}
