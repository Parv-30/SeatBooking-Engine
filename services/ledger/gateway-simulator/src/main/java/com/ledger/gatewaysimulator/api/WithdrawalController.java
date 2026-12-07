package com.ledger.gatewaysimulator.api;

import com.ledger.gatewaysimulator.api.dto.ConfirmWithdrawalRequest;
import com.ledger.gatewaysimulator.api.dto.WithdrawalResponse;
import com.ledger.gatewaysimulator.api.error.InvalidWithdrawalOutcomeException;
import com.ledger.gatewaysimulator.api.error.WithdrawalNotFoundException;
import com.ledger.gatewaysimulator.api.error.WithdrawalNotYetSubmittedException;
import com.ledger.gatewaysimulator.domain.ExternalWithdrawal;
import com.ledger.gatewaysimulator.domain.WithdrawalOutcome;
import com.ledger.gatewaysimulator.repository.ExternalWithdrawalRepository;
import com.ledger.gatewaysimulator.service.WithdrawalResolutionService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@ConditionalOnProperty(name = "sim.legacy.enabled", havingValue = "true", matchIfMissing = true)
public class WithdrawalController {

    private final WithdrawalResolutionService resolutionService;
    private final ExternalWithdrawalRepository withdrawalRepository;

    public WithdrawalController(WithdrawalResolutionService resolutionService,
                                 ExternalWithdrawalRepository withdrawalRepository) {
        this.resolutionService = resolutionService;
        this.withdrawalRepository = withdrawalRepository;
    }

    @PostMapping("/simulator/withdrawals/{id}/confirm")
    public ResponseEntity<WithdrawalResponse> confirm(@PathVariable("id") UUID id,
                                                        @RequestBody ConfirmWithdrawalRequest request) {
        WithdrawalOutcome outcome = parseOutcome(request);
        ExternalWithdrawal withdrawal = resolutionService.confirm(id, outcome);
        return ResponseEntity.ok(toResponse(withdrawal));
    }

    /**
     * Confirms a withdrawal by its {@code sourceTransactionId} rather than Gateway Simulator's own
     * internal {@code id} -- the internal id is generated inside
     * {@code WithdrawalSubmissionService.submitIfNew()} only after the RabbitMQ-driven consumption of
     * the withdrawal event has happened, so it is not knowable to an external caller immediately
     * after posting the transaction. {@code sourceTransactionId} is returned directly by
     * {@code POST /transactions} and is known right away, making this the only lookup key that
     * lets a caller race a confirmation attempt against that consumption (see chaos scenario 9).
     * Delegates to {@link #confirm(UUID, ConfirmWithdrawalRequest)} once the row is found, so it
     * inherits the exact same 409-on-not-yet-submitted behavior with no duplicated logic.
     *
     * <p>Responses (both confirm endpoints): 200 on a transition or an idempotent repeat of the
     * already-applied outcome; 400 for a missing/unknown outcome; 409 if the row does not exist yet
     * or the outcome contradicts its terminal state (e.g. CONFIRMED after REVERSED); 502/503 if the
     * FAILED path's reversal was rejected by / could not reach Ledger Service (the row is then
     * durably FAILED and the reversal is retried by the sweep or a repeated FAILED confirm).
     */
    @PostMapping("/simulator/withdrawals/by-transaction/{sourceTransactionId}/confirm")
    public ResponseEntity<WithdrawalResponse> confirmByTransactionId(
            @PathVariable("sourceTransactionId") UUID sourceTransactionId,
            @RequestBody ConfirmWithdrawalRequest request) {
        parseOutcome(request); // 400 on a bad outcome before the 409-if-not-yet-submitted lookup
        ExternalWithdrawal withdrawal = withdrawalRepository.findBySourceTransactionId(sourceTransactionId)
                .orElseThrow(() -> new WithdrawalNotYetSubmittedException(sourceTransactionId));
        return confirm(withdrawal.getId(), request);
    }

    @GetMapping("/external-withdrawals/{id}")
    public ResponseEntity<WithdrawalResponse> get(@PathVariable("id") UUID id) {
        ExternalWithdrawal withdrawal = withdrawalRepository.findById(id)
                .orElseThrow(() -> new WithdrawalNotFoundException(id));
        return ResponseEntity.ok(toResponse(withdrawal));
    }

    private static WithdrawalOutcome parseOutcome(ConfirmWithdrawalRequest request) {
        String raw = request == null ? null : request.outcome();
        return WithdrawalOutcome.parse(raw).orElseThrow(() -> new InvalidWithdrawalOutcomeException(raw));
    }

    private WithdrawalResponse toResponse(ExternalWithdrawal withdrawal) {
        return new WithdrawalResponse(withdrawal.getId(), withdrawal.getSourceTransactionId(),
                withdrawal.getAccountRef(), withdrawal.getAmountMinor(), withdrawal.getCurrency(),
                withdrawal.getStatus().name(), withdrawal.getReversalTransactionId());
    }
}
