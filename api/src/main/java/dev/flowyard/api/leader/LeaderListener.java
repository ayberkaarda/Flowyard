package dev.flowyard.api.leader;

/**
 * Told when a term begins and ends. Both run on the elector thread and must only schedule or cancel: never block,
 * in particular never on the connection pool.
 */
public interface LeaderListener {

    /** Why a term ended. */
    enum LossReason {
        /** The election connection failed or was closed (terminated backend, database restart, silent session). */
        CONNECTION,
        /** The epoch row names another term: someone else started one. */
        DEPOSED,
        /** This replica is shutting down. */
        SHUTDOWN;

        public String label() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    void onAcquired(Term term);

    void onLost(Term term, LossReason reason);
}
