package dev.flowyard.api.leader;

import dev.flowyard.api.leader.LeaderListener.LossReason;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * {@code flowyard.leader.enabled=false}: no election and no connection, a constant term (epoch 0, always current)
 * from start to stop. The behaviour before ADR 0007, for deployments that cannot hold a session (a transaction-mode
 * pooler); never for more than one replica.
 */
public class StaticLeadership implements Leadership, SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(StaticLeadership.class);

    private final String instanceId;
    private final List<LeaderListener> listeners;
    private volatile Term term;

    public StaticLeadership(String instanceId, List<LeaderListener> listeners) {
        this.instanceId = instanceId;
        this.listeners = List.copyOf(listeners);
    }

    @Override
    public Term term() {
        return term;
    }

    @Override
    public String instanceId() {
        return instanceId;
    }

    @Override
    public synchronized void start() {
        if (term != null) {
            return;
        }
        log.warn("Leader election is disabled (flowyard.leader.enabled=false): this replica always acts as the "
                + "leader. Never run more than one replica like this.");
        term = Term.constant(instanceId);
        listeners.forEach(listener -> listener.onAcquired(term));
    }

    @Override
    public synchronized void stop() {
        Term ended = term;
        if (ended == null) {
            return;
        }
        term = null;
        ended.end();
        listeners.forEach(listener -> listener.onLost(ended, LossReason.SHUTDOWN));
    }

    @Override
    public boolean isRunning() {
        return term != null;
    }
}
