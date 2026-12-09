package dev.flowyard.api.events;

import java.util.UUID;

/**
 * One server-sent event.
 *
 * @param id    position in this API instance's stream (monotonic, starts at 1 on every start)
 * @param name  event name, e.g. {@code task.state_changed}
 * @param runId run the event belongs to; {@code null} for stream-level events, which every subscriber receives
 * @param data  JSON payload
 * @param sourceRunId a second run the event also belongs to ({@code run.rerun_created}: the re-run's source), else
 *                    {@code null}
 */
public record StreamEvent(long id, String name, UUID runId, String data, UUID sourceRunId) {

    public StreamEvent(long id, String name, UUID runId, String data) {
        this(id, name, runId, data, null);
    }

    /** The wire form: {@code id}, {@code event} and {@code data} lines and the blank line that ends the event. */
    String format() {
        return "id: " + id + "\nevent: " + name + "\ndata: " + data + "\n\n";
    }
}
