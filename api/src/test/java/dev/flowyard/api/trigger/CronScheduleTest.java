package dev.flowyard.api.trigger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** ADR 0008, tests 1 and 2: parsing, normalization, the DST rules (asserted literally) and the minimum interval. */
class CronScheduleTest {

    private static List<Instant> slots(String expression, String zone, String after, int count) {
        return CronSchedule.parse(expression, zone).upcoming(Instant.parse(after), count);
    }

    private static List<Instant> instants(String... values) {
        return java.util.Arrays.stream(values).map(Instant::parse).toList();
    }

    @Test
    void normalizesFiveAndSixFieldExpressionsAndMacros() {
        assertThat(CronSchedule.normalize("0 2 * * *")).isEqualTo("0 0 2 * * *");
        assertThat(CronSchedule.normalize("  0   2 * *  * ")).isEqualTo("0 0 2 * * *");
        assertThat(CronSchedule.normalize("*/10 * * * * *")).isEqualTo("*/10 * * * * *");
        assertThat(CronSchedule.normalize("@daily")).isEqualTo("0 0 0 * * *");
        assertThat(CronSchedule.normalize("@midnight")).isEqualTo("0 0 0 * * *");
        assertThat(CronSchedule.normalize("@hourly")).isEqualTo("0 0 * * * *");
        assertThat(CronSchedule.normalize("@weekly")).isEqualTo("0 0 0 * * 0");
        assertThat(CronSchedule.normalize("@monthly")).isEqualTo("0 0 0 1 * *");
        assertThat(CronSchedule.normalize("@yearly")).isEqualTo("0 0 0 1 1 *");
        assertThat(CronSchedule.normalize("@ANNUALLY")).isEqualTo("0 0 0 1 1 *");
        CronSchedule schedule = CronSchedule.parse("0 2 * * *", "Europe/Istanbul");
        assertThat(schedule.expression()).isEqualTo("0 2 * * *");
        assertThat(schedule.normalized()).isEqualTo("0 0 2 * * *");
        assertThat(slots("0 2 * * *", "Europe/Istanbul", "2026-12-09T12:00:00Z", 2))
                .isEqualTo(instants("2026-12-09T23:00:00Z", "2026-12-10T23:00:00Z"));
        assertThat(slots("@hourly", "UTC", "2026-12-09T12:00:00Z", 2))
                .isEqualTo(instants("2026-12-09T13:00:00Z", "2026-12-09T14:00:00Z"));
    }

    @Test
    void refusesInvalidExpressionsAndZones() {
        assertThatThrownBy(() -> CronSchedule.normalize("61 * * * *")).isInstanceOf(
                CronSchedule.InvalidCronException.class).hasMessageContaining("invalid");
        assertThatThrownBy(() -> CronSchedule.normalize("1 2 3")).hasMessageContaining("5 fields");
        assertThatThrownBy(() -> CronSchedule.normalize("1 2 3 4 5 6 7")).hasMessageContaining("5 fields");
        assertThatThrownBy(() -> CronSchedule.normalize("")).hasMessageContaining("required");
        assertThatThrownBy(() -> CronSchedule.normalize("@sometimes")).hasMessageContaining("5 fields");
        assertThatThrownBy(() -> CronSchedule.zone("Mars/Olympus")).hasMessageContaining("IANA");
        assertThatThrownBy(() -> CronSchedule.zone("+02:00")).hasMessageContaining("IANA");
        assertThatThrownBy(() -> CronSchedule.zone("UTC+01:00")).hasMessageContaining("IANA");
        assertThat(CronSchedule.zone("UTC").getId()).isEqualTo("UTC");
        assertThat(CronSchedule.zone("Europe/Berlin").getId()).isEqualTo("Europe/Berlin");
    }

    @Test
    void anExpressionThatNeverMatchesNeverFires() {
        CronSchedule never = CronSchedule.parse("0 0 30 2 *", "UTC");
        assertThat(never.next(Instant.parse("2026-01-01T00:00:00Z"))).isNull();
        assertThat(never.upcoming(Instant.parse("2026-01-01T00:00:00Z"), 5)).isEmpty();
    }

    /** The table of ADR 0008 "Time zones and DST", Europe/Berlin 2026, asserted literally. */
    @Test
    void springForwardGapIsShiftedAndCollisionsAreOneSlot() {
        assertThat(slots("30 2 * * *", "Europe/Berlin", "2026-03-27T12:00:00Z", 3)).isEqualTo(instants(
                "2026-03-28T01:30:00Z", "2026-03-29T01:30:00Z", "2026-03-30T00:30:00Z"));
        assertThat(slots("0 * * * *", "Europe/Berlin", "2026-03-29T00:00:00Z", 2)).isEqualTo(instants(
                "2026-03-29T01:00:00Z", "2026-03-29T02:00:00Z"));
    }

