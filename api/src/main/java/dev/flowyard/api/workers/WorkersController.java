package dev.flowyard.api.workers;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** {@code GET /workers}: the worker processes of both kinds and what they hold (ADR 0012). Operator token. */
@RestController
class WorkersController {

    private final WorkerRegistry registry;

    WorkersController(WorkerRegistry registry) {
        this.registry = registry;
    }

    @GetMapping("/workers")
    WorkerRegistry.Workers workers() {
        return registry.read();
    }
}
