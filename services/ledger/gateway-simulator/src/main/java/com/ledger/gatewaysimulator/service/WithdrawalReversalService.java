package com.ledger.gatewaysimulator.service;

import com.ledger.gatewaysimulator.domain.ExternalWithdrawal;
import com.ledger.gatewaysimulator.ledger.LedgerTransactionClient;
import com.ledger.gatewaysimulator.repository.ExternalWithdrawalRepository;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

/**
 * Posts the compensating reversal for a FAILED or TIMED_OUT withdrawal and records it.
 *
 * <p>Shape (C6, M21, M22):
 * <ol>
 *   <li>Read the row; do nothing unless it is FAILED / TIMED_OUT with no reversal yet.</li>
 *   <li>Call Ledger Service <em>outside</em> any DB transaction, so a slow ledger never pins a
 *       pooled connection or holds a row lock.</li>
 *   <li>In a short transaction, re-read the row under a PESSIMISTIC_WRITE lock and mark it
 *       REVERSED only if it is still awaiting reversal.</li>
 * </ol>
 * If the ledger call fails the row simply stays FAILED / TIMED_OUT with
 * {@code reversal_transaction_id IS NULL}, and {@link WithdrawalTimeoutSweep} retries it on every
 * run. Concurrent or repeated attempts are safe: the Idempotency-Key is deterministic, so the
 * ledger replays the first reversal instead of posting a second one.
 *
 * <p>M23: the key is {@code admin-reversal-{sourceTransactionId}} -- the exact key Ledger Service's
 * own admin reversal ({@code TransactionService.reverseTransaction}) uses for the same original
 * transaction -- and the hashed body (debit clearing, credit customer, same amount, currency and
 * {@code transactionType=REVERSAL}) is identical. So whichever of the two runs second gets an
 * idempotent replay of the first's reversal instead of a second refund. This relies on Ledger
 * Service's idempotency hash covering only (debit, credit, amount, currency, transactionType) and
 * on the admin reversal keeping that key and type; if either changes, this call gets a 409 and the
 * row stays pending (logged on every sweep) rather than double-refunding.
 */
@Service
public class WithdrawalReversalService {

    private static final Logger log = LoggerFactory.getLogger(WithdrawalReversalService.class);

    static final String REVERSAL_IDEMPOTENCY_KEY_PREFIX = "admin-reversal-";
    /** Must equal the type Ledger Service's admin reversal posts: it is part of the idempotency hash. */
    static final String REVERSAL_TRANSACTION_TYPE = "REVERSAL";

    private final ExternalWithdrawalRepository withdrawalRepository;
    private final LedgerTransactionClient ledgerTransactionClient;
    private final MeterRegistry meterRegistry;
    private final TransactionTemplate transactionTemplate;

    public WithdrawalReversalService(ExternalWithdrawalRepository withdrawalRepository,
                                     LedgerTransactionClient ledgerTransactionClient,
                                     MeterRegistry meterRegistry,
                                     PlatformTransactionManager transactionManager) {
        this.withdrawalRepository = withdrawalRepository;
        this.ledgerTransactionClient = ledgerTransactionClient;
        this.meterRegistry = meterRegistry;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    public static String reversalIdempotencyKey(UUID sourceTransactionId) {
        return REVERSAL_IDEMPOTENCY_KEY_PREFIX + sourceTransactionId;
    }

    /**
     * Posts (or re-posts, idempotently) the reversal for the given withdrawal if it is still
     * awaiting one, and returns the row's latest state.
     *
     * @throws com.ledger.gatewaysimulator.ledger.LedgerServiceUnavailableException if the ledger is
     *         unreachable / failing (the row stays retryable)
     * @throws com.ledger.gatewaysimulator.ledger.LedgerRejectedException if the ledger definitively
     *         refuses the reversal (the row stays retryable; this needs operator attention)
     */
    public ExternalWithdrawal reverseIfPending(UUID withdrawalId) {
        ExternalWithdrawal snapshot = withdrawalRepository.findById(withdrawalId).orElseThrow();
        if (!snapshot.isAwaitingReversal()) {
            return snapshot;
        }

        UUID reversalTransactionId = ledgerTransactionClient.postTransaction(
                snapshot.getClearingAccountRef(), snapshot.getAccountRef(),
                snapshot.getAmountMinor(), snapshot.getCurrency(),
                "Reversal of transaction " + snapshot.getSourceTransactionId(),
                reversalIdempotencyKey(snapshot.getSourceTransactionId()), REVERSAL_TRANSACTION_TYPE);

        return transactionTemplate.execute(status -> {
            ExternalWithdrawal locked = withdrawalRepository.findByIdForUpdate(withdrawalId).orElseThrow();
            if (!locked.isAwaitingReversal()) {
                // A concurrent attempt (confirm vs. sweep) already recorded it; with the same
                // idempotency key it necessarily recorded the same ledger transaction.
                if (!reversalTransactionId.equals(locked.getReversalTransactionId())) {
                    log.warn("Withdrawal {} already has reversal {} but ledger returned {}",
                            withdrawalId, locked.getReversalTransactionId(), reversalTransactionId);
                }
                return locked;
            }
            locked.markReversed(reversalTransactionId);
            ExternalWithdrawal saved = withdrawalRepository.save(locked);
            meterRegistry.counter("gateway_sim.withdrawal.reversal").increment();
            return saved;
        });
    }
}
