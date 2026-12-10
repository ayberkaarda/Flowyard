package dev.flowyard.api.rerun;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The re-run plan of ADR 0009 ("Re-run from a node"): every row of the source run gets exactly one plan, computed in
 * this order from one snapshot of its rows and edges (structural edges included):
 *
 * <ol>
 *   <li>{@code D}: the selected row and all its descendants;</li>
 *   <li>{@code DROP}: materialised fan-out children whose source row is in {@code D};</li>
 *   <li>{@code RERUN}: {@code D} minus {@code DROP};</li>
 *   <li>{@code COPY}: every row outside {@code D} that succeeded;</li>
 *   <li>{@code RUN}: every other row (dead, upstream-failed, cancelled), created again and run.</li>
 * </ol>
 * A created row that is not copied starts {@code READY} when all its parents among the created rows are copied,
 * otherwise {@code PENDING}. Pure; the preview, the inserted rows, the stored counts and the response all come from it.
 */
public final class RerunPlanner {

    public enum Plan { COPY, RERUN, RUN, DROP }

    public record SourceRow(UUID id, String key, String state, String fanOutKey, Integer fanOutIndex) {
    }

    public record Edge(String parent, String child) {
    }

    /** Plan and initial state ({@code null} for {@code DROP}) per source task key. */
    public record Result(Map<String, Plan> plans, Map<String, String> initialStates) {

        public long count(Plan plan) {
            return plans.values().stream().filter(p -> p == plan).count();
        }

        public boolean created(String key) {
            return plans.get(key) != Plan.DROP;
        }
    }

    private RerunPlanner() {
    }

    /**
     * @param fanOutSources the source task key of every fan-out key of the definition
     */
    public static Result plan(List<SourceRow> rows, List<Edge> edges, String fromKey,
            Map<String, String> fanOutSources) {
        Map<String, List<String>> children = new HashMap<>();
        Map<String, List<String>> parents = new HashMap<>();
        for (Edge e : edges) {
            children.computeIfAbsent(e.parent(), k -> new java.util.ArrayList<>()).add(e.child());
            parents.computeIfAbsent(e.child(), k -> new java.util.ArrayList<>()).add(e.parent());
        }
        Set<String> d = new HashSet<>();
        Deque<String> todo = new ArrayDeque<>(List.of(fromKey));
        while (!todo.isEmpty()) {
            String key = todo.pop();
            if (d.add(key)) {
                todo.addAll(children.getOrDefault(key, List.of()));
            }
        }
        Map<String, Plan> plans = new LinkedHashMap<>();
        for (SourceRow row : rows) {
            Plan plan;
            if (row.fanOutKey() != null && d.contains(fanOutSources.get(row.fanOutKey()))) {
                plan = Plan.DROP;
            } else if (d.contains(row.key())) {
                plan = Plan.RERUN;
            } else if ("SUCCEEDED".equals(row.state())) {
                plan = Plan.COPY;
            } else {
                plan = Plan.RUN;
            }
            plans.put(row.key(), plan);
        }
        Map<String, String> initial = new LinkedHashMap<>();
        for (SourceRow row : rows) {
            Plan plan = plans.get(row.key());
            String state = switch (plan) {
                case DROP -> null;
                case COPY -> "SUCCEEDED";
                default -> parents.getOrDefault(row.key(), List.of()).stream()
                        .filter(p -> plans.containsKey(p) && plans.get(p) != Plan.DROP)
                        .allMatch(p -> plans.get(p) == Plan.COPY) ? "READY" : "PENDING";
            };
            initial.put(row.key(), state);
        }
        return new Result(plans, initial);
    }
}
