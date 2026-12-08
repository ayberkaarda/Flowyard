package dev.flowyard.common.telemetry;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.function.Supplier;
import org.springframework.context.SmartLifecycle;

/**
 * Runs the {@link MetricsServer} with the application: bound when the context starts, closed after everything
 * else has stopped (so the drain of a worker on shutdown can still be scraped). A negative port disables it.
 */
public final class ManagementPort implements SmartLifecycle {

    private static final System.Logger log = System.getLogger(ManagementPort.class.getName());

    private final int port;
    private final Supplier<String> scrape;
    private volatile MetricsServer server;

    public ManagementPort(int port, Supplier<String> scrape) {
        this.port = port;
        this.scrape = scrape;
    }

    @Override
    public synchronized void start() {
        if (port < 0 || server != null) {
            return;
        }
        try {
            server = new MetricsServer(port, scrape);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot bind the management port " + port, e);
        }
        server.start();
        log.log(System.Logger.Level.INFO, "Prometheus metrics on management port " + server.port() + " at "
                + MetricsServer.PATH);
    }

    @Override
    public synchronized void stop() {
        if (server != null) {
            server.stop();
            server = null;
        }
    }

    @Override
    public boolean isRunning() {
        return server != null;
    }

    /** Starts early and stops late. */
    @Override
    public int getPhase() {
        return Integer.MIN_VALUE + 1000;
    }

    /** The bound port, or -1 when not running. */
    public int port() {
        MetricsServer current = server;
        return current == null ? -1 : current.port();
    }
}
