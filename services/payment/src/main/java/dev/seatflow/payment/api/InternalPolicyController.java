package dev.seatflow.payment.api;

import dev.seatflow.payment.app.PolicyService;
import dev.seatflow.platform.security.AccessRule;
import org.springframework.context.annotation.Bean;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** The active refund policy for Booking's cancellation quote. {@code service} role plus the Booking client only. */
@RestController
@RequestMapping("/internal/v1/refund-policies")
public class InternalPolicyController {

    private final PolicyService policies;

    public InternalPolicyController(PolicyService policies) {
        this.policies = policies;
    }

    @Bean
    static AccessRule policyBookingOnly() {
        return AccessRule.callers(null, "/internal/v1/refund-policies/**", InternalPaymentController.CALLER);
    }

    @GetMapping("/active")
    public PolicyService.Policy active() {
        return policies.active();
    }
}
