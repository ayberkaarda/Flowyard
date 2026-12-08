package dev.flowyard.api.observability;

import dev.flowyard.common.RunState;
import dev.flowyard.common.TaskState;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Gauges read from the database: {@code flowyard.tasks{state}}, {@code flowyard.runs{state}} and
 * {@code flowyard.dead.letters}. Scrapes only read memory; the values are refreshed on two schedules:
 *
 * <ul>
 *   <li>active states (tasks {@code PENDING}, {@code READY}, {@code RUNNING}, {@code FAILED_RETRYABLE}; runs
 *       {@code PENDING}, {@code RUNNING}) and the dead-letter queue every {@code flowyard.metrics.refresh-interval}
 *       (default 5 s). The counts read the partial indexes of migration V8, whose size follows the work in flight,
 *       not the history;</li>
 *   <li>terminal states (tasks {@code SUCCEEDED}, {@code DEAD}, {@code CANCELLED}, {@code UPSTREAM_FAILED}; runs
 *       {@code SUCCEEDED}, {@code FAILED}, {@code CANCELLED}) every
 *       {@code flowyard.metrics.terminal-refresh-interval} (default 60 s). These counts grow with the history and
 *       scan it, so they are read rarely and may lag by up to that interval.</li>
 * </ul>
 *
 * Every state has a series (0 when no row is in it). A failed refresh keeps the last values.
 */
@Component
public class StateGauges {

    private static final Logger log = LoggerFactory.getLogger(StateGauges.class);

    /** Served by {@code ix_task_instance_active_state}: the IN list must stay the index predicate. */
    public static final String ACTIVE_TASK_COUNTS = """
            SELECT state, count(*) AS n FROM task_instance
            WHERE state IN ('PENDING', 'READY', 'RUNNING', 'FAILED_RETRYABLE')
            GROUP BY state""";

    /** Served by {@code ix_run_active_state}: the IN list must stay the index predicate. */
    public static final String ACTIVE_RUN_COUNTS = """
            SELECT state, count(*) AS n FROM run WHERE state IN ('PENDING', 'RUNNING') GROUP BY state""";

    static final String TERMINAL_TASK_COUNTS = """
            SELECT state, count(*) AS n FROM task_instance
            WHERE state IN ('SUCCEEDED', 'DEAD', 'CANCELLED', 'UPSTREAM_FAILED')
            GROUP BY state""";

    static final String TERMINAL_RUN_COUNTS = """
            SELECT state, count(*) AS n FROM run WHERE state IN ('SUCCEEDED', 'FAILED', 'CANCELLED') GROUP BY state""";

    private final JdbcClient jdbc;
    private final Map<TaskState, AtomicLong> tasks = new EnumMap<>(TaskState.class);
    private final Map<RunState, AtomicLong> runs = new EnumMap<>(RunState.class);
    private final AtomicLong deadLetters = new AtomicLong();

    public StateGauges(JdbcClient jdbc, MeterRegistry registry) {
        this.jdbc = jdbc;
        for (TaskState state : TaskState.values()) {
            AtomicLong value = new AtomicLong();
            tasks.put(state, value);
            Gauge.builder("flowyard.tasks", value, AtomicLong::get)
                    .description("Task instances by state (refreshed on an interval)")
                    .tag("state", state.name())
                    .register(registry);
        }
        for (RunState state : RunState.values()) {
            AtomicLong value = new AtomicLong();
            runs.put(state, value);
            Gauge.builder("flowyard.runs", value, AtomicLong::get)
                    .description("Runs by state (refreshed on an interval)")
                    .tag("state", state.name())
                    .register(registry);
        }
        Gauge.builder("flowyard.dead.letters", deadLetters, AtomicLong::get)
                .description("Rows in the dead-letter queue (refreshed on an interval)")
                .register(registry);
    }

    @Scheduled(fixedDelayString = "${flowyard.metrics.refresh-interval:5s}", initialDelay = 0)
    void scheduledActiveRefresh() {
        try {
            refreshActive();
        } catch (RuntimeException e) {
            log.warn("Metric gauge refresh (active states) failed: {}", e.getMessage());
        }
    }

    @Scheduled(fixedDelayString = "${flowyard.metrics.terminal-refresh-interval:60s}", initialDelay = 0)
    void scheduledTerminalRefresh() {
        try {
            refreshTerminal();
        } catch (RuntimeException e) {
            log.warn("Metric gauge refresh (terminal states) failed: {}", e.getMessage());
        }
    }

    /** Reads every count now. */
    public void refresh() {
        refreshActive();
        refreshTerminal();
    }

    /** Reads the counts of the active states and the dead-letter queue. */
    public void refreshActive() {
        Map<String, Long> taskCounts = countBy(ACTIVE_TASK_COUNTS);
        tasks.forEach((state, value) -> {
            if (!state.isTerminal()) {
                value.set(taskCounts.getOrDefault(state.name(), 0L));
            }
        });
        Map<String, Long> runCounts = countBy(ACTIVE_RUN_COUNTS);
        runs.forEach((state, value) -> {
            if (!state.isTerminal()) {
                value.set(runCounts.getOrDefault(state.name(), 0L));
            }
        });
        deadLetters.set(jdbc.sql("SELECT count(*) FROM dead_letter").query(Long.class).single());
    }

    /** Reads the counts of the terminal states (scans the history). */
    public void refreshTerminal() {
        Map<String, Long> taskCounts = countBy(TERMINAL_TASK_COUNTS);
        tasks.forEach((state, value) -> {
            if (state.isTerminal()) {
                value.set(taskCounts.getOrDefault(state.name(), 0L));
            }
        });
        Map<String, Long> runCounts = countBy(TERMINAL_RUN_COUNTS);
        runs.forEach((state, value) -> {
            if (state.isTerminal()) {
                value.set(runCounts.getOrDefault(state.name(), 0L));
            }
        });
    }

    /** The last value of {@code flowyard.tasks{state}}. */
    public long taskCount(TaskState state) {
        return tasks.get(state).get();
    }

    private Map<String, Long> countBy(String sql) {
        Map<String, Long> counts = new HashMap<>();
        jdbc.sql(sql).query((rs, row) -> counts.put(rs.getString("state"), rs.getLong("n"))).list();
        return counts;
    }
}
