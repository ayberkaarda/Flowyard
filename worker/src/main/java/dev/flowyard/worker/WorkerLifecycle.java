package dev.flowyard.worker;

import dev.flowyard.worker.exec.ClaimLoop;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * Starts the claim loop once the context is ready and stops it first on shutdown, while the data source is still
 * open, so in-flight tasks can finish and record their results.
 */
@Component
class WorkerLifecycle implements SmartLifecycle {

    private final ClaimLoop loop;
    private final WorkerProperties properties;
    private volatile boolean running;

    WorkerLifecycle(ClaimLoop loop, WorkerProperties properties) {
        this.loop = loop;
        this.properties = properties;
    }

    @Override
    public void start() {
        if (properties.enabled()) {
            loop.start();
        }
        running = true;
    }

    @Override
    public void stop() {
        if (properties.enabled()) {
            loop.stop();
        }
        running = false;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /** Stop before the web server's graceful shutdown phase and long before beans are destroyed. */
    @Override
    public int getPhase() {
        return Integer.MAX_VALUE - 1;
    }
}
