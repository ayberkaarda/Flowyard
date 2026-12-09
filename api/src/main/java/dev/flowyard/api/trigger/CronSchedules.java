package dev.flowyard.api.trigger;

import java.util.LinkedHashMap;
import java.util.Map;

/** Parsed schedules by (expression, time zone): the loop parses each trigger's expression once, not per unit. */
public class CronSchedules {

    private static final int MAX_ENTRIES = 2_000;

    private final Map<String, CronSchedule> cache = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, CronSchedule> eldest) {
            return size() > MAX_ENTRIES;
        }
    };

    public synchronized CronSchedule get(String expression, String timezone) {
        String key = timezone + "\u0001" + expression;
        CronSchedule schedule = cache.get(key);
        if (schedule == null) {
            schedule = CronSchedule.parse(expression, timezone);
            cache.put(key, schedule);
        }
        return schedule;
    }
}
