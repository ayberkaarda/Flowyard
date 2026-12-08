package dev.flowyard.api.chaos;

import dev.flowyard.api.chaos.ChaosRepository.ChaosEvent;
import dev.flowyard.api.chaos.ChaosRepository.LiveWorker;
import dev.flowyard.api.security.SecurityProperties;
import dev.flowyard.api.web.BadRequestException;
import dev.flowyard.api.web.ConflictException;
import dev.flowyard.api.web.NotFoundException;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Chaos actions (docs/chaos.md): kill a worker, stall the database. Only when {@code flowyard.chaos.enabled} is set
 * and the operator token is enforced; at most one accepted action per {@code min-interval}; only fixed targets (a
 * live worker by id, the task table), never SQL or anything else a client could choose.
 */
@Service
public class ChaosService {

    static final int MAX_WORKER_ID_LENGTH = 200;
    static final int EVENT_HISTORY = 50;

    private static final Logger log = LoggerFactory.getLogger(ChaosService.class);

    /**
     * {@code stallInProgress} is true from an accepted stall until its lock is released; meanwhile {@code workers}
     * come without {@code busySlots} (the task table is locked).
     */
    record Status(boolean enabled, boolean stallInProgress, long minIntervalMillis, int maxStallSeconds,
            List<LiveWorker> workers, List<ChaosEvent> events) {
    }

    /** Another action was accepted less than {@code min-interval} ago. */
    static final class RateLimitedException extends RuntimeException {
        private final long retryAfterSeconds;

        RateLimitedException(long retryAfterSeconds, long intervalMillis) {
            super("only one chaos action per " + intervalMillis + " ms is accepted; retry in " + retryAfterSeconds
                    + " s");
            this.retryAfterSeconds = retryAfterSeconds;
        }

        long retryAfterSeconds() {
            return retryAfterSeconds;
        }
    }

    private final ChaosProperties properties;
    private final ChaosRepository repository;
    private final DatabaseStaller staller;
    private final boolean enabled;
    private final long minIntervalNanos;
    private long lastActionNanos;
    private boolean anyAction;

    ChaosService(ChaosProperties properties, SecurityProperties security, ChaosRepository repository,
            DatabaseStaller staller) {
        this.properties = properties;
        this.repository = repository;
        this.staller = staller;
        this.minIntervalNanos = properties.minInterval().toNanos();
        if (properties.enabled() && !security.enforced()) {
            log.warn("flowyard.chaos.enabled=true is ignored: chaos actions need the operator token, and this API "
                    + "runs without authentication (allow-anonymous)");
            this.enabled = false;
        } else {
            this.enabled = properties.enabled();
            if (enabled) {
                log.warn("Chaos actions are ENABLED (FLOWYARD_CHAOS_ENABLED): the operator token can kill workers "
                        + "and stall the database. Never enable this in production.");
            }
        }
    }

    public boolean enabled() {
        return enabled;
    }

    Status status() {
        long interval = properties.minInterval().toMillis();
        if (!enabled) {
            return new Status(false, false, interval, ChaosProperties.MAX_STALL_SECONDS, List.of(), List.of());
        }
        boolean stalling = staller.inProgress();
        return new Status(true, stalling, interval, ChaosProperties.MAX_STALL_SECONDS,
                repository.liveWorkers(properties.workerLiveness()), repository.recentEvents(EVENT_HISTORY));
    }

    /**
     * Queues a halt for the live incarnation of a worker (or exactly {@code incarnation}, when given); it halts
     * within about one poll interval (500 ms). A worker id whose live incarnation is gone, or is not the one named,
     * is {@code 404}: a kill never carries over to the process that replaces the killed one.
     */
    ChaosEvent killWorker(String workerId, String incarnation) {
        requireEnabled();
        if (workerId == null || workerId.isEmpty() || workerId.length() > MAX_WORKER_ID_LENGTH
                || workerId.chars().anyMatch(c -> c < 0x20 || c == 0x7f)) {
            throw new BadRequestException("workerId must be 1 to " + MAX_WORKER_ID_LENGTH
                    + " characters without control characters");
        }
        UUID requested = incarnation == null ? null : parseIncarnation(incarnation);
        UUID live = repository.liveIncarnation(workerId, properties.workerLiveness())
                .filter(current -> requested == null || current.equals(requested))
                .orElseThrow(ChaosService::noLiveWorker);
        long slot = acquireSlot();
        ChaosEvent event = repository.queueKill(workerId, live, properties.commandTtl(), properties.workerLiveness());
        if (event == null) {
            releaseSlot(slot);
            throw noLiveWorker();
        }
        log.warn("Chaos: worker {} (incarnation {}) told to halt (event {})", workerId, live, event.id());
        return event;
    }

    private static UUID parseIncarnation(String incarnation) {
        try {
            return UUID.fromString(incarnation);
        } catch (IllegalArgumentException e) {
            throw new BadRequestException("incarnation must be a UUID");
        }
    }

    private static NotFoundException noLiveWorker() {
        return new NotFoundException("no live worker with this id and incarnation (workers report every 5 s while "
                + "chaos is enabled on them; a killed one is gone until it reports again)");
    }

    /** Starts a stall of {@code seconds} (1 to {@link ChaosProperties#MAX_STALL_SECONDS}) and returns at once. */
    ChaosEvent stallDatabase(int seconds) {
        requireEnabled();
        if (seconds < 1 || seconds > ChaosProperties.MAX_STALL_SECONDS) {
            throw new BadRequestException("seconds must be between 1 and " + ChaosProperties.MAX_STALL_SECONDS);
        }
        if (!staller.tryBegin()) {
            throw new ConflictException("a database stall is still in progress");
        }
        boolean started = false;
        long slot = 0;
        boolean slotTaken = false;
        try {
            slot = acquireSlot();
            slotTaken = true;
            ChaosEvent event = repository.recordStall(DatabaseStaller.TARGET, seconds);
            staller.start(seconds);
            started = true;
            log.warn("Chaos: database stall of {} s started (event {})", seconds, event.id());
            return event;
        } finally {
            if (!started) {
                staller.abandon();
                if (slotTaken) {
                    releaseSlot(slot);
                }
            }
        }
    }

    private void requireEnabled() {
        if (!enabled) {
            throw new NotFoundException("chaos actions are disabled");
        }
    }

    /**
     * One accepted action per {@code min-interval}. Returns the window's previous start, for {@link #releaseSlot}
     * when the action is refused after all: a refused request does not move the window.
     */
    private synchronized long acquireSlot() {
        long now = System.nanoTime();
        if (anyAction && now - lastActionNanos < minIntervalNanos) {
            long remainingNanos = minIntervalNanos - (now - lastActionNanos);
            throw new RateLimitedException(Math.max(1, (remainingNanos + 999_999_999L) / 1_000_000_000L),
                    properties.minInterval().toMillis());
        }
        long previous = anyAction ? lastActionNanos : Long.MIN_VALUE;
        anyAction = true;
        lastActionNanos = now;
        return previous;
    }

    private synchronized void releaseSlot(long previous) {
        if (previous == Long.MIN_VALUE) {
            anyAction = false;
        } else {
            lastActionNanos = previous;
        }
    }
}
