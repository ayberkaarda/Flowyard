package dev.flowyard.api.history;

import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** {@code GET /runs/{id}/history} and {@code GET /runs/{id}/history/snapshot} (ADR 0009). */
@RestController
class HistoryController {

    private final HistoryService history;

    HistoryController(HistoryService history) {
        this.history = history;
    }

    @GetMapping("/runs/{id}/history")
    HistoryService.Page page(@PathVariable UUID id, @RequestParam(defaultValue = "0") long afterSeq,
            @RequestParam(defaultValue = "500") int limit) {
        return history.page(id, afterSeq, limit);
    }

    @GetMapping("/runs/{id}/history/snapshot")
    HistoryService.Snapshot snapshot(@PathVariable UUID id, @RequestParam long tx) {
        return history.snapshot(id, tx);
    }
}
