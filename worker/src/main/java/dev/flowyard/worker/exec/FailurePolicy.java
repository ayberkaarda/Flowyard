package dev.flowyard.worker.exec;

/**
 * Decides what a failed attempt means. The single place where failures are handled, so retries with backoff can
 * replace the terminal behaviour without touching the claim loop or the handlers.
 */
public interface FailurePolicy {

    /**
     * Records the failure of {@code task}. Returns {@code false} when the lease was lost and nothing was written.
     */
    boolean onFailure(ClaimedTask task, Throwable error);

    /** Every failure is final: the task becomes DEAD, its descendants UPSTREAM_FAILED and the run FAILED. */
    static FailurePolicy terminal(TaskStore store) {
        return (task, error) -> store.markDead(task, describe(error));
    }

    static String describe(Throwable error) {
        String message = error.getMessage();
        String type = error.getClass().getSimpleName();
        return message == null || message.isBlank() ? type : type + ": " + message;
    }
}