    @Test
    void fallBackOverlapFiresOnlyTheEarlierInstant() {
        assertThat(slots("30 2 * * *", "Europe/Berlin", "2026-10-23T12:00:00Z", 3)).isEqualTo(instants(
                "2026-10-24T00:30:00Z", "2026-10-25T00:30:00Z", "2026-10-26T01:30:00Z"));
        assertThat(slots("0 * * * *", "Europe/Berlin", "2026-10-24T22:59:59Z", 3)).isEqualTo(instants(
                "2026-10-24T23:00:00Z", "2026-10-25T00:00:00Z", "2026-10-25T02:00:00Z"));
    }

    @Test
    void mappedInstantsAreStrictlyIncreasingAcrossAYearOfTransitions() {
        CronSchedule schedule = CronSchedule.parse("*/20 * * * *", "Europe/Berlin");
        Instant previous = Instant.parse("2026-01-01T00:00:00Z");
        for (Instant slot : schedule.upcoming(previous, 30_000)) {
            assertThat(slot).isAfter(previous);
            previous = slot;
        }
    }

    /** Preview, the loop and catch-up enumerate with the same function. */
    @Test
    void previewLoopAndCatchUpUseOneEnumerator() {
        CronSchedule schedule = CronSchedule.parse("15,45 2,3 * * *", "Europe/Berlin");
        Instant from = Instant.parse("2026-03-27T00:00:00Z");
        List<Instant> walked = new ArrayList<>();
        Instant cursor = from;
        for (int i = 0; i < 12; i++) {
            cursor = schedule.next(cursor);
            walked.add(cursor);
        }
        assertThat(schedule.upcoming(from, 12)).isEqualTo(walked);
        // Catch-up through the planner walks the same slots: RUN_ONCE picks the newest missed one.
        SlotPlanner.Decision decision = new SlotPlanner().plan(schedule::next, walked.getFirst(),
                walked.get(11).plusSeconds(59), Duration.ofSeconds(60), SlotPlanner.Policy.RUN_ONCE, 10);
        assertThat(decision.scheduledFor()).isEqualTo(walked.get(10));
        assertThat(decision.missedCount()).isEqualTo(11);
        assertThat(decision.nextFireAt()).isEqualTo(walked.get(11));
    }

    // ---- Minimum interval (test 2) ----

    @Test
    void minimumIntervalIsExactForTheTimeOfDayFields() {
        assertThat(CronSchedule.parse("0,9,18,27,36,45 * * * * *", "UTC").minInterval().seconds()).isEqualTo(9);
        assertThat(CronSchedule.parse("0,10,20,30,40,50 * * * * *", "UTC").minInterval().seconds()).isEqualTo(10);
        assertThat(CronSchedule.parse("*/10 * * * * *", "UTC").minInterval().seconds()).isEqualTo(10);
        assertThat(CronSchedule.parse("0 2 * * *", "Europe/Istanbul").minInterval().seconds()).isEqualTo(86_400);
        assertThat(CronSchedule.parse("@hourly", "UTC").minInterval().seconds()).isEqualTo(3_600);
    }

    @Test
    void theMidnightWrapIsPartOfTheAnalysisAndNamesBothWallTimes() {
        CronSchedule.MinInterval interval = CronSchedule.parse("0,59 0,59 0,23 * * *", "UTC").minInterval();
        assertThat(interval.seconds()).isEqualTo(1);
        assertThat(interval.describe()).isEqualTo("23:59:59 -> 00:00:00 is 1 s");
    }

    @Test
    void aDstGapShiftThatBringsTwoTimesCloserIsFoundInBerlinButNotInUtc() {
        CronSchedule.MinInterval berlin = CronSchedule.parse("0,55 0,59 2,4 * * *", "Europe/Berlin").minInterval();
        assertThat(berlin.seconds()).isEqualTo(5);
        assertThat(berlin.describe()).contains("02:59:55").contains("04:00:00").endsWith("is 5 s");
        assertThat(CronSchedule.parse("0,55 0,59 2,4 * * *", "UTC").minInterval().seconds()).isEqualTo(55);
        // A collision (a shifted time meeting a real one) is one slot, not a zero interval.
        assertThat(CronSchedule.parse("0 30 2,3 * * *", "Europe/Berlin").minInterval().seconds()).isEqualTo(3_600);
    }

    /** Review finding: ordinary slots on both sides of a spring gap are closer in elapsed time than on the wall. */
    @Test
    void slotsOnBothSidesOfASpringGapAreMeasuredInElapsedTime() {
        CronSchedule.MinInterval berlin = CronSchedule.parse("0,55 0,59 1,3 * * *", "Europe/Berlin").minInterval();
        assertThat(berlin.seconds()).isEqualTo(5);
        assertThat(berlin.describe()).isEqualTo("01:59:55 -> 03:00:00 is 5 s");
        assertThat(CronSchedule.parse("0,55 0,59 1,3 * * *", "UTC").minInterval().seconds()).isEqualTo(55);
        // Cross-checked against the real instants of 29 March 2026.
        CronSchedule schedule = CronSchedule.parse("0,55 0,59 1,3 * * *", "Europe/Berlin");
        List<Instant> slots = schedule.upcoming(Instant.parse("2026-03-29T00:59:00Z"), 2);
        assertThat(Duration.between(slots.get(0), slots.get(1))).isEqualTo(Duration.ofSeconds(5));
    }
}
