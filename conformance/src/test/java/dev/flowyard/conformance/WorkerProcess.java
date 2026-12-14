package dev.flowyard.conformance;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * A worker under test, as a process (ADR 0012): the Go binary or the Java worker's boot jar, with the stack's lease
 * settings. Can receive SIGTERM ({@link #stop}), SIGKILL ({@link #kill}) and SIGSTOP/SIGCONT ({@link #pause},
 * {@link #resume}, Unix only).
 */
final class WorkerProcess implements AutoCloseable {

    enum Kind { GO, JAVA }

    final Kind kind;
    final String id;
    private final Process process;
    private final Path log;

    private WorkerProcess(Kind kind, String id, Process process, Path log) {
        this.kind = kind;
        this.id = id;
        this.process = process;
        this.log = log;
    }

    /** A Go worker; {@code apiUrl} may point at a proxy. */
    static WorkerProcess go(Stack stack, String instance, String apiUrl, Duration grace) throws IOException {
        Path log = Files.createTempFile("conformance-" + instance + "-", ".log");
        ProcessBuilder builder = new ProcessBuilder(System.getProperty("flowyard.go-worker"))
                .redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().putAll(Map.of(
                "FLOWYARD_WORKER_API_URL", apiUrl,
                "FLOWYARD_WORKER_CREDENTIAL", Stack.WORKER_TOKEN,
                "FLOWYARD_WORKER_ID", instance,
                "FLOWYARD_WORKER_CONCURRENCY", "4",
                "FLOWYARD_WORKER_SHUTDOWN_GRACE", grace.toMillis() + "ms",
                "FLOWYARD_MANAGEMENT_PORT", "-1",
                "FLOWYARD_WORKER_RANDOM_SEED", "1"));
        return new WorkerProcess(Kind.GO, "conformance:" + instance, builder.start(), log);
    }

    /** A Java worker connected to the database, with the stack's lease and heartbeat. */
    static WorkerProcess java(Stack stack, String id, Duration grace) throws IOException {
        Path log = Files.createTempFile("conformance-" + id + "-", ".log");
        ProcessBuilder builder = new ProcessBuilder(Stack.java(), "-jar", System.getProperty("flowyard.worker-jar"))
                .redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().putAll(Map.of(
                "FLOWYARD_DB_URL", stack.postgres.getJdbcUrl(),
                "FLOWYARD_DB_USER", stack.postgres.getUsername(),
                "FLOWYARD_DB_PASSWORD", stack.postgres.getPassword(),
                "FLOWYARD_WORKER_ID", id,
                "FLOWYARD_WORKER_CONCURRENCY", "4",
                "FLOWYARD_WORKER_LEASE_DURATION", Stack.millis(stack.timings.lease()),
                "FLOWYARD_WORKER_HEARTBEAT_INTERVAL", Stack.millis(stack.timings.heartbeat()),
                "FLOWYARD_WORKER_SHUTDOWN_GRACE", Stack.millis(grace),
                "FLOWYARD_MANAGEMENT_PORT", "-1",
                "PORT", "0"));
        builder.environment().put("FLOWYARD_WORKER_POLL_INTERVAL", "50ms");
        builder.environment().put("FLOWYARD_WORKER_MAX_POLL_INTERVAL", "200ms");
        builder.environment().put("FLOWYARD_WORKER_REPORT_INTERVAL", "1s");
        return new WorkerProcess(Kind.JAVA, id, builder.start(), log);
    }

    /** Waits until the worker is ready: a Go session registered, or the Java worker's claim loop started. */
    WorkerProcess awaitReady(Duration timeout) throws Exception {
        String marker = kind == Kind.GO ? "\"msg\":\"registered\"" : "Claim loop started";
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (output().contains(marker)) {
                return this;
            }
            if (!process.isAlive()) {
                throw new IllegalStateException(id + " exited:\n" + output());
            }
            Thread.sleep(100);
        }
        throw new IllegalStateException(id + " did not become ready:\n" + output());
    }

    String output() throws IOException {
        return Files.readString(log);
    }

    boolean alive() {
        return process.isAlive();
    }

    long pid() {
        return process.pid();
    }

    /** SIGTERM on Unix: a graceful stop (on Windows the process is terminated at once). */
    void stop() {
        process.destroy();
    }

    /** SIGKILL. */
    void kill() throws InterruptedException {
        process.destroyForcibly();
        process.waitFor(10, TimeUnit.SECONDS);
    }

    void pause() throws Exception {
        signal("STOP");
    }

    void resume() throws Exception {
        signal("CONT");
    }

    static boolean signalsSupported() {
        return !System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("windows");
    }

    private void signal(String name) throws Exception {
        Process p = new ProcessBuilder(List.of("kill", "-" + name, Long.toString(process.pid()))).start();
        if (p.waitFor() != 0) {
            throw new IllegalStateException("kill -" + name + " failed");
        }
    }

    boolean awaitExit(Duration timeout) throws InterruptedException {
        return process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
    }

    @Override
    public void close() throws InterruptedException {
        if (process.isAlive()) {
            process.destroyForcibly();
            process.waitFor(10, TimeUnit.SECONDS);
        }
    }
}
