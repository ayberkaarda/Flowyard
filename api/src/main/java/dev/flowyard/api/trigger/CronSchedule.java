package dev.flowyard.api.trigger;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.zone.ZoneOffsetTransition;
import java.time.zone.ZoneRules;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.scheduling.support.CronExpression;

/**
 * A cron expression in a time zone, with Flowyard's own mapping from wall-clock times to instants (ADR 0008, "Time
 * zones and DST"). Spring's {@link CronExpression} only matches fields against local wall times
 * ({@link LocalDateTime}); every zone rule is applied here:
 *
 * <ol>
 *   <li>a normal wall time is its single instant;</li>
 *   <li>a wall time that occurs twice (clocks set back) is its <em>earlier</em> instant; the second occurrence never
 *       fires;</li>
 *   <li>a wall time that does not exist (clocks set forward) is shifted forward by the length of the gap;</li>
 *   <li>wall times that map to the same instant are one slot;</li>
 *   <li>{@link #next(Instant)} is the first mapped instant strictly after its argument.</li>
 * </ol>
 *
 * Preview, scheduling and catch-up all enumerate slots through {@link #next(Instant)}.
 */
public final class CronSchedule {

    private static final Map<String, String> MACROS = Map.of(
            "@yearly", "0 0 0 1 1 *",
            "@annually", "0 0 0 1 1 *",
            "@monthly", "0 0 0 1 * *",
            "@weekly", "0 0 0 * * 0",
            "@daily", "0 0 0 * * *",
            "@midnight", "0 0 0 * * *",
            "@hourly", "0 0 * * * *");

    private static final int SECONDS_PER_DAY = 86_400;
    private static final DateTimeFormatter WALL = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final Set<String> ZONE_IDS = Set.copyOf(ZoneId.getAvailableZoneIds());

    private final String expression;
    private final String normalized;
    private final ZoneId zone;
    private final ZoneRules rules;
    private final CronExpression cron;

    private CronSchedule(String expression, String normalized, ZoneId zone, CronExpression cron) {
        this.expression = expression;
        this.normalized = normalized;
        this.zone = zone;
        this.rules = zone.getRules();
        this.cron = cron;
    }

    /** A parse or validation error; the message is meant for the API client. */
    public static final class InvalidCronException extends IllegalArgumentException {

        public InvalidCronException(String message) {
            super(message);
        }
    }

    /**
     * Parses a 5-field standard expression (seconds {@code 0} prepended), a 6-field expression with seconds, or one
     * of the macros, in a region-based time zone ({@code UTC} is the only fixed offset accepted).
     */
    public static CronSchedule parse(String expression, String timezone) {
        return new CronSchedule(expression, normalize(expression), zone(timezone),
                CronExpression.parse(normalize(expression)));
    }

    /** The 6-field form actually used; throws {@link InvalidCronException} for anything else. */
    public static String normalize(String expression) {
        if (expression == null || expression.isBlank()) {
            throw new InvalidCronException("expression is required");
        }
        if (expression.length() > 200) {
            throw new InvalidCronException("expression is longer than 200 characters");
        }
        String trimmed = expression.strip();
        String macro = MACROS.get(trimmed.toLowerCase(Locale.ROOT));
        String[] fields = trimmed.split("\\s+");
        String normalized;
        if (macro != null) {
            normalized = macro;
        } else if (fields.length == 5) {
            normalized = "0 " + String.join(" ", fields);
        } else if (fields.length == 6) {
            normalized = String.join(" ", fields);
        } else {
            throw new InvalidCronException("expression must have 5 fields (minute hour day month weekday), 6 fields "
                    + "(with seconds first) or be one of @yearly @annually @monthly @weekly @daily @midnight @hourly");
        }
        try {
            CronExpression.parse(normalized);
        } catch (IllegalArgumentException e) {
            throw new InvalidCronException("expression is invalid: " + e.getMessage());
        }
        return normalized;
    }

