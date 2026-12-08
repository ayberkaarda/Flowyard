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
        if (configured != null && !configured.isBlank()) {
            return configured.strip();
        }
        return host + "-" + pid;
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
