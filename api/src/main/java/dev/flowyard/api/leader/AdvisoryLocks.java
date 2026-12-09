package dev.flowyard.api.leader;

/**
 * Every advisory lock key of the control plane, all in the two-key form {@code (CLASS, n)}, which does not overlap
 * the one-key space other tools and the workflow registration ({@code pg_advisory_xact_lock(hashtext(name))}) use.
 * In {@code pg_locks} a two-key lock shows as {@code classid = CLASS}, {@code objid = n}, {@code objsubid = 2}.
 */
public final class AdvisoryLocks {

    /** The class of every key below ("FLOW" in ASCII). */
    public static final int CLASS = 1179408708;

    /** Session lock: the holder is the control-plane leader (ADR 0007). */
    public static final int LEADER = 1;

    /** Session lock on the chaos stall's own connection: a database stall is in progress. */
    public static final int CHAOS_STALL = 2;

    /** Transaction lock: serializes the chaos rate-limit check and the insert of the accepted action's event. */
    public static final int CHAOS_GATE = 3;

    /** Condition on {@code pg_locks} (alias {@code l}) matching the granted lock {@code (CLASS, key)} in this database. */
    public static String heldInThisDatabase(int key) {
        return "l.locktype = 'advisory' AND l.classid = " + CLASS + " AND l.objid = " + key
                + " AND l.objsubid = 2 AND l.granted"
                + " AND l.database = (SELECT oid FROM pg_database WHERE datname = current_database())";
    }

    private AdvisoryLocks() {
    }
}