    /** A region-based IANA zone id; fixed offsets only as {@code UTC}. */
    public static ZoneId zone(String timezone) {
        if (timezone == null || timezone.isBlank()) {
            throw new InvalidCronException("timezone is required");
        }
        if (!ZONE_IDS.contains(timezone)) {
            throw new InvalidCronException("timezone '" + (timezone.length() > 60 ? timezone.substring(0, 60) + "..."
                    : timezone) + "' is not a region-based IANA time zone id (for example Europe/Istanbul or UTC)");
        }
        return ZoneId.of(timezone);
    }

    public String expression() {
        return expression;
    }

    public String normalized() {
        return normalized;
    }

    public ZoneId zone() {
        return zone;
    }

    /** The first slot strictly after {@code after}, or {@code null} when the expression never fires again. */
    public Instant next(Instant after) {
        ZoneOffsetTransition segmentStart = rules.previousTransition(after.plusNanos(1));
        Instant x = after;
        Instant best = null;
        // Walk the offset segments from the one containing x. Each segment: the normally mapped wall times (minus the
        // second occurrences of an overlap at its start) and the shifted wall times of a gap at its start.
        for (int segments = 0; segments < 10_000; segments++) {
            ZoneOffset offset = segmentStart == null ? rules.getOffset(x) : segmentStart.getOffsetAfter();
            ZoneOffsetTransition segmentEnd = rules.nextTransition(segmentStart == null ? x
                    : segmentStart.getInstant());
            if (segmentEnd != null && !segmentEnd.getInstant().isAfter(x)) {
                segmentEnd = rules.nextTransition(x);
            }
            Instant end = segmentEnd == null ? null : segmentEnd.getInstant();

            LocalDateTime from = LocalDateTime.ofInstant(x, offset);
            if (segmentStart != null && segmentStart.isOverlap() && from.isBefore(segmentStart.getDateTimeBefore())) {
                // Second occurrences of the repeated wall times: skip them.
                from = segmentStart.getDateTimeBefore().minusNanos(1);
            }
            LocalDateTime wall = cron.next(from);
            if (wall != null) {
                Instant normal = wall.toInstant(offset);
                if (end == null || normal.isBefore(end)) {
                    best = min(best, normal);
                }
            }
            if (segmentStart != null && segmentStart.isGap()) {
                LocalDateTime gapWall = cron.next(LocalDateTime.ofInstant(x, segmentStart.getOffsetBefore()));
                if (gapWall != null && gapWall.isBefore(segmentStart.getDateTimeAfter())) {
                    best = min(best, gapWall.toInstant(segmentStart.getOffsetBefore()));
                }
            }
            if (wall == null || end == null || (best != null && best.isBefore(end))) {
                return best;
            }
            x = end.minusNanos(1);
            segmentStart = segmentEnd;
        }
        return best;
    }

    /** The next {@code count} slots after {@code after} (fewer when the expression stops firing). */
    public List<Instant> upcoming(Instant after, int count) {
        List<Instant> slots = new ArrayList<>(count);
        Instant cursor = after;
        while (slots.size() < count) {
            cursor = next(cursor);
            if (cursor == null) {
                break;
            }
            slots.add(cursor);
        }
        return slots;
    }

    private static Instant min(Instant a, Instant b) {
        return a == null || b.isBefore(a) ? b : a;
    }

    // ---- Minimum interval (ADR 0008, "Minimum interval") ----

    /** The smallest interval between two slots and the two wall times that have it. */
    public record MinInterval(long seconds, String from, String to) {

        public String describe() {
            return from + " -> " + to + " is " + seconds + " s";
        }
    }

