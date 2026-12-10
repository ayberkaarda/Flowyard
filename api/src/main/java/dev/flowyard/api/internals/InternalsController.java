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

    /** {@code policy}: {@code fifo} (default, the plain claim) or {@code fair} (ADR 0010). */
    @GetMapping("/internals/claim-plan")
    ClaimPlanService.ClaimPlan claimPlan(
            @org.springframework.web.bind.annotation.RequestParam(defaultValue = "fifo") String policy) {
        if (!policy.equals("fifo") && !policy.equals("fair")) {
            throw new dev.flowyard.api.web.BadRequestException("policy must be fifo or fair");
        }
        return claimPlan.capture(policy);
    }
}
