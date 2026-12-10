package dev.flowyard.api.scheduling;

import com.fasterxml.jackson.databind.JsonNode;
import dev.flowyard.api.scheduling.SchedulingRepository.SampleRow;
import dev.flowyard.api.scheduling.SchedulingRepository.TenantRow;
import dev.flowyard.api.web.BadRequestException;
import dev.flowyard.api.web.JsonSupport;
import dev.flowyard.common.workflow.Scheduling;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * The scheduling overview and weights (ADR 0010). The overview is served from the latest sample of the leader's
 * sampler plus the current weights, so open dashboards on any replica cost one indexed read, not a scan.
 */
@Service
public class SchedulingService {

    /** One priority lane of a tenant: its available rows, capped like the tenant's. */
    public record Lane(int priority, int available, boolean capped) {
    }

    /**
     * One tenant of the overview. {@code available}: READY rows due now, capped at {@code readyCountCap}
     * ({@code availableCapped}); {@code delayed}: READY rows not yet due (retries in backoff), capped likewise;
     * {@code fairShare}: the weighted water-filling of {@code runningTotal} over the tenants with demand, as a share
     * of {@code runningTotal} ({@code fairSlots} in slots); {@code actualShare}: {@code running / runningTotal}.
     */
    public record TenantView(String tenant, int weight, String description, int running, int available,
            boolean availableCapped, int delayed, boolean delayedCapped, Long oldestWaitMillis, double fairSlots,
            double fairShare, double actualShare, List<Lane> lanes) {
    }

    /** {@code sampledAt} null (and {@code tenants} empty) before the first sample. */
    public record Overview(OffsetDateTime sampledAt, Long sampleAgeMillis, long sampleIntervalMillis,
            int readyCountCap, int runningTotal, List<TenantView> tenants) {
    }

    public record SeriesTenant(String tenant, int weight, int running, int available, int delayed,
            Long oldestWaitMillis) {
    }

    public record SeriesPoint(OffsetDateTime ts, int runningTotal, List<SeriesTenant> tenants) {
    }

    public record Series(long sampleIntervalMillis, int minutes, List<SeriesPoint> samples) {
    }

    public record TenantWeight(String tenant, int weight, String description, OffsetDateTime createdAt,
            OffsetDateTime updatedAt) {
    }

    private final SchedulingRepository repository;
    private final SchedulingProperties properties;
    private final JsonSupport json;

    public SchedulingService(SchedulingRepository repository, SchedulingProperties properties, JsonSupport json) {
        this.repository = repository;
        this.properties = properties;
        this.json = json;
    }

    /** The overview from the latest sample, optionally for one tenant (shares still computed over all). */
    public Overview overview(String tenantFilter) {
        if (tenantFilter != null) {
            checkTenant(tenantFilter);
        }
        SchedulingRepository.Sample sample = repository.latest();
        List<SampleRow> rows = sample.rows();
        Map<String, TenantRow> current = new HashMap<>();
        repository.tenants().forEach(t -> current.put(t.tenant(), t));
        int cap = properties.readyCountCap();
        int runningTotal = rows.stream().mapToInt(SampleRow::running).sum();
        Map<String, Double> fair = fairSlots(rows, current, runningTotal);
        List<TenantView> views = new ArrayList<>();
        OffsetDateTime sampledAt = sample.ts();
        for (SampleRow row : rows) {
            if (tenantFilter != null && !tenantFilter.equals(row.tenant())) {
                continue;
            }
            TenantRow weight = current.get(row.tenant());
            double slots = fair.getOrDefault(row.tenant(), 0.0);
            views.add(new TenantView(row.tenant(), weight == null ? 1 : weight.weight(),
                    weight == null ? null : weight.description(), row.running(), row.available(),
                    row.available() >= cap, row.delayed(), row.delayed() >= cap, row.oldestWaitMs(), slots,
                    runningTotal == 0 ? 0 : slots / runningTotal,
                    runningTotal == 0 ? 0 : (double) row.running() / runningTotal, lanes(row, cap)));
        }
        Long age = sampledAt == null ? null
                : Math.max(0, Duration.between(sampledAt.toInstant(), java.time.Instant.now()).toMillis());
        return new Overview(sampledAt, age, properties.sampleInterval().toMillis(), cap, runningTotal, views);
    }

