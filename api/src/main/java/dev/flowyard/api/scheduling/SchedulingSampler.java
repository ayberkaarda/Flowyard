package dev.flowyard.api.scheduling;

import dev.flowyard.api.leader.LeaderTask;
import dev.flowyard.api.leader.Term;
import dev.flowyard.api.scheduling.SchedulingRepository.SampleRow;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MultiGauge;
import io.micrometer.core.instrument.Tags;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import org.springframework.stereotype.Component;

/**
 * Leader-only loop {@value #LOOP} (ADR 0010): every {@code sample-interval} one statement writes a sample of the
 * per-tenant counts into the unlogged {@code scheduling_sample}, a second deletes samples older than
 * {@code sample-retention}, and the per-tenant gauges are set from the sample just written. Two leaders overlapping
 * write two samples with different {@code ts}; readers take the latest, so the overlap is cosmetic.
 *
 * <p>Gauges: {@code flowyard_tenant_tasks{tenant,state=running|available|delayed}},
 * {@code flowyard_tenant_oldest_wait_seconds{tenant}} and {@code flowyard_tenant_weight{tenant}} for the
 * {@code metrics-max-tenants} busiest tenants (running plus available); the rest are summed under
 * {@code tenant="_other"} (oldest wait: the maximum, weight: absent), so label cardinality stays bounded. Registered
 * while this replica leads, removed when the term ends.
 */
@Component
public class SchedulingSampler implements LeaderTask {

    public static final String LOOP = "scheduling-sampler";
    static final String OTHER = "_other";

    private final SchedulingRepository repository;
    private final SchedulingProperties properties;
    private final MultiGauge tasks;
    private final MultiGauge oldestWait;
    private final MultiGauge weights;
    /** Set while this replica leads (between termStarted and termEnded). */
    private boolean leading;

    public SchedulingSampler(SchedulingRepository repository, SchedulingProperties properties,
            MeterRegistry registry) {
        this.repository = repository;
        this.properties = properties;
        this.tasks = MultiGauge.builder("flowyard.tenant.tasks")
                .description("Tasks per tenant by state from the latest scheduling sample (leader only)")
                .register(registry);
        this.oldestWait = MultiGauge.builder("flowyard.tenant.oldest.wait")
                .description("Wait of the oldest available task per tenant (leader only)")
                .baseUnit("seconds")
                .register(registry);
        this.weights = MultiGauge.builder("flowyard.tenant.weight")
                .description("Scheduling weight per tenant (leader only)")
                .register(registry);
    }

    @Override
    public String loopName() {
        return LOOP;
    }

    @Override
    public Duration interval() {
        return properties.sampleInterval();
    }

    @Override
    public void pass(BooleanSupplier proceed) {
        if (!proceed.getAsBoolean()) {
            return;
        }
        List<SampleRow> sampled = repository.sample(properties.readyCountCap());
        export(sampled, proceed);
        if (proceed.getAsBoolean()) {
            repository.prune(properties.sampleRetention().toMillis());
        }
    }

    @Override
    public synchronized void termStarted(Term term) {
        leading = true;
    }

    @Override
    public void termEnded(Term term, Executor worker) {
        clear();
    }

    /** Removes every per-tenant series (a standby exports none) and exports nothing until the next term. */
    synchronized void clear() {
        leading = false;
        tasks.register(List.of(), true);
        oldestWait.register(List.of(), true);
        weights.register(List.of(), true);
    }

    /**
     * Sets the gauges from the sample this pass wrote (none: no series): the busiest tenants by name, the rest under
     * {@value #OTHER}. Nothing while this replica does not lead (checked under the lock {@link #clear} takes).
     */
    private synchronized void export(List<SampleRow> sample, BooleanSupplier proceed) {
        if (!leading || !proceed.getAsBoolean()) {
            return;
        }
        List<SampleRow> sorted = new ArrayList<>(sample);
        sorted.sort(Comparator.comparingLong((SampleRow r) -> -(long) (r.running() + r.available()))
                .thenComparing(SampleRow::tenant));
        int max = properties.metricsMaxTenants();
        List<MultiGauge.Row<?>> taskRows = new ArrayList<>();
        List<MultiGauge.Row<?>> waitRows = new ArrayList<>();
        List<MultiGauge.Row<?>> weightRows = new ArrayList<>();
        long otherRunning = 0;
        long otherAvailable = 0;
        long otherDelayed = 0;
        double otherWait = 0;
        boolean others = false;
        for (int i = 0; i < sorted.size(); i++) {
            SampleRow row = sorted.get(i);
            double wait = row.oldestWaitMs() == null ? 0 : row.oldestWaitMs() / 1000.0;
            if (i < max) {
                taskRows.add(MultiGauge.Row.of(Tags.of("tenant", row.tenant(), "state", "running"), row.running()));
                taskRows.add(MultiGauge.Row.of(Tags.of("tenant", row.tenant(), "state", "available"),
                        row.available()));
                taskRows.add(MultiGauge.Row.of(Tags.of("tenant", row.tenant(), "state", "delayed"), row.delayed()));
                waitRows.add(MultiGauge.Row.of(Tags.of("tenant", row.tenant()), wait));
                weightRows.add(MultiGauge.Row.of(Tags.of("tenant", row.tenant()), row.weight()));
            } else {
                others = true;
                otherRunning += row.running();
                otherAvailable += row.available();
                otherDelayed += row.delayed();
                otherWait = Math.max(otherWait, wait);
            }
        }
        if (others) {
            taskRows.add(MultiGauge.Row.of(Tags.of("tenant", OTHER, "state", "running"), otherRunning));
            taskRows.add(MultiGauge.Row.of(Tags.of("tenant", OTHER, "state", "available"), otherAvailable));
            taskRows.add(MultiGauge.Row.of(Tags.of("tenant", OTHER, "state", "delayed"), otherDelayed));
            waitRows.add(MultiGauge.Row.of(Tags.of("tenant", OTHER), otherWait));
        }
        tasks.register(taskRows, true);
        oldestWait.register(waitRows, true);
        weights.register(weightRows, true);
    }
}
