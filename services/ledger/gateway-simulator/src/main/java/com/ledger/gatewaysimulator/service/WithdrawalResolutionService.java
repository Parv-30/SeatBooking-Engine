package com.ledger.gatewaysimulator.service;

import com.ledger.gatewaysimulator.api.error.InvalidWithdrawalOutcomeException;
import com.ledger.gatewaysimulator.api.error.WithdrawalNotYetSubmittedException;
import com.ledger.gatewaysimulator.api.error.WithdrawalStateConflictException;
import com.ledger.gatewaysimulator.domain.ExternalWithdrawal;
import com.ledger.gatewaysimulator.domain.WithdrawalOutcome;
import com.ledger.gatewaysimulator.domain.WithdrawalStatus;
import com.ledger.gatewaysimulator.repository.ExternalWithdrawalRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

/**
 * Resolves a pending outbound withdrawal to its terminal outcome: {@code CONFIRMED} (no further
 * action) or {@code FAILED} (compensated by a reversal, see {@link WithdrawalReversalService}).
 *
 * <p>State machine (C7, M22). The row is read under a PESSIMISTIC_WRITE lock, so a confirm can
 * never interleave with the timeout sweep or another confirm:
 * <ul>
 *   <li>SUBMITTED + CONFIRMED -> CONFIRMED.</li>
 *   <li>SUBMITTED + FAILED -> FAILED, then reversal.</li>
 *   <li>CONFIRMED + CONFIRMED -> idempotent no-op.</li>
 *   <li>FAILED / TIMED_OUT / REVERSED + FAILED -> idempotent no-op (the refund is already done or in
 *       progress; a still-pending reversal is re-attempted).</li>
 *   <li>Anything else (e.g. REVERSED + CONFIRMED, CONFIRMED + FAILED) -> 409; nothing changes.</li>
 * </ul>
 */
@Service
public class WithdrawalResolutionService {

    private final ExternalWithdrawalRepository withdrawalRepository;
    private final WithdrawalReversalService reversalService;
    private final TransactionTemplate transactionTemplate;

    public WithdrawalResolutionService(ExternalWithdrawalRepository withdrawalRepository,
                                        WithdrawalReversalService reversalService,
                                        PlatformTransactionManager transactionManager) {
        this.withdrawalRepository = withdrawalRepository;
        this.reversalService = reversalService;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    /** Parses {@code outcome} strictly; null or unknown values throw (-> 400). */
    public ExternalWithdrawal confirm(UUID withdrawalId, String outcome) {
        WithdrawalOutcome parsed = WithdrawalOutcome.parse(outcome)
                .orElseThrow(() -> new InvalidWithdrawalOutcomeException(outcome));
        return confirm(withdrawalId, parsed);
    }

    /**
     * A withdrawal row is created asynchronously when the RabbitMQ event is consumed, so a confirm
     * can race ahead of it; a missing row is therefore retryable (409 via
     * {@link WithdrawalNotYetSubmittedException}), not "not found".
     *
     * <p>The state change commits before any ledger call. If the reversal then fails, the row is
     * durably FAILED with no reversal, this call throws (503 / 502), and both a repeated
     * {@code FAILED} confirm and the timeout sweep retry the reversal.
     */
    public ExternalWithdrawal confirm(UUID withdrawalId, WithdrawalOutcome outcome) {
        if (outcome == null) {
            throw new InvalidWithdrawalOutcomeException(null);
        }
        ExternalWithdrawal resolved = transactionTemplate.execute(status -> {
            ExternalWithdrawal withdrawal = withdrawalRepository.findByIdForUpdate(withdrawalId)
                    .orElseThrow(() -> new WithdrawalNotYetSubmittedException(withdrawalId));
            return applyOutcome(withdrawal, outcome);
        });

        if (outcome == WithdrawalOutcome.FAILED && resolved.isAwaitingReversal()) {
            return reversalService.reverseIfPending(withdrawalId);
        }
        return resolved;
    }

    private ExternalWithdrawal applyOutcome(ExternalWithdrawal withdrawal, WithdrawalOutcome outcome) {
        WithdrawalStatus current = withdrawal.getStatus();
        if (current == WithdrawalStatus.SUBMITTED) {
            if (outcome == WithdrawalOutcome.CONFIRMED) {
                withdrawal.markConfirmed();
            } else {
                withdrawal.markFailed();
            }
            return withdrawalRepository.save(withdrawal);
        }

        boolean sameOutcome = switch (outcome) {
            case CONFIRMED -> current == WithdrawalStatus.CONFIRMED;
            case FAILED -> current == WithdrawalStatus.FAILED
                    || current == WithdrawalStatus.TIMED_OUT
                    || current == WithdrawalStatus.REVERSED;
        };
        if (!sameOutcome) {
            throw new WithdrawalStateConflictException(withdrawal.getId(), current, outcome);
        }
        return withdrawal; // idempotent replay of an already-applied outcome
    }
}
