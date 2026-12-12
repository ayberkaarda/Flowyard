package dev.flowyard.worker;

import java.net.InetAddress;
import java.net.UnknownHostException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** Stable identity of this worker process, written to every lease it takes. */
@Component
public class WorkerIdentity {

    private static final Logger log = LoggerFactory.getLogger(WorkerIdentity.class);

    private final String id;

    public WorkerIdentity(WorkerProperties properties) {
        this.id = resolve(properties.id(), hostName(), ProcessHandle.current().pid());
    }

    static String resolve(String configured, String host, long pid) {
        String id = configured != null && !configured.isBlank() ? configured.strip() : host + "-" + pid;
        if (id.indexOf(':') >= 0) {
            // Ids with ':' belong to remote workers of the worker API (<credential>:<instance>, ADR 0012).
            throw new IllegalArgumentException("worker id '" + id + "' must not contain ':' (FLOWYARD_WORKER_ID); "
                    + "ids with ':' are reserved for workers of the worker API");
        }
        return id;
    }

    private static String hostName() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException e) {
            return "unknown-host";
        }
    }

    public String id() {
        return id;
    }

    @EventListener(ApplicationReadyEvent.class)
    void announce() {
        log.info("Worker started with id {}", id);
    }
}
