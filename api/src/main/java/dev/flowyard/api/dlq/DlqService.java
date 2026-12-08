package dev.flowyard.api.dlq;

import dev.flowyard.api.dlq.DlqRepository.DeadLetterRow;
import dev.flowyard.api.web.ConflictException;
import dev.flowyard.api.web.NotFoundException;
import dev.flowyard.common.execution.DeadLetters;
import dev.flowyard.common.execution.DeadLetters.Requeue;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Lists dead-lettered tasks and requeues them. */
@Service
public class DlqService {

    public record DlqPage(List<DeadLetterRow> items, int page, int size, long total) {
    }

    private final DlqRepository repository;
    private final DeadLetters deadLetters;

    public DlqService(DlqRepository repository, DeadLetters deadLetters) {
        this.repository = repository;
        this.deadLetters = deadLetters;
    }

    @Transactional(readOnly = true)
    public DlqPage list(int page, int size) {
        return new DlqPage(repository.list(size, (long) page * size), page, size, repository.count());
    }

    /** Requeues one dead-lettered task in a single transaction under the run lock. */
    @Transactional
    public Requeue requeue(UUID taskId) {
        Requeue result = deadLetters.requeue(taskId);
        return switch (result.status()) {
            case REQUEUED -> result;
            case NOT_FOUND -> throw new NotFoundException("task " + taskId + " not found");
            case NOT_DEAD_LETTERED -> throw new ConflictException(
                    "task " + taskId + " is not in the dead-letter queue");
            case RUN_CANCELLED -> throw new ConflictException(
                    "run " + result.runId() + " of task " + taskId + " was cancelled; its tasks cannot be requeued");
        };
    }
}
