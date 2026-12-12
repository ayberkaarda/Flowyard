package dev.flowyard.api.scheduling;

import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Scheduling overview, sample series and tenant weights (ADR 0010, "API"). Operator token, like every route. */
@RestController
class SchedulingController {

    record WeightRequest(Integer weight, String description) {
    }

    private final SchedulingService service;

    SchedulingController(SchedulingService service) {
        this.service = service;
    }

    @GetMapping("/scheduling")
    SchedulingService.Overview overview(@RequestParam(required = false) String tenant) {
        return service.overview(tenant);
    }

    @GetMapping("/scheduling/samples")
    SchedulingService.Series samples(@RequestParam(defaultValue = "60") int minutes) {
        return service.series(minutes);
    }

    @GetMapping("/scheduling/tenants")
    Map<String, List<SchedulingService.TenantWeight>> tenants() {
        return Map.of("items", service.tenants());
    }

    @PutMapping("/scheduling/tenants/{tenant}")
    SchedulingService.TenantWeight put(@PathVariable String tenant, @RequestBody WeightRequest request) {
        return service.put(tenant, request == null ? null : request.weight(),
                request == null ? null : request.description());
    }

    @DeleteMapping("/scheduling/tenants/{tenant}")
    ResponseEntity<Void> delete(@PathVariable String tenant) {
        service.delete(tenant);
        return ResponseEntity.noContent().build();
    }
}
