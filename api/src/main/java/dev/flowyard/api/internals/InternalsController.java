package dev.flowyard.api.internals;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Diagnostics of the execution engine (docs/api.md#internals). Operator token required, like every route. */
@RestController
class InternalsController {

    private final ClaimPlanService claimPlan;

    InternalsController(ClaimPlanService claimPlan) {
        this.claimPlan = claimPlan;
    }

    @GetMapping("/internals/claim-plan")
    ClaimPlanService.ClaimPlan claimPlan() {
        return claimPlan.capture();
    }
}
