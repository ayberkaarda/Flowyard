package dev.flowyard.api.leader;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** {@code GET /cluster}: the control-plane replicas, the leader and the last term (ADR 0007). Operator token. */
@RestController
class ClusterController {

    private final ClusterService service;

    ClusterController(ClusterService service) {
        this.service = service;
    }

    @GetMapping("/cluster")
    ClusterService.Cluster cluster() {
        return service.read();
    }
}
