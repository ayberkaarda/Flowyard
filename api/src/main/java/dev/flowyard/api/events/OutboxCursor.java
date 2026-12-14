package dev.flowyard.api.events;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * The read position in {@code event_outbox}: the snapshot ({@code pg_current_snapshot()}) of the previous poll, not
 * an id. A poll returns exactly the rows whose writing transaction is completed in the poll's own snapshot but was
 * not in the previous one, in {@code id} order, and then moves to the new snapshot.
 *
 * <p>Why this delivers every committed row exactly once: completion is monotone (completed in one snapshot,
 * completed in every later one), and the snapshots of one connection only move forward, so every committed row has
 * exactly one poll whose previous snapshot sees its transaction in progress and whose own snapshot sees it
 * completed. A row with a low id whose transaction commits late is delivered late instead of skipped: ids are never
 * compared across polls. A change written after another change's transaction committed (same row, or a statement
 * that read the other change) has the higher id (the identity sequence hands out ids in real-time order) and lands
 * in the same poll or a later one, so it is published after it. Rows of aborted transactions are never visible.
 *
 * <p>"Not completed in the previous snapshot" is {@code xid >= xmax OR xid IN xip}; both are index conditions on
 * {@code ix_event_outbox_xid}, so the cost follows the new rows and the number of transactions that were in flight,
 * never how long one of them stays open. Not thread-safe: one cursor per connection and thread.
 */
public final class OutboxCursor {

    static final String SNAPSHOT = "SELECT pg_current_snapshot()::text";

    /**
     * One statement in autocommit at READ COMMITTED: {@code pg_current_snapshot()} is the statement's own
     * snapshot, so "row visible" and "transaction completed and committed" agree within the poll. With no rows the
     * single null row still carries the new snapshot.
     */
    static final String POLL = """
            WITH s AS (SELECT pg_current_snapshot() AS snap)
            SELECT s.snap::text AS snap, o.id, o.payload
            FROM s LEFT JOIN LATERAL (
                SELECT id, xid, payload FROM event_outbox WHERE xid >= ?::xid8
                UNION ALL
                SELECT id, xid, payload FROM event_outbox WHERE xid = ANY (?::xid8[])
            ) o ON pg_visible_in_snapshot(o.xid, s.snap)
            ORDER BY o.id""";

    private final Connection connection;
    private Snapshot previous;

    private OutboxCursor(Connection connection, Snapshot start) {
        this.connection = connection;
        this.previous = start;
    }

    /** Starts at the current snapshot: rows of transactions completed before it are never delivered. */
    public static OutboxCursor open(Connection connection) throws SQLException {
        return new OutboxCursor(connection, Snapshot.parse(currentSnapshot(connection)));
    }

    /** The rows completed since the previous poll, in id order; the cursor moves to this poll's snapshot. */
    public List<Row> poll() throws SQLException {
        List<Row> rows = new ArrayList<>();
        String next = null;
        try (PreparedStatement statement = connection.prepareStatement(POLL)) {
            statement.setString(1, previous.xmax());
            statement.setString(2, previous.xipArray());
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    next = rs.getString(1);
                    long id = rs.getLong(2);
                    if (!rs.wasNull()) {
                        rows.add(new Row(id, rs.getString(3)));
                    }
                }
            }
        }
        if (next == null) {
            throw new SQLException("the outbox poll returned no snapshot");
        }
        previous = Snapshot.parse(next);
        return rows;
    }

    /**
     * Moves to the current snapshot without reading, so rows completed in between are skipped, but only if
     * {@code unobserved} still holds after the snapshot was taken. A stream may open while the query runs; its client
     * may load the state before a change that this snapshot already contains, and would never hear of that change.
     * Returns false, with the position unchanged, when {@code unobserved} no longer holds.
     */
    public boolean skip(BooleanSupplier unobserved) throws SQLException {
        Snapshot next = Snapshot.parse(currentSnapshot(connection));
        if (!unobserved.getAsBoolean()) {
            return false;
        }
        previous = next;
        return true;
    }

    /** The snapshot of the last poll or skip, in PostgreSQL's text form {@code xmin:xmax:xip,...}. */
    public String position() {
        return previous.text();
    }

    private static String currentSnapshot(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(SNAPSHOT)) {
            rs.next();
            return rs.getString(1);
        }
    }

    /** One outbox row: its id and the event JSON (with {@code type}). */
    public record Row(long id, String payload) {
    }

    /** A {@code pg_snapshot} in text form; only {@code xmax} and the in-progress list matter to the cursor. */
    record Snapshot(String text, String xmax, String xipArray) {

        static Snapshot parse(String text) {
            String[] parts = text.split(":", -1);
            if (parts.length != 3) {
                throw new IllegalArgumentException("not a pg_snapshot: " + text);
            }
            return new Snapshot(text, parts[1], "{" + parts[2] + "}");
        }
    }
}
