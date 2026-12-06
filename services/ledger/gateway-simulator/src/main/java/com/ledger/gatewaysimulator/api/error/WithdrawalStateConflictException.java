package com.ledger.gatewaysimulator.api.error;

import com.ledger.gatewaysimulator.domain.WithdrawalOutcome;
import com.ledger.gatewaysimulator.domain.WithdrawalStatus;

import java.util.UUID;

/** A confirm outcome that contradicts the withdrawal's already-terminal state (C7). Maps to 409. */
public class WithdrawalStateConflictException extends RuntimeException {
    public WithdrawalStateConflictException(UUID withdrawalId, WithdrawalStatus current, WithdrawalOutcome requested) {
        super("Withdrawal " + withdrawalId + " is already " + current + "; cannot apply outcome " + requested);
    }
}
