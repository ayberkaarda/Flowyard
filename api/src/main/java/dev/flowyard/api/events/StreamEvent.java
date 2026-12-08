package dev.flowyard.api.events;

import java.util.UUID;

/**
 * One server-sent event.
 *
 * @param id    position in this API instance's stream (monotonic, starts at 1 on every start)
 * @param name  event name, e.g. {@code task.state_changed}
 * @param runId run the event belongs to; {@code null} for stream-level events, which every subscriber receives
 * @param data  JSON payload
 */
public record StreamEvent(long id, String name, UUID runId, String data) {

    /** The wire form: {@code id}, {@code event} and {@code data} lines and the blank line that ends the event. */
    String format() {
        return "id: " + id + "\nevent: " + name + "\ndata: " + data + "\n\n";
    }
}
