package dev.flowyard.api.workflow;

import dev.flowyard.api.web.InvalidWorkflowException;
import dev.flowyard.api.web.JsonSupport;
import dev.flowyard.api.web.NotFoundException;
import dev.flowyard.api.web.NulCharacters;
import dev.flowyard.api.workflow.WorkflowRepository.StoredWorkflow;
import dev.flowyard.api.workflow.WorkflowRepository.VersionInfo;
import dev.flowyard.api.workflow.WorkflowRepository.WorkflowSummary;
import dev.flowyard.common.workflow.TaskDefinition;
import dev.flowyard.common.workflow.Violation;
import dev.flowyard.common.workflow.WorkflowDefinition;
import dev.flowyard.common.workflow.WorkflowValidator;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/** Validates and versions workflow definitions. */
@Service
public class WorkflowService {

    /** Outcome of a registration: the stored version and whether it was newly created. */
    public record Registration(StoredWorkflow workflow, boolean created) {
    }

    static final int REGISTER_ATTEMPTS = 3;

    private final WorkflowValidator validator;
    private final WorkflowRepository workflows;
    private final JsonSupport json;
    private final LimitsProperties limits;
    private final TransactionTemplate registerTx;

    public WorkflowService(WorkflowValidator validator, WorkflowRepository workflows, JsonSupport json,
            LimitsProperties limits, PlatformTransactionManager transactions) {
        this.validator = validator;
        this.workflows = workflows;
        this.json = json;
        this.limits = limits;
        this.registerTx = new TransactionTemplate(transactions);
        // The advisory lock makes version allocation safe under READ COMMITTED; the retry below covers
        // stricter isolation levels, where the snapshot may predate the lock.
        this.registerTx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    /**
     * Stores the definition as the next version of its name. Re-posting a definition identical to the latest
     * version returns that version instead of creating a new one.
     */
    public Registration register(WorkflowDefinition definition) {
        List<Violation> violations = new ArrayList<>(validator.validate(definition));
        if (definition != null && definition.tasks() != null) {
            checkInputSizes(definition.tasks(), violations);
        }
        if (definition != null) {
            for (String path : NulCharacters.find(json.tree(json.write(definition)), "")) {
                violations.add(new Violation(Violation.Code.INVALID_CHARACTER, path,
                        "contains the character U+0000, which cannot be stored"));
            }
        }
        if (!violations.isEmpty()) {
            throw new InvalidWorkflowException(violations);
        }
        String body = json.write(definition.normalized(limits.maxFanOutItems()));
        for (int attempt = 1; ; attempt++) {
            try {
                return registerTx.execute(status -> store(definition.name(), body));
            } catch (DuplicateKeyException e) {
                if (attempt >= REGISTER_ATTEMPTS) {
                    throw e;
                }
            }
        }
    }

    private Registration store(String name, String body) {
        workflows.lockName(name);
        Optional<StoredWorkflow> latest = workflows.findLatest(name);
        if (latest.isPresent() && workflows.sameDefinition(latest.get().id(), body)) {
            return new Registration(latest.get(), false);
        }
        int version = latest.map(w -> w.version() + 1).orElse(1);
        return new Registration(workflows.insert(name, version, body), true);
    }

    private void checkInputSizes(List<TaskDefinition> tasks, List<Violation> violations) {
        for (int i = 0; i < tasks.size(); i++) {
            TaskDefinition task = tasks.get(i);
            if (task == null || task.input() == null) {
                continue;
            }
            int size = json.write(task.input()).getBytes(StandardCharsets.UTF_8).length;
            if (size > limits.maxInputBytes()) {
                violations.add(new Violation(Violation.Code.LIMIT_EXCEEDED, "tasks[" + i + "].input",
                        "input is " + size + " bytes; the limit is " + limits.maxInputBytes()));
            }
        }
    }

    @Transactional(readOnly = true)
    public List<WorkflowSummary> list() {
        return workflows.listSummaries();
    }

    @Transactional(readOnly = true)
    public StoredWorkflow get(String name, Integer version) {
        Optional<StoredWorkflow> found = version == null ? workflows.findLatest(name) : workflows.find(name, version);
        return found.orElseThrow(() -> new NotFoundException(version == null
                ? "workflow '" + name + "' not found"
                : "workflow '" + name + "' has no version " + version));
    }

    @Transactional(readOnly = true)
    public List<VersionInfo> versions(String name) {
        return workflows.listVersions(name);
    }

    /** Reads a stored definition, ignoring fields this version does not know. */
    public WorkflowDefinition parse(StoredWorkflow stored) {
        return json.readStored(stored.definition(), WorkflowDefinition.class);
    }
}
