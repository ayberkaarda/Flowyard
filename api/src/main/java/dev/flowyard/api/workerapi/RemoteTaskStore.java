package dev.flowyard.api.workerapi;

import dev.flowyard.api.workerapi.WorkerApiService.LogLine;
import dev.flowyard.common.execution.AttemptFailures.Outcome;
import dev.flowyard.common.execution.FailureKind;
import dev.flowyard.common.execution.LogText;
import dev.flowyard.worker.exec.ClaimedTask;
import dev.flowyard.worker.exec.FanOutPlanner;
import dev.flowyard.worker.exec.TaskStore;
import java.time.Duration;
import java.util.List;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The {@link TaskStore} of the worker API. While an outcome is recorded for a {@link Call}, the log lines the call
 * carries and "attempt N succeeded" commit with the success, and a failed attempt leaves a receipt in its own
 * transaction ({@link LeaseReceipts}). When the call ends another way than a success its lines are written first, as
 * the outcome batch of the lease. Outside a call (a release, a reconciling claim) it behaves like its superclass:
 * those leave no receipt.
 */
final class RemoteTaskStore extends TaskStore {

    private static final Logger log = LoggerFactory.getLogger(RemoteTaskStore.class);

    /** One outcome call: whose it is, the lines still to write, and what its recording came to. Used by one thread. */
    static final class Call {

        private final String workerId;
        private List<LogLine> lines;
        private boolean linesWritten;
        /** What the completion transaction inserted; counts once it has committed. */
        private boolean linesInserted;
        private int readied;

        /** @param lines the lines to write with the outcome, ready to be stored */
        Call(String workerId, List<LogLine> lines) {
            this.workerId = workerId;
            this.lines = lines;
        }

        /** Whether this call stored the lines it was given. */
        boolean linesWritten() {
            return linesWritten;
        }

        /** The tasks the recorded success made READY. */
        int readied() {
            return readied;
        }
    }

    private final LeaseReceipts receipts;
    private final ThreadLocal<Call> current = new ThreadLocal<>();

    RemoteTaskStore(WorkerApiDatabase database, LeaseReceipts receipts) {
        super(database.jdbc(), database.tx());
        this.receipts = receipts;
    }

    /** Records an outcome for {@code call} on this thread. */
    <T> T during(Call call, Supplier<T> outcome) {
        current.set(call);
        try {
            return outcome.get();
        } finally {
            current.remove();
        }
    }

    @Override
    public boolean succeed(ClaimedTask task, String outputJson, List<FanOutPlanner.Plan> plans) {
        boolean recorded = super.succeed(task, outputJson, plans);
        Call call = current.get();
        if (recorded && call != null) {
            // Only now: the hook runs before the commit, and again when the transaction is retried.
            call.linesWritten = call.linesInserted;
        }
        return recorded;
    }

    @Override
    protected void completing(ClaimedTask task, int readied) {
        Call call = current.get();
        if (call == null) {
            return;
        }
        call.readied = readied;
        call.linesInserted = receipts.insertWithOutcome(task, call.lines,
                new LogLine("INFO", "attempt " + task.attempt() + " succeeded"));
    }

    @Override
    public Outcome fail(ClaimedTask task, FailureKind kind, String error) {
        writeCarriedLines(task);
        return super.fail(task, kind, error);
    }

    @Override
    protected void failing(ClaimedTask task, Outcome outcome) {
        Call call = current.get();
        if (call != null) {
            receipts.recordFailure(call.workerId, task, outcome);
        }
    }

    @Override
    public boolean releaseUnrecorded(ClaimedTask task, Duration delay) {
        writeCarriedLines(task);
        return super.releaseUnrecorded(task, delay);
    }

    /** The lines of a call that did not succeed; they must not keep its outcome from being recorded. */
    private void writeCarriedLines(ClaimedTask task) {
        Call call = current.get();
        if (call == null || call.lines.isEmpty()) {
            return;
        }
        List<LogLine> lines = call.lines;
        call.lines = List.of();
        try {
            call.linesWritten = receipts.insert(call.workerId, task, LeaseReceipts.OUTCOME_BATCH, lines)
                    == LeaseReceipts.Batch.WRITTEN;
        } catch (RuntimeException e) {
            log.warn("Dropped {} task log line(s) of task {}: {}", lines.size(), task.id(),
                    LogText.clean(e.getMessage()));
        }
    }
}
