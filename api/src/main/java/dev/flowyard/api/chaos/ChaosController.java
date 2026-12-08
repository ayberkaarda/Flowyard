package dev.flowyard.api.chaos;

import dev.flowyard.api.chaos.ChaosRepository.ChaosEvent;
import dev.flowyard.api.web.ProblemHandler;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Chaos actions (docs/chaos.md). Like every route they need the operator token ({@code ApiTokenFilter}); when chaos
 * is disabled {@link ChaosConfig}'s filter answers every {@code /chaos/**} request with {@code 404} before it gets
 * here, and {@code GET /chaos} says {@code enabled: false}.
 */
@RestController
class ChaosController {

    private final ChaosService service;

    ChaosController(ChaosService service) {
        this.service = service;
    }

    @GetMapping("/chaos")
    ChaosService.Status status() {
        return service.status();
    }

    @PostMapping("/chaos/workers/{workerId}/kill")
    ResponseEntity<ChaosEvent> kill(@PathVariable String workerId,
            @RequestParam(required = false) String incarnation) {
        return ResponseEntity.accepted().body(service.killWorker(workerId, incarnation));
    }

    @PostMapping("/chaos/database/stall")
    ResponseEntity<ChaosEvent> stall(@RequestParam(defaultValue = "5") int seconds) {
        return ResponseEntity.accepted().body(service.stallDatabase(seconds));
    }

    @ExceptionHandler(ChaosService.RateLimitedException.class)
    ResponseEntity<ProblemDetail> rateLimited(ChaosService.RateLimitedException ex) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.TOO_MANY_REQUESTS, ex.getMessage());
        problem.setType(ProblemHandler.TOO_MANY_REQUESTS);
        problem.setTitle("Too many requests");
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header(HttpHeaders.RETRY_AFTER, Long.toString(ex.retryAfterSeconds()))
                .body(problem);
    }
}