    private List<Lane> lanes(SampleRow row, int cap) {
        List<Lane> lanes = new ArrayList<>();
        JsonNode counts = json.tree(row.availableByPriority());
        if (counts != null) {
            for (Iterator<Map.Entry<String, JsonNode>> it = counts.fields(); it.hasNext(); ) {
                Map.Entry<String, JsonNode> e = it.next();
                int n = e.getValue().asInt();
                lanes.add(new Lane(Integer.parseInt(e.getKey()), n, n >= cap));
            }
        }
        lanes.sort((a, b) -> Integer.compare(b.priority(), a.priority()));
        return lanes;
    }

    /**
     * Weighted max-min fair division of {@code total} slots over the tenants with demand ({@code running +
     * available}), each capped by its demand (progressive filling).
     */
    static Map<String, Double> fairSlots(List<SampleRow> rows, Map<String, TenantRow> weights, int total) {
        Map<String, Double> out = new LinkedHashMap<>();
        Map<String, Double> demand = new LinkedHashMap<>();
        Map<String, Integer> weight = new HashMap<>();
        for (SampleRow row : rows) {
            double d = row.running() + row.available();
            if (d > 0) {
                demand.put(row.tenant(), d);
                TenantRow w = weights.get(row.tenant());
                weight.put(row.tenant(), w == null ? 1 : w.weight());
            }
            out.put(row.tenant(), 0.0);
        }
        double left = total;
        while (left > 1e-9 && !demand.isEmpty()) {
            double weightSum = demand.keySet().stream().mapToInt(weight::get).sum();
            double perWeight = left / weightSum;
            // The tightest tenant decides how far every tenant can be filled in this round.
            double step = perWeight;
            for (Map.Entry<String, Double> e : demand.entrySet()) {
                step = Math.min(step, (e.getValue() - out.get(e.getKey())) / weight.get(e.getKey()));
            }
            List<String> full = new ArrayList<>();
            for (String tenant : demand.keySet()) {
                double add = step * weight.get(tenant);
                out.merge(tenant, add, Double::sum);
                left -= add;
                if (demand.get(tenant) - out.get(tenant) <= 1e-9) {
                    full.add(tenant);
                }
            }
            full.forEach(demand::remove);
            if (full.isEmpty()) {
                break;
            }
        }
        return out;
    }

    /** The samples of the last {@code minutes}, oldest first, grouped by sample. */
    public Series series(int minutes) {
        if (minutes < 1 || minutes > 1440) {
            throw new BadRequestException("minutes must be between 1 and 1440");
        }
        List<SeriesPoint> points = new ArrayList<>();
        OffsetDateTime ts = null;
        List<SeriesTenant> tenants = null;
        int running = 0;
        for (SampleRow row : repository.since(minutes)) {
            if (!row.ts().equals(ts)) {
                if (ts != null) {
                    points.add(new SeriesPoint(ts, running, tenants));
                }
                ts = row.ts();
                tenants = new ArrayList<>();
                running = 0;
            }
            if (SchedulingRepository.PASS_MARKER.equals(row.tenant())) {
                continue; // an idle pass is a point without tenants
            }
            tenants.add(new SeriesTenant(row.tenant(), row.weight(), row.running(), row.available(), row.delayed(),
                    row.oldestWaitMs()));
            running += row.running();
        }
        if (ts != null) {
            points.add(new SeriesPoint(ts, running, tenants));
        }
        return new Series(properties.sampleInterval().toMillis(), minutes, points);
    }

    public List<TenantWeight> tenants() {
        return repository.tenants().stream().map(SchedulingService::view).toList();
    }

    public TenantWeight put(String tenant, Integer weight, String description) {
        checkTenant(tenant);
        if (weight == null || weight < 1 || weight > 100) {
            throw new BadRequestException("weight must be between 1 and 100");
        }
        if (description != null && (description.length() > 500 || description.indexOf('\0') >= 0)) {
            throw new BadRequestException("description must be at most 500 characters without U+0000");
        }
        return view(repository.upsert(tenant, weight, description));
    }

    /** Back to weight 1; idempotent (no row is no change). Runs are not touched. */
    public void delete(String tenant) {
        checkTenant(tenant);
        repository.delete(tenant);
    }

    private static TenantWeight view(TenantRow row) {
        return new TenantWeight(row.tenant(), row.weight(), row.description(), row.createdAt(), row.updatedAt());
    }

    private static void checkTenant(String tenant) {
        if (!Scheduling.validTenant(tenant)) {
            throw new BadRequestException("tenant must match " + Scheduling.TENANT_PATTERN.pattern());
        }
    }
}
