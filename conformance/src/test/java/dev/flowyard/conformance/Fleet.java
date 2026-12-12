package dev.flowyard.conformance;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Function;

/**
 * A fleet of workers for one scenario (ADR 0012): Go only (two Go workers), mixed (one Java and one Go worker) or
 * Java only (two Java workers, nightly). Started once and awaited before the scenario begins.
 */
final class Fleet implements AutoCloseable {

    enum Kind { GO, MIXED, JAVA }

    final Kind kind;
    final List<WorkerProcess> workers = new ArrayList<>();

    private Fleet(Kind kind) {
        this.kind = kind;
    }

    /** The fleets of {@code -Dflowyard.fleets} (default go,mixed). */
    static List<Kind> selected() {
        return Arrays.stream(System.getProperty("flowyard.fleets", "go,mixed").split(","))
                .map(s -> Kind.valueOf(s.strip().toUpperCase(java.util.Locale.ROOT))).toList();
    }

    /** Starts a fleet; {@code goUrl} gives each Go worker's API URL (a proxy, or the worker port). */
    static Fleet start(Kind kind, Stack stack, Duration grace, Function<Integer, String> goUrl) throws Exception {
        Fleet fleet = new Fleet(kind);
        try {
            switch (kind) {
                case GO -> {
                    fleet.workers.add(WorkerProcess.go(stack, "go-1", goUrl.apply(0), grace));
                    fleet.workers.add(WorkerProcess.go(stack, "go-2", goUrl.apply(1), grace));
                }
                case MIXED -> {
                    fleet.workers.add(WorkerProcess.java(stack, "java-1", grace));
                    fleet.workers.add(WorkerProcess.go(stack, "go-1", goUrl.apply(0), grace));
                }
                case JAVA -> {
                    fleet.workers.add(WorkerProcess.java(stack, "java-1", grace));
                    fleet.workers.add(WorkerProcess.java(stack, "java-2", grace));
                }
            }
            for (WorkerProcess worker : fleet.workers) {
                worker.awaitReady(Duration.ofSeconds(90));
            }
            return fleet;
        } catch (Exception e) {
            fleet.close();
            throw e;
        }
    }

    static Fleet start(Kind kind, Stack stack, Duration grace) throws Exception {
        return start(kind, stack, grace, i -> "http://127.0.0.1:" + stack.workerPort);
    }

    /** The worker whose id is {@code workerId}. */
    WorkerProcess byId(String workerId) {
        return workers.stream().filter(w -> w.id.equals(workerId)).findFirst()
                .orElseThrow(() -> new AssertionError("no worker " + workerId + " in the fleet"));
    }

    String logs() {
        StringBuilder out = new StringBuilder();
        for (WorkerProcess worker : workers) {
            try {
                out.append("---- ").append(worker.id).append('\n').append(worker.output()).append('\n');
            } catch (Exception e) {
                out.append("---- ").append(worker.id).append(": ").append(e).append('\n');
            }
        }
        return out.toString();
    }

    @Override
    public void close() throws InterruptedException {
        for (WorkerProcess worker : workers) {
            worker.close();
        }
    }
}
