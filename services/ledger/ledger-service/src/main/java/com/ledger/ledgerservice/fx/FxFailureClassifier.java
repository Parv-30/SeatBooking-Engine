package com.ledger.ledgerservice.fx;

import com.ledger.ledgerservice.service.AccountNotActiveException;
import com.ledger.ledgerservice.service.AccountNotFoundException;
import com.ledger.ledgerservice.service.CurrencyMismatchException;
import com.ledger.ledgerservice.service.IdempotencyConflictException;
import com.ledger.ledgerservice.service.InsufficientFundsException;
import com.ledger.ledgerservice.service.InvalidRequestException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.TransientDataAccessException;

/**
 * Decides whether a saga-step failure is permanent (retrying cannot succeed, so the saga must
 * resolve the row now: FAILED for leg 1, compensate for leg 2) or possibly transient (leave the
 * row for the recovery sweep to retry). Anything not recognised as permanent is treated as
 * transient; that is safe because the quote expiry bounds how long the sweep keeps retrying --
 * once the quote has expired a PENDING row is marked FAILED and a LEG1_POSTED row is compensated.
 */
final class FxFailureClassifier {

    private FxFailureClassifier() {
    }

    static boolean isPermanent(Throwable failure) {
        return failure instanceof InsufficientFundsException
                || failure instanceof AccountNotActiveException
                || failure instanceof AccountNotFoundException
                || failure instanceof IdempotencyConflictException
                || failure instanceof FxQuoteExpiredException
                || failure instanceof UnprocessableFxTransferException
                || failure instanceof InvalidCrossCurrencyTransferException
                || failure instanceof IllegalArgumentException
                || failure instanceof CurrencyMismatchException
                || failure instanceof InvalidRequestException
                // Balance overflow from Account.debit/credit (Math.*Exact).
                || failure instanceof ArithmeticException
                // CHECK-constraint style failures. The idempotency-key race that also surfaces as
                // DataIntegrityViolationException is already resolved inside TransactionService.
                || failure instanceof DataIntegrityViolationException;
    }

    /** Short-lived DB conditions (optimistic/pessimistic lock contention, timeouts) worth an immediate retry. */
    static boolean isRetryableNow(Throwable failure) {
        return failure instanceof TransientDataAccessException;
    }

    static String describe(Throwable failure) {
        String message = failure.getMessage();
        return failure.getClass().getSimpleName() + (message == null ? "" : ": " + message);
    }
}