    /**
     * The smallest possible interval between two consecutive slots, exactly from the expression's time-of-day
     * fields and the zone's gap transitions of the next 100 years; independent of the current time. Across midnight
     * the next matching day is assumed to be the very next day (a lower bound).
     */
    public MinInterval minInterval() {
        int[] times = timesOfDay();
        MinInterval best = new MinInterval(SECONDS_PER_DAY - times[times.length - 1] + times[0],
                wall(times[times.length - 1]), wall(times[0]));
        for (int i = 1; i < times.length; i++) {
            int d = times[i] - times[i - 1];
            if (d < best.seconds()) {
                best = new MinInterval(d, wall(times[i - 1]), wall(times[i]));
            }
        }
        for (int[] gap : gaps()) {
            best = gapInterval(times, gap[0], gap[1], best);
        }
        return best;
    }

    /** The sorted seconds of the day matched by the seconds, minutes and hours fields. */
    int[] timesOfDay() {
        String[] fields = normalized.split(" ");
        CronExpression timeOnly = CronExpression.parse(fields[0] + " " + fields[1] + " " + fields[2] + " * * *");
        LocalDate day = LocalDate.of(2000, 1, 1);
        List<Integer> times = new ArrayList<>();
        LocalDateTime t = day.atStartOfDay().minusNanos(1);
        while (true) {
            t = timeOnly.next(t);
            if (t == null || !t.toLocalDate().equals(day)) {
                break;
            }
            times.add(t.toLocalTime().toSecondOfDay());
        }
        return times.stream().mapToInt(Integer::intValue).toArray();
    }

    /** Distinct (local start second of day, length in seconds) of the zone's gaps in the next 100 years. */
    private List<int[]> gaps() {
        Set<List<Integer>> seen = new HashSet<>();
        List<int[]> gaps = new ArrayList<>();
        Instant t = Instant.now().minus(Duration.ofDays(366));
        Instant limit = Instant.now().plus(Duration.ofDays(366L * 100));
        int guard = 0;
        while (guard++ < 1_000) {
            ZoneOffsetTransition transition = rules.nextTransition(t);
            if (transition == null || transition.getInstant().isAfter(limit)) {
                break;
            }
            if (transition.isGap()) {
                int start = transition.getDateTimeBefore().toLocalTime().toSecondOfDay();
                int length = (int) transition.getDuration().getSeconds();
                if (seen.add(List.of(start, length))) {
                    gaps.add(new int[] {start, length});
                }
            }
            t = transition.getInstant();
        }
        return gaps;
    }

    /**
     * The day of a gap {@code [start, start + length)}, in elapsed seconds from the start of the day (by the offset
     * before the gap): a time before or inside the gap keeps its value (a time inside is shifted forward by the gap on
     * the wall clock, which is the same instant), a time after the gap is {@code length} seconds earlier than its wall
     * time. Consecutive mapped times must also meet the bound unless they are equal (a collision is one slot); this
     * covers ordinary slots on both sides of the gap ({@code 01:59:55 -> 03:00:00} is 5 s in a one-hour gap at
     * 02:00). The next day's times continue past 86,400.
     */
    private static MinInterval gapInterval(int[] times, int start, int length, MinInterval best) {
        TreeSet<Integer> mapped = new TreeSet<>();
        java.util.Map<Integer, String> label = new java.util.HashMap<>();
        for (int day = 0; day < 2; day++) {
            for (int time : times) {
                int t = time + day * SECONDS_PER_DAY;
                String name = wall(time);
                int value;
                if (t < start) {
                    value = t;
                } else if (t < start + length) {
                    value = t;
                    name = wall(time) + " (" + wall((t + length) % SECONDS_PER_DAY) + " after the DST gap)";
                } else {
                    value = t - length;
                }
                if (mapped.add(value)) {
                    label.put(value, name);
                }
            }
        }
        Integer previous = null;
        for (int value : mapped) {
            if (previous != null) {
                int d = value - previous;
                if (d > 0 && d < best.seconds()) {
                    best = new MinInterval(d, label.get(previous), label.get(value));
                }
            }
            previous = value;
        }
        return best;
    }

    private static String wall(int secondOfDay) {
        return WALL.format(LocalTime.ofSecondOfDay(secondOfDay % SECONDS_PER_DAY));
    }
}
