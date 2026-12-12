package dev.flowyard.api.workerapi;

import jakarta.servlet.ServletRequest;
import org.apache.catalina.connector.Connector;

/**
 * Which port is the worker connector's (ADR 0012). A request belongs to the worker API exactly when it arrived on
 * that connector; with port 0 (tests) the bound port is read from the connector once it has started.
 */
public final class WorkerPort {

    /** Request attribute set to {@code TRUE} on requests that arrived on the worker port. */
    public static final String WORKER_REQUEST = WorkerPort.class.getName() + ".workerRequest";

    private final Connector connector;

    public WorkerPort(Connector connector) {
        this.connector = connector;
    }

    public Connector connector() {
        return connector;
    }

    /** The bound port, or -1 before the connector has started. */
    public int port() {
        int local = connector.getLocalPort();
        return local > 0 ? local : connector.getPort() > 0 ? connector.getPort() : -1;
    }

    public boolean isWorkerRequest(ServletRequest request) {
        int port = port();
        return port > 0 && request.getLocalPort() == port;
    }

    /** Whether an earlier filter marked the request as one of the worker port. */
    public static boolean marked(ServletRequest request) {
        return Boolean.TRUE.equals(request.getAttribute(WORKER_REQUEST));
    }
}
