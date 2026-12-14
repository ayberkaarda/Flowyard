package dev.flowyard.api.observability;

import dev.flowyard.api.leader.LeaderTask;
import dev.flowyard.api.leader.Term;
import dev.flowyard.api.workers.WorkerRegistry;
import dev.flowyard.common.RunState;
import dev.flowyard.common.TaskState;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Gauges read from the database: {@code flowyard.tasks{state}}, {@code flowyard.runs{state}},
 * {@code flowyard.dead.letters} and {@code flowyard.workers{worker_kind}}. Scrapes only read memory; the values are
 * refreshed on two schedules:
 *
 * <ul>
 *   <li>active states (tasks {@code PENDING}, {@code READY}, {@code RUNNING}, {@code FAILED_RETRYABLE}; runs
 *       {@code PENDING}, {@code RUNNING}), the dead-letter queue and the live workers every
 *       {@code flowyard.metrics.refresh-interval} (default 5 s). The task and run counts read the partial
 *       indexes of migration V8, whose size follows the work in flight, not the history;</li>
 *   <li>terminal states (tasks {@code SUCCEEDED}, {@code DEAD}, {@code CANCELLED}, {@code UPSTREAM_FAILED}; runs
 *       {@code SUCCEEDED}, {@code FAILED}, {@code CANCELLED}) every
 *       {@code flowyard.metrics.terminal-refresh-interval} (default 60 s). These counts grow with the history and
 *       scan it, so they are read rarely and may lag by up to that interval.</li>
 * </ul>
 *
 * Every state has a series (0 when no row is in it). A failed refresh keeps the last values.
 *
 * <p>Only the control-plane leader refreshes and exports them (ADR 0007, loop {@value #LOOP}): the series are
 * registered when a term begins, with a full refresh as the term's first pass, and removed when it ends, so a standby
 * exports no such series and the history is scanned by one replica. Dashboards aggregate them with
 * {@code max by (state)}, so the seconds in which two replicas overlap cannot double a value.
 */
@Component
public class StateGauges implements LeaderTask {

    public static final String LOOP = "gauges";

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
    private final MeterRegistry registry;
    private final Duration refreshInterval;
    private final long terminalRefreshNanos;
    private final Map<TaskState, AtomicLong> tasks = new EnumMap<>(TaskState.class);
    private final Map<RunState, AtomicLong> runs = new EnumMap<>(RunState.class);
    private final AtomicLong deadLetters = new AtomicLong();
    private final WorkerRegistry workerRegistry;
    private final Map<String, AtomicLong> workers = new HashMap<>();
    private final List<Meter> registered = new ArrayList<>();
    private volatile long nextTerminalRefresh;
    private volatile boolean terminalDue = true;

    public StateGauges(JdbcClient jdbc, MeterRegistry registry, WorkerRegistry workerRegistry,
            @Value("${flowyard.metrics.refresh-interval:5s}") Duration refreshInterval,
            @Value("${flowyard.metrics.terminal-refresh-interval:60s}") Duration terminalRefreshInterval) {
        this.jdbc = jdbc;
        this.registry = registry;
        this.workerRegistry = workerRegistry;
        this.refreshInterval = refreshInterval;
        this.terminalRefreshNanos = terminalRefreshInterval.toNanos();
        for (TaskState state : TaskState.values()) {
            tasks.put(state, new AtomicLong());
        }
        for (RunState state : RunState.values()) {
            runs.put(state, new AtomicLong());
        }
        for (String kind : WorkerRegistry.KIND_LABELS) {
            workers.put(kind, new AtomicLong());
        }
    }

    @Override
    public String loopName() {
        return LOOP;
    }

    @Override
    public Duration interval() {
        return refreshInterval;
    }

    /** Registers the series; the term's first pass (at once) refreshes every count. */
    @Override
    public synchronized void termStarted(Term term) {
        terminalDue = true;
        if (!registered.isEmpty()) {
            return;
        }
        tasks.forEach((state, value) -> registered.add(Gauge.builder("flowyard.tasks", value, AtomicLong::get)
                .description("Task instances by state (refreshed on an interval, exported by the leader only)")
                .tag("state", state.name())
                .register(registry)));
        runs.forEach((state, value) -> registered.add(Gauge.builder("flowyard.runs", value, AtomicLong::get)
                .description("Runs by state (refreshed on an interval, exported by the leader only)")
                .tag("state", state.name())
                .register(registry)));
        registered.add(Gauge.builder("flowyard.dead.letters", deadLetters, AtomicLong::get)
                .description("Rows in the dead-letter queue (refreshed on an interval, exported by the leader only)")
                .register(registry));
        workers.forEach((kind, value) -> registered.add(Gauge.builder("flowyard.workers", value, AtomicLong::get)
                .description("Live worker processes by kind (refreshed on an interval, exported by the leader only)")
                .tag("worker_kind", kind)
                .register(registry)));
    }

    /** Removes the series: a standby exports none. */
    @Override
    public synchronized void termEnded(Term term, Executor worker) {
        registered.forEach(registry::remove);
        registered.clear();
    }

    /** True while the series are registered (this replica leads). */
    public synchronized boolean exported() {
        return !registered.isEmpty();
    }

    /** Active states on every pass, terminal states when {@code terminal-refresh-interval} has passed. */
    @Override
    public void pass(BooleanSupplier proceed) {
        if (!proceed.getAsBoolean()) {
            return;
        }
        refreshActive();
        long now = System.nanoTime();
        if ((terminalDue || now - nextTerminalRefresh >= 0) && proceed.getAsBoolean()) {
            refreshTerminal();
            synchronized (this) {
                if (proceed.getAsBoolean()) {
                    terminalDue = false;
                    nextTerminalRefresh = now + terminalRefreshNanos;
                }
            }
        }
    }

    /** Reads every count now. */
    public void refresh() {
        refreshActive();
        refreshTerminal();
    }

    /** Reads the counts of the active states, the dead-letter queue and the live workers. */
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
        Map<String, Long> workerCounts = workerRegistry.liveByKind();
        workers.forEach((kind, value) -> value.set(workerCounts.getOrDefault(kind, 0L)));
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
