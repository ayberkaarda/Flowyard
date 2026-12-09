package dev.flowyard.api.leader;

/** Whether this replica is the control-plane leader now (ADR 0007). */
public interface Leadership {

    /** Always the leader, without a database: for components used outside the election (tests, tools). */
    Leadership ALWAYS = new Leadership() {
        private final Term term = Term.constant("local");

        @Override
        public Term term() {
            return term;
        }

        @Override
        public String instanceId() {
            return "local";
        }
    };

    /** The term this replica holds, or {@code null}; a held term may have stopped being current (check it). */
    Term term();

    /** This replica's id. */
    String instanceId();

    /** The term if it is current now, else {@code null}. */
    default Term currentTerm() {
        Term term = term();
        return term != null && term.isCurrent() ? term : null;
    }

    default boolean isLeader() {
        return currentTerm() != null;
    }
}
