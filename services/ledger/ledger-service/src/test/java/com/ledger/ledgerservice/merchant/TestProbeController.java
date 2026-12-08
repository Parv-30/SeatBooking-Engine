package com.ledger.ledgerservice.merchant;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** Test only: stands in for a provider endpoint behind the API key filter. */
@RestController
@ConditionalOnProperty(name = "ledger.merchant.enabled", havingValue = "true")
class TestProbeController {

    @GetMapping("/v1/test-probe")
    Map<String, String> probe(@RequestAttribute("merchant") MerchantContext merchant) {
        return Map.of("merchantId", merchant.merchantId());
    }

    /** Two variables, so dot segments here can normalize to a path outside /v1. */
    @GetMapping("/v1/test-probe/{a}/{b}")
    Map<String, String> twoVariables() {
        return Map.of("reached", "two-variables");
    }

    @GetMapping("/v1/test-probe/error")
    Map<String, String> error() {
        throw new ProviderError(409, "SOME_CODE").with("paymentId", "p-1");
    }
}
