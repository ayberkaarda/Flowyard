package dev.flowyard.api.trigger;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * The decision of one schedule unit (ADR 0008, "Schedule loop"): given the trigger's cursor {@code t}
 * ({@code next_fire_at}), the database time {@code now} and the cutoff {@code c = now - misfire-threshold}, a slot
 * {@code s} is missed iff {@code s < c} and due iff {@code c <= s <= now}. Pure: no clock, no database.
 */
public final class SlotPlanner {

    /** {@code missed_count} stops here; a larger backlog is stored as this value, flagged as capped. */
    public static final int COUNT_CAP = 10_000;
    /** {@code next()} calls one unit may spend on finding the tail of a backlog. */
    public static final long STEP_BUDGET = 1_000_000;

    public static final String REASON_MISSED = "missed";
    public static final String REASON_CATCH_UP_LIMIT = "catch-up limit";
    public static final String REASON_BACKLOG = "backlog too large";

    public enum Policy { SKIP, RUN_ONCE, RUN_ALL }

    public enum Action {
        /** Not enabled, no cursor or not due yet: nothing is written. */
        NOTHING,
        /** Fire {@code scheduledFor} with {@code source}. */
        FIRE,
        /** Record one {@code SKIPPED} row for {@code scheduledFor} standing for {@code missedCount} slots. */
        SKIP
    }

    /** The slots of a schedule: the first one strictly after an instant, null when there is none. */
    @FunctionalInterface
    public interface Slots {
        Instant next(Instant after);
    }

    /**
     * @param source       {@code SCHEDULE} or {@code CATCH_UP} for {@link Action#FIRE}, null otherwise
     * @param missedCount  slots the row stands for (missed rows only), else null
     * @param capped       {@code missedCount} is a lower bound ({@link #COUNT_CAP} reached)
     * @param reason       for {@link Action#SKIP}: {@code missed}, {@code catch-up limit} or {@code backlog too large}
     * @param nextFireAt   the new cursor (null: never fires again)
     * @param steps        {@code next()} calls spent
     */
    public record Decision(Action action, String source, Instant scheduledFor, Integer missedCount, boolean capped,
            String reason, Instant nextFireAt, long steps) {

        static Decision nothing() {
            return new Decision(Action.NOTHING, null, null, null, false, null, null, 0);
        }
    }

    private final long stepBudget;

    public SlotPlanner() {
        this(STEP_BUDGET);
    }

    SlotPlanner(long stepBudget) {
        this.stepBudget = stepBudget;
    }

    public Decision plan(Slots slots, Instant t, Instant now, Duration misfireThreshold, Policy policy,
            int catchUpLimit) {
        if (t == null || t.isAfter(now)) {
            return Decision.nothing();
        }
        Instant c = now.minus(misfireThreshold);
        if (!t.isBefore(c)) {
            return new Decision(Action.FIRE, "SCHEDULE", t, null, false, null, slots.next(t), 1);
        }
        Walk walk = new Walk(slots, policy == Policy.RUN_ALL ? catchUpLimit + 1 : 1);
        // Count M = slots in [t, c) from t, up to the cap; the ring keeps the newest slots seen.
        Instant s = t;
        int n = 0;
        boolean capped = false;
        while (s != null && s.isBefore(c)) {
            if (n == COUNT_CAP) {
                capped = true;
                break;
            }
            n++;
            walk.push(s);
            s = walk.next(s);
        }
        Instant firstNotMissed = capped ? null : s;
        if (policy == Policy.SKIP) {
            Instant next = capped ? walk.next(c.minusNanos(1)) : firstNotMissed;
            return new Decision(Action.SKIP, null, t, n, capped, REASON_MISSED, next, walk.steps);
        }
        if (policy == Policy.RUN_ALL && !capped && n <= catchUpLimit) {
            return new Decision(Action.FIRE, "CATCH_UP", t, 1, false, null, walk.next(t), walk.steps);
        }
        List<Instant> tail = capped ? walk.tail(t, c, stepBudget) : walk.ring();
        if (tail == null) {
            return new Decision(Action.SKIP, null, t, n, capped, REASON_BACKLOG, walk.next(c.minusNanos(1)),
                    walk.steps);
        }
        if (policy == Policy.RUN_ONCE) {
            Instant last = tail.getLast();
            return new Decision(Action.FIRE, "CATCH_UP", last, n, capped, null, walk.next(last), walk.steps);
        }
        // RUN_ALL above the limit: the newest catchUpLimit slots are kept, the older ones skipped in one row.
        Instant oldestKept = tail.get(Math.max(0, tail.size() - catchUpLimit));
        return new Decision(Action.SKIP, null, t, n - catchUpLimit, capped, REASON_CATCH_UP_LIMIT, oldestKept,
                walk.steps);
    }

    /** Counts {@code next()} calls and keeps a ring buffer of the newest {@code capacity} slots pushed. */
    private static final class Walk {

        private final Slots slots;
        private final int capacity;
        private ArrayDeque<Instant> ring = new ArrayDeque<>();
        private int pushed;
        long steps;

        Walk(Slots slots, int capacity) {
            this.slots = slots;
            this.capacity = capacity;
        }

        Instant next(Instant after) {
            steps++;
            return slots.next(after);
        }

        void push(Instant slot) {
            if (ring.size() == capacity) {
                ring.removeFirst();
            }
            ring.addLast(slot);
            pushed++;
        }

        List<Instant> ring() {
            return new ArrayList<>(ring);
        }

        /**
         * The newest {@code capacity} slots before {@code c} without walking the whole backlog: windows of 1, 2, 4,
         * ... minutes ending at {@code c}, until a window holds {@code capacity} slots or starts at {@code t}. Null
         * when the step budget runs out.
         */
        List<Instant> tail(Instant t, Instant c, long budget) {
            Instant floor = t.minusNanos(1);
            for (Duration w = Duration.ofMinutes(1); ; w = w.multipliedBy(2)) {
                Instant start = Duration.between(floor, c).compareTo(w) <= 0 ? floor : c.minus(w);
                ring = new ArrayDeque<>();
                pushed = 0;
                for (Instant s = next(start); s != null && s.isBefore(c); s = next(s)) {
                    push(s);
                    if (steps > budget) {
                        return null;
                    }
                }
                if (steps > budget) {
                    return null;
                }
                if (pushed >= capacity || start.equals(floor)) {
                    return ring();
                }
            }
        }
    }
}
