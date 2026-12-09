package dev.flowyard.api.trigger;

import dev.flowyard.api.leader.LeaderTask;
import dev.flowyard.api.leader.Term;
import dev.flowyard.api.trigger.TriggerFiring.UnitOutcome;
import dev.flowyard.api.trigger.TriggerFiring.UnitResult;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The leader's schedule loop {@value #LOOP} (ADR 0008): every {@code poll-interval} it fires the due cron triggers,
 * one transaction per slot decision, checking {@code proceed} before every unit. A trigger gets at most
 * {@code catchUpLimit + 2} units per pass; the next scan follows at once while the last one returned a full batch.
 * Correctness under overlap (two replicas leading for a few seconds) comes from the row lock and the unique keys, not
 * from leadership.
 */
public class TriggerLoop implements LeaderTask {

    public static final String LOOP = "triggers";
    static final int SCAN_LIMIT = 100;

    private static final Logger log = LoggerFactory.getLogger(TriggerLoop.class);

    private final TriggerRepository triggers;
    private final TriggerFiring firing;
    private final TriggerMetrics metrics;
    private final Duration interval;
    private volatile Term term;

    public TriggerLoop(TriggerRepository triggers, TriggerFiring firing, TriggerMetrics metrics, Duration interval) {
        this.triggers = triggers;
        this.firing = firing;
        this.metrics = metrics;
        this.interval = interval;
    }

    @Override
    public String loopName() {
        return LOOP;
    }

    @Override
    public Duration interval() {
        return interval;
    }

    @Override
    public void termStarted(Term term) {
        this.term = term;
        metrics.registerLoopGauges();
    }

    @Override
    public void termEnded(Term term) {
        metrics.removeLoopGauges();
    }

    /** The epoch written into {@code leader_epoch}: the current term's (0 without election). */
    long epoch() {
        Term current = term;
        return current == null ? 0 : current.epoch();
    }

    @Override
    public void pass(BooleanSupplier proceed) {
        runPass(proceed, epoch());
    }

    /** One pass with the given epoch; returns the number of rows written. */
    public int runPass(BooleanSupplier proceed, long epoch) {
        int written = 0;
        boolean full = true;
        while (full && proceed.getAsBoolean()) {
            Instant now = triggers.now();
            List<UUID> due = triggers.dueIds(now, SCAN_LIMIT);
            int before = written;
            for (UUID id : due) {
                int units = 0;
                int maxUnits = 1;
                while (units < maxUnits && proceed.getAsBoolean()) {
                    UnitResult result;
                    try {
                        result = firing.scheduleUnit(id, epoch);
                    } catch (RuntimeException e) {
                        log.warn("Trigger {}: firing unit failed, retried by the next pass: {}", id, e.getMessage());
                        break;
                    }
                    units++;
                    maxUnits = result.catchUpLimit() + 2;
                    if (result.outcome() != UnitOutcome.WRITTEN) {
                        break;
                    }
                    written++;
                }
            }
            // Scan again at once only while a full batch made progress (rows another replica holds are not spun on).
            full = due.size() == SCAN_LIMIT && written > before;
        }
        if (proceed.getAsBoolean()) {
            refreshGauges();
        }
        return written;
    }

    private void refreshGauges() {
        try {
            metrics.overdue(triggers.overdueSeconds());
            metrics.resetTriggerCounts();
            for (Map<String, Object> row : triggers.countsByKindAndState()) {
                metrics.triggers((String) row.get("kind"), (Boolean) row.get("enabled"),
                        ((Number) row.get("n")).longValue());
            }
        } catch (RuntimeException e) {
            log.debug("Trigger gauges not refreshed: {}", e.getMessage());
        }
    }
}
