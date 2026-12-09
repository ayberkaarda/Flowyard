package dev.flowyard.api.trigger;

import static org.assertj.core.api.Assertions.assertThat;

import dev.flowyard.api.trigger.SlotPlanner.Action;
import dev.flowyard.api.trigger.SlotPlanner.Decision;
import dev.flowyard.api.trigger.SlotPlanner.Policy;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** ADR 0008, test 3: every row of the unit table with a fake clock, against brute-force enumerations. */
class SlotPlannerTest {

    private static final Duration THRESHOLD = Duration.ofSeconds(60);
    private static final CronSchedule MINUTELY = CronSchedule.parse("0 * * * * *", "UTC");
    private static final Instant NOW = Instant.parse("2026-12-09T12:00:00Z");
    private static final Instant CUTOFF = NOW.minus(THRESHOLD);

    private final SlotPlanner planner = new SlotPlanner();

    private Decision plan(Instant t, Policy policy, int limit) {
        return planner.plan(MINUTELY::next, t, NOW, THRESHOLD, policy, limit);
    }

    @Test
    void notDueOrNoCursorDoesNothing() {
        assertThat(plan(NOW.plusSeconds(60), Policy.RUN_ONCE, 10).action()).isEqualTo(Action.NOTHING);
        assertThat(plan(null, Policy.RUN_ONCE, 10).action()).isEqualTo(Action.NOTHING);
    }

    @Test
    void aDueSlotFiresAsScheduleAndASlotExactlyAtTheCutoffIsStillDue() {
        Decision now = plan(NOW, Policy.SKIP, 10);
        assertThat(now.action()).isEqualTo(Action.FIRE);
        assertThat(now.source()).isEqualTo("SCHEDULE");
        assertThat(now.scheduledFor()).isEqualTo(NOW);
        assertThat(now.nextFireAt()).isEqualTo(NOW.plusSeconds(60));
        assertThat(now.missedCount()).isNull();

        Decision atCutoff = plan(CUTOFF, Policy.SKIP, 10);
        assertThat(atCutoff.action()).isEqualTo(Action.FIRE);
        assertThat(atCutoff.source()).isEqualTo("SCHEDULE");
        assertThat(atCutoff.scheduledFor()).isEqualTo(CUTOFF);

        // A slot 45 s late is not missed.
        Decision late = planner.plan(MINUTELY::next, NOW, NOW.plusSeconds(45), THRESHOLD, Policy.SKIP, 10);
        assertThat(late.source()).isEqualTo("SCHEDULE");
    }

    @Test
    void skipRecordsOneRowAndMovesToTheFirstSlotAtOrAfterTheCutoff() {
        Instant t = NOW.minus(Duration.ofHours(1));
        Decision skip = plan(t, Policy.SKIP, 10);
        assertThat(skip.action()).isEqualTo(Action.SKIP);
        assertThat(skip.scheduledFor()).isEqualTo(t);
        assertThat(skip.missedCount()).isEqualTo(59); // t .. t+58 min are < c = t+59 min
        assertThat(skip.capped()).isFalse();
        assertThat(skip.reason()).isEqualTo("missed");
        assertThat(skip.nextFireAt()).isEqualTo(CUTOFF);

        Decision one = plan(CUTOFF.minusSeconds(60), Policy.SKIP, 10);
        assertThat(one.missedCount()).isEqualTo(1);
        assertThat(one.nextFireAt()).isEqualTo(CUTOFF);
    }

    @Test
    void runOnceFiresTheLatestMissedSlot() {
        Instant t = NOW.minus(Duration.ofHours(1));
        Decision once = plan(t, Policy.RUN_ONCE, 10);
        assertThat(once.action()).isEqualTo(Action.FIRE);
        assertThat(once.source()).isEqualTo("CATCH_UP");
        assertThat(once.scheduledFor()).isEqualTo(CUTOFF.minusSeconds(60));
        assertThat(once.missedCount()).isEqualTo(59);
        assertThat(once.nextFireAt()).isEqualTo(CUTOFF);
    }

    @Test
    void runAllFiresEverySlotWithinTheLimitAndSkipsTheOldestAboveIt() {
        Instant t = NOW.minus(Duration.ofHours(1));
        Decision within = plan(t, Policy.RUN_ALL, 100);
        assertThat(within.action()).isEqualTo(Action.FIRE);
        assertThat(within.source()).isEqualTo("CATCH_UP");
        assertThat(within.scheduledFor()).isEqualTo(t);
        assertThat(within.nextFireAt()).isEqualTo(t.plusSeconds(60));

        Decision above = plan(t, Policy.RUN_ALL, 10);
        assertThat(above.action()).isEqualTo(Action.SKIP);
        assertThat(above.reason()).isEqualTo("catch-up limit");
        assertThat(above.scheduledFor()).isEqualTo(t);
        assertThat(above.missedCount()).isEqualTo(49);
        assertThat(above.nextFireAt()).isEqualTo(t.plus(Duration.ofMinutes(49)));
        // The next unit takes the kept slots one by one.
        Decision kept = plan(above.nextFireAt(), Policy.RUN_ALL, 10);
        assertThat(kept.source()).isEqualTo("CATCH_UP");
        assertThat(kept.scheduledFor()).isEqualTo(t.plus(Duration.ofMinutes(49)));
    }

