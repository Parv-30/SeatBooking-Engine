package com.ledger.gatewaysimulator.card;

import com.ledger.gatewaysimulator.domain.SupportedCurrencies;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.UUID;

/**
 * The card network as ledger-service sees it: internal connector only, behind the service key (see
 * {@link ConnectorGuardFilter}). An answer here is definitive; a timeout or a 5xx is not, and the
 * caller sends the same key again or resolves it. {@code X-Sim-Scenario} is read only when enabled
 * (see {@link ScenarioResolver}).
 */
@RestController
@RequestMapping("/v1/charges")
@ConditionalOnProperty(name = "sim.card.enabled", havingValue = "true", matchIfMissing = true)
class ChargeController {

    private static final String KEY = "Idempotency-Key";
    private static final String SCENARIO = "X-Sim-Scenario";

    record AuthorizeRequest(String token, Long amountMinor, String currency, Instant captureBy) {
        /** A token pays for something: keep it out of framework debug logs. */
        @Override
        public String toString() {
            return "AuthorizeRequest[redacted]";
        }
    }

    record RefundRequest(Long amountMinor) {
    }

    private final ChargeService charges;

    ChargeController(ChargeService charges) {
        this.charges = charges;
    }

    @PostMapping
    ResponseEntity<String> authorize(@RequestHeader(name = KEY, required = false) String key,
                                     @RequestHeader(name = SCENARIO, required = false) String scenario,
                                     @RequestBody AuthorizeRequest request) {
        OperationKey operation = OperationKey.parse(key, "authorize");
        if (request.token() == null || request.token().isBlank() || !positive(request.amountMinor())
                || !SupportedCurrencies.isSupported(request.currency()) || request.captureBy() == null) {
            throw invalidRequest();
        }
        return answer(charges.authorize(operation, request.token(), request.amountMinor(), request.currency(),
                request.captureBy(), scenario));
    }

    @PostMapping("/{chargeId}/capture")
    ResponseEntity<String> capture(@PathVariable("chargeId") UUID chargeId,
                                   @RequestHeader(name = KEY, required = false) String key,
                                   @RequestHeader(name = SCENARIO, required = false) String scenario) {
        return answer(charges.capture(chargeId, OperationKey.parse(key, "capture"), scenario));
    }

    @PostMapping("/{chargeId}/void")
    ResponseEntity<String> voidCharge(@PathVariable("chargeId") UUID chargeId,
                                      @RequestHeader(name = KEY, required = false) String key,
                                      @RequestHeader(name = SCENARIO, required = false) String scenario) {
        return answer(charges.voidCharge(chargeId, OperationKey.parse(key, "void"), scenario));
    }

    @PostMapping("/{chargeId}/refunds")
    ResponseEntity<String> refund(@PathVariable("chargeId") UUID chargeId,
                                  @RequestHeader(name = KEY, required = false) String key,
                                  @RequestHeader(name = SCENARIO, required = false) String scenario,
                                  @RequestBody RefundRequest request) {
        OperationKey operation = OperationKey.parse(key, "refund", "void-refund");
        if (!positive(request.amountMinor())) {
            throw invalidRequest();
        }
        return answer(charges.refund(chargeId, operation, request.amountMinor(), scenario));
    }

    private static boolean positive(Long amountMinor) {
        return amountMinor != null && amountMinor > 0;
    }

    private static CardApiException invalidRequest() {
        return new CardApiException(422, "INVALID_REQUEST", "A field is missing or invalid");
    }

    private static ResponseEntity<String> answer(OperationStore.Result result) {
        return ResponseEntity.status(result.httpStatus())
                .contentType(MediaType.APPLICATION_JSON)
                .body(result.response());
    }
}
