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
 * {@code catchUpLimit + 2} units per pass; a pass pages through the whole due set in batches of 100 within a time
 * budget, and what is left is the next pass's work.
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
    private final Duration passBudget;
    private volatile Term term;

    public TriggerLoop(TriggerRepository triggers, TriggerFiring firing, TriggerMetrics metrics, Duration interval) {
        this(triggers, firing, metrics, interval, defaultBudget(interval));
    }

    public TriggerLoop(TriggerRepository triggers, TriggerFiring firing, TriggerMetrics metrics, Duration interval,
            Duration passBudget) {
        this.triggers = triggers;
        this.firing = firing;
        this.metrics = metrics;
        this.interval = interval;
        this.passBudget = passBudget;
    }

    /** How long one pass may work before it yields: 5 poll intervals, at least 5 s. */
    public static Duration defaultBudget(Duration interval) {
        Duration five = interval.multipliedBy(5);
        return five.compareTo(Duration.ofSeconds(5)) < 0 ? Duration.ofSeconds(5) : five;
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

    /**
     * One pass with the given epoch; returns the number of rows written. The pass pages through the due set by
     * {@code (next_fire_at, id)}, so every due trigger gets its units even when the oldest ones keep failing, and it
     * ends after {@code passBudget}: the rest is the next pass's work, and the scheduler can run the other leader
     * loops in between.
     */
    public int runPass(BooleanSupplier proceed, long epoch) {
        long deadline = System.nanoTime() + passBudget.toNanos();
        int written = 0;
        Instant now = triggers.now();
        java.time.OffsetDateTime afterNext = null;
        UUID afterId = null;
        java.util.Set<UUID> attempted = new java.util.HashSet<>();
        boolean more = true;
        while (more && proceed.getAsBoolean() && System.nanoTime() - deadline < 0) {
            List<TriggerRepository.Due> due = triggers.dueAfter(now, afterNext, afterId, SCAN_LIMIT);
            more = due.size() == SCAN_LIMIT;
            for (TriggerRepository.Due row : due) {
                afterNext = row.nextFireAt();
                afterId = row.id();
                if (!attempted.add(row.id())) {
                    continue;
                }
                if (!proceed.getAsBoolean() || System.nanoTime() - deadline >= 0) {
                    more = false;
                    break;
                }
                written += units(row.id(), epoch, proceed);
            }
        }
        if (proceed.getAsBoolean()) {
            refreshGauges();
        }
        return written;
    }

    /** The units of one trigger: repeated while it is still due, at most {@code catchUpLimit + 2}. */
    private int units(UUID id, long epoch, BooleanSupplier proceed) {
        int written = 0;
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