    /** An irregular second-level schedule with a backlog above 10,000 slots, against a brute-force enumeration. */
    @Test
    void aCappedBacklogKeepsExactlyTheNewestSlotsOfABruteForceEnumeration() {
        CronSchedule irregular = CronSchedule.parse("0,1,3,7,15,31,32 * * * * *", "Europe/Berlin");
        Instant t = irregular.next(Instant.parse("2026-12-07T00:00:00Z"));
        Instant now = Instant.parse("2026-12-09T00:00:30Z");
        Instant c = now.minus(THRESHOLD);
        List<Instant> all = new ArrayList<>();
        for (Instant s = t; s.isBefore(c); s = irregular.next(s)) {
            all.add(s);
        }
        assertThat(all.size()).isGreaterThan(SlotPlanner.COUNT_CAP);
        List<Instant> kept = all.subList(all.size() - 100, all.size());
        Instant firstDue = irregular.next(all.getLast());

        Decision skip = planner.plan(irregular::next, t, now, THRESHOLD, Policy.RUN_ALL, 100);
        assertThat(skip.action()).isEqualTo(Action.SKIP);
        assertThat(skip.reason()).isEqualTo("catch-up limit");
        assertThat(skip.scheduledFor()).isEqualTo(t);
        assertThat(skip.missedCount()).isEqualTo(SlotPlanner.COUNT_CAP - 100);
        assertThat(skip.capped()).isTrue();
        assertThat(skip.nextFireAt()).isEqualTo(kept.getFirst());
        assertThat(skip.steps()).isLessThan(20_000);

        List<Instant> fired = new ArrayList<>();
        Instant cursor = skip.nextFireAt();
        Decision d;
        while ((d = planner.plan(irregular::next, cursor, now, THRESHOLD, Policy.RUN_ALL, 100)).source() != null
                && d.source().equals("CATCH_UP")) {
            fired.add(d.scheduledFor());
            cursor = d.nextFireAt();
        }
        assertThat(fired).isEqualTo(kept);
        assertThat(cursor).isEqualTo(firstDue);
        assertThat(d.source()).isEqualTo("SCHEDULE");

        Decision once = planner.plan(irregular::next, t, now, THRESHOLD, Policy.RUN_ONCE, 100);
        assertThat(once.scheduledFor()).isEqualTo(all.getLast());
        assertThat(once.missedCount()).isEqualTo(SlotPlanner.COUNT_CAP);
        assertThat(once.capped()).isTrue();
        assertThat(once.nextFireAt()).isEqualTo(firstDue);

        Decision skipAll = planner.plan(irregular::next, t, now, THRESHOLD, Policy.SKIP, 100);
        assertThat(skipAll.missedCount()).isEqualTo(SlotPlanner.COUNT_CAP);
        assertThat(skipAll.capped()).isTrue();
        assertThat(skipAll.nextFireAt()).isEqualTo(firstDue);
    }

    /** Every second in January, looked at in December: finding the tail needs more than 1,000,000 steps. */
    @Test
    void aBacklogBeyondTheStepBudgetIsSkippedUpToNow() {
        CronSchedule january = CronSchedule.parse("* * * * 1 *", "UTC");
        Instant t = Instant.parse("2025-01-01T00:00:00Z");
        Instant now = Instant.parse("2025-12-15T00:00:00Z");
        Decision decision = planner.plan(january::next, t, now, THRESHOLD, Policy.RUN_ONCE, 10);
        assertThat(decision.action()).isEqualTo(Action.SKIP);
        assertThat(decision.reason()).isEqualTo("backlog too large");
        assertThat(decision.scheduledFor()).isEqualTo(t);
        assertThat(decision.missedCount()).isEqualTo(SlotPlanner.COUNT_CAP);
        assertThat(decision.capped()).isTrue();
        assertThat(decision.nextFireAt()).isEqualTo(Instant.parse("2026-01-01T00:00:00Z"));
        assertThat(decision.steps()).isGreaterThan(SlotPlanner.STEP_BUDGET).isLessThan(SlotPlanner.STEP_BUDGET + 100);
    }

    @Test
    void aScheduleThatNeverFiresAgainLeavesNoCursor() {
        Instant only = NOW.minusSeconds(10);
        Decision decision = planner.plan(after -> after.isBefore(only) ? only : null, only, NOW, THRESHOLD,
                Policy.RUN_ONCE, 10);
        assertThat(decision.action()).isEqualTo(Action.FIRE);
        assertThat(decision.nextFireAt()).isNull();

        Decision missed = planner.plan(after -> after.isBefore(only) ? only : null, only, only.plusSeconds(3600),
                THRESHOLD, Policy.RUN_ONCE, 10);
        assertThat(missed.source()).isEqualTo("CATCH_UP");
        assertThat(missed.scheduledFor()).isEqualTo(only);
        assertThat(missed.nextFireAt()).isNull();
    }
}
