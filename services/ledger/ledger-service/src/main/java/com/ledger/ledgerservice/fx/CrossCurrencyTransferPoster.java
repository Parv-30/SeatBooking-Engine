package com.ledger.ledgerservice.fx;

import com.ledger.ledgerservice.api.dto.CreateTransactionRequest;
import com.ledger.ledgerservice.api.dto.TransactionResponse;
import com.ledger.ledgerservice.domain.Transaction;
import com.ledger.ledgerservice.repository.AccountRepository;
import com.ledger.ledgerservice.repository.TransactionRepository;
import com.ledger.ledgerservice.service.AccountNotFoundException;
import com.ledger.ledgerservice.service.TransactionService;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * Holds the individual steps of the cross-currency saga. Each public method here is called by
 * {@link CrossCurrencyTransferService} (a different bean) or directly by the recovery sweep --
 * never self-invoked -- per this codebase's established self-invocation-avoidance pattern.
 *
 * <p>Every step posts its ledger transaction under a deterministic idempotency key derived from
 * the pending-transfer id ({@code fx-leg1-<id>}, {@code fx-leg2-<id>}, {@code fx-compensate-<id>})
 * so that a retry of the same step -- whether from this saga or from the crash-recovery sweep --
 * replays the already-posted transaction instead of double-posting money.
 *
 * <p><strong>Why these methods are deliberately NOT {@code @Transactional}.</strong> They mirror
 * {@link TransactionService#postTransaction} exactly, and for the same reason. That method is
 * itself non-transactional on purpose: it calls
 * {@link com.ledger.ledgerservice.service.TransactionPoster#postInTransaction} (which owns the
 * one real transaction boundary) and, if two concurrent requests race on the same idempotency
 * key, catches the loser's exception and performs the replay lookup in a <em>brand new</em>
 * transaction, after Spring has finished rolling the failed one back.
 *
 * <p>If a step here held its own {@code @Transactional} boundary, the nested
 * {@code postInTransaction} call would join that outer transaction (default {@code REQUIRED})
 * rather than owning its own. The race exception would then mark the <em>shared</em> transaction
 * rollback-only, so {@code postTransaction}'s recovery lookup could not run in a fresh
 * transaction and the whole step would die with {@code UnexpectedRollbackException} instead of
 * correctly replaying the winner's already-committed result. That race is exactly what the
 * crash-recovery sweep can provoke, since it retries these same steps by id concurrently with
 * an in-flight saga.
 *
 * <p>Nothing is lost by dropping the annotation: the atomic money movement is entirely inside
 * {@code postInTransaction}'s own boundary, and each step's remaining work is a read plus a
 * single {@code save()} of the {@link PendingFxTransfer} row, which Spring Data JPA already
 * wraps in its own transaction per call. The status update is intentionally sequenced
 * <em>after</em> the posting returns, so a crash between the two leaves the row behind the
 * ledger rather than ahead of it -- the direction the sweep can safely repair, because
 * re-running the step replays the transaction under the same deterministic key.
 *
 * <p><strong>{@code @Version} on {@link PendingFxTransfer}.</strong> Everything above explains why
 * the underlying money movement can never be double-posted even when the sweep and an in-flight
 * saga call the same step concurrently on the same row -- that safety comes entirely from
 * {@code TransactionService}'s idempotency-key mechanism at the ledger-transaction level. It says
 * nothing, though, about the {@link PendingFxTransfer} entity's own field updates: without a
 * concurrency guard, two threads could both read the same row, both mutate it (e.g. both call
 * {@code markLeg1Posted} then {@code save}), and the second {@code save} would silently overwrite
 * the first with no error -- and {@code compensate}'s own {@code if (status != COMPENSATING) {...}}
 * check-then-act is not atomic against the database, so two concurrent callers could both pass
 * that check before either commits. {@code PendingFxTransfer}'s {@code @Version} field closes that
 * gap: Hibernate now throws {@code ObjectOptimisticLockingFailureException} on the second of two
 * racing {@code save()} calls on the same row, so a sweep-vs-in-flight-request race is detected
 * and one side backs off cleanly instead of silently losing an update.
 *
 * <p><strong>Decide from what actually committed (C3/C4).</strong> An exception out of a step does
 * not prove the step's ledger transaction did not commit: the {@code save()} of the status update
 * runs after the posting and can fail on its own (optimistic-lock race, DB blip, crash). So every
 * decision that would move money in the "undo" direction -- marking a transfer FAILED,
 * compensating it -- first looks up the deterministic {@code fx-leg1-<id>} / {@code fx-leg2-<id>}
 * ledger transactions and acts on those, never on the exception alone:
 * <ul>
 *   <li>{@link #postLeg2} replays an already-committed leg 2 (marking COMPLETED) <em>before</em>
 *       enforcing quote expiry, so a crash after leg 2 committed can never be compensated.</li>
 *   <li>{@link #compensate} refuses unless the row is {@code LEG1_POSTED} or {@code COMPENSATING};
 *       if leg 2 is found committed it marks the row COMPLETED instead, and if leg 1 never
 *       committed it marks the row FAILED -- in neither case is a reversal posted.</li>
 *   <li>{@link #resolveLeg1Failure} marks FAILED only when no leg 1 transaction exists.</li>
 * </ul>
 */
@Service
public class CrossCurrencyTransferPoster {

    private static final Logger log = LoggerFactory.getLogger(CrossCurrencyTransferPoster.class);

    private final TransactionService transactionService;
    private final TransactionRepository transactionRepository;
    private final AccountRepository accountRepository;
    private final PendingFxTransferRepository pendingFxTransferRepository;
    private final FxClearingAccountsProperties clearingAccounts;
    private final MeterRegistry meterRegistry;

    public CrossCurrencyTransferPoster(TransactionService transactionService,
                                       TransactionRepository transactionRepository,
                                       AccountRepository accountRepository,
                                       PendingFxTransferRepository pendingFxTransferRepository,
                                       FxClearingAccountsProperties clearingAccounts,
                                       MeterRegistry meterRegistry) {
        this.transactionService = transactionService;
        this.transactionRepository = transactionRepository;
        this.accountRepository = accountRepository;
        this.pendingFxTransferRepository = pendingFxTransferRepository;
        this.clearingAccounts = clearingAccounts;
        this.meterRegistry = meterRegistry;
    }

    static String leg1Key(UUID id) {
        return "fx-leg1-" + id;
    }

    static String leg2Key(UUID id) {
        return "fx-leg2-" + id;
    }

    static String compensationKey(UUID id) {
        return "fx-compensate-" + id;
    }

    /**
     * Posts leg 1 (source -> source-currency clearing). A no-op if the row has already moved past
     * {@code PENDING} (e.g. the sweep or a concurrent caller got there first).
     */
    public void postLeg1(UUID pendingTransferId) {
        PendingFxTransfer transfer = load(pendingTransferId);
        if (transfer.getStatus() != PendingFxTransferStatus.PENDING) {
            return;
        }
        String sourceCurrency = currencyOf(transfer.getSourceAccountRef());
        String clearingAccountRef = clearingAccounts.require(sourceCurrency);

        TransactionResponse leg1 = transactionService.postTransaction(
                new CreateTransactionRequest(transfer.getSourceAccountRef(), clearingAccountRef,
                        transfer.getSourceAmountMinor(), sourceCurrency, "fx-transfer-leg1"),
                leg1Key(pendingTransferId));

        transfer.markLeg1Posted(leg1.transactionId());
        pendingFxTransferRepository.save(transfer);
    }

    /**
     * C3: called after {@link #postLeg1} threw. Resolves the row from what actually committed:
     * if the {@code fx-leg1-<id>} transaction exists (the exception came after the posting, e.g.
     * from the status save) the row is moved to {@code LEG1_POSTED} so the saga can continue;
     * otherwise no money moved and the row is marked {@code FAILED}. Never posts anything.
     *
     * @return the row's status after resolution
     */
    public PendingFxTransferStatus resolveLeg1Failure(UUID pendingTransferId, Throwable failure) {
        PendingFxTransfer transfer = load(pendingTransferId);
        if (transfer.getStatus() != PendingFxTransferStatus.PENDING) {
            return transfer.getStatus();
        }
        Optional<Transaction> leg1 = transactionRepository.findByIdempotencyKey(leg1Key(pendingTransferId));
        if (leg1.isPresent()) {
            transfer.markLeg1Posted(leg1.get().getId());
        } else {
            transfer.markFailed(FxFailureClassifier.describe(failure));
            meterRegistry.counter("ledger.fx.saga.failed").increment();
        }
        return pendingFxTransferRepository.save(transfer).getStatus();
    }

    /**
     * Sweep entry point for a {@code PENDING} row (H5). Adopts an already-committed leg 1; marks
     * the row {@code FAILED} without posting if the quote has expired; otherwise posts leg 1 and,
     * on a permanent failure (insufficient funds, inactive/missing account, ...), marks it
     * {@code FAILED}. Possibly-transient failures are rethrown so the next sweep run retries.
     */
    public void recoverPending(UUID pendingTransferId) {
        PendingFxTransfer transfer = load(pendingTransferId);
        if (transfer.getStatus() != PendingFxTransferStatus.PENDING) {
            return;
        }
        Optional<Transaction> leg1 = transactionRepository.findByIdempotencyKey(leg1Key(pendingTransferId));
        if (leg1.isPresent()) {
            transfer.markLeg1Posted(leg1.get().getId());
            pendingFxTransferRepository.save(transfer);
            return;
        }
        if (transfer.isExpiredAt(Instant.now())) {
            transfer.markFailed("FX quote expired before leg 1 could be posted");
            meterRegistry.counter("ledger.fx.saga.failed").increment();
            pendingFxTransferRepository.save(transfer);
            return;
        }
        try {
            postLeg1(pendingTransferId);
        } catch (RuntimeException leg1Failure) {
            if (FxFailureClassifier.isPermanent(leg1Failure)) {
                resolveLeg1Failure(pendingTransferId, leg1Failure);
                return;
            }
            throw leg1Failure;
        }
    }

    /**
     * Posts leg 2 (dest-currency clearing -> dest). C4: an already-committed {@code fx-leg2-<id>}
     * transaction is adopted (row marked COMPLETED) <em>before</em> the quote-expiry check, so a
     * crash between the leg-2 commit and the status save can never lead to compensation of a
     * transfer that was actually delivered. Expiry is enforced only when no leg 2 exists.
     */
    public void postLeg2(UUID pendingTransferId) {
        PendingFxTransfer transfer = load(pendingTransferId);
        switch (transfer.getStatus()) {
            case COMPLETED, LEG2_POSTED -> {
                return;
            }
            case LEG1_POSTED -> { /* proceed */ }
            default -> throw new IllegalStateException("Cannot post leg 2 of pending_fx_transfer "
                    + pendingTransferId + " in status " + transfer.getStatus());
        }

        Optional<Transaction> existingLeg2 = transactionRepository.findByIdempotencyKey(leg2Key(pendingTransferId));
        if (existingLeg2.isPresent()) {
            transfer.markLeg2Posted(existingLeg2.get().getId());
            pendingFxTransferRepository.save(transfer);
            return;
        }
        if (transfer.isExpiredAt(Instant.now())) {
            throw new FxQuoteExpiredException(pendingTransferId);
        }

        String destCurrency = currencyOf(transfer.getDestAccountRef());
        String clearingAccountRef = clearingAccounts.require(destCurrency);

        TransactionResponse leg2 = transactionService.postTransaction(
                new CreateTransactionRequest(clearingAccountRef, transfer.getDestAccountRef(),
                        transfer.getDestAmountMinor(), destCurrency, "fx-transfer-leg2"),
                leg2Key(pendingTransferId));

        transfer.markLeg2Posted(leg2.transactionId());
        pendingFxTransferRepository.save(transfer);
    }

    public void compensate(UUID pendingTransferId) {
        compensate(pendingTransferId, null);
    }

    /**
     * Reverses leg 1 after a leg-2 failure. Refuses (IllegalStateException) unless the row is
     * {@code LEG1_POSTED} or {@code COMPENSATING} (resume) -- in particular it never acts on
     * {@code PENDING}, {@code COMPLETED}, {@code COMPENSATED} or {@code FAILED}. Before posting
     * anything it re-checks the ledger:
     * <ul>
     *   <li>leg 2 committed (and no compensation yet) -> the transfer was delivered: mark
     *       {@code COMPLETED}, post nothing;</li>
     *   <li>leg 1 never committed -> nothing to undo: mark {@code FAILED}, post nothing.</li>
     * </ul>
     *
     * @param reason the leg-2 failure that triggered compensation (persisted as errorMessage), or null
     */
    public void compensate(UUID pendingTransferId, String reason) {
        PendingFxTransfer transfer = load(pendingTransferId);
        PendingFxTransferStatus status = transfer.getStatus();
        if (status != PendingFxTransferStatus.LEG1_POSTED && status != PendingFxTransferStatus.COMPENSATING) {
            throw new IllegalStateException("Refusing to compensate pending_fx_transfer "
                    + pendingTransferId + " in status " + status);
        }

        Optional<Transaction> leg2 = transactionRepository.findByIdempotencyKey(leg2Key(pendingTransferId));
        Optional<Transaction> existingCompensation =
                transactionRepository.findByIdempotencyKey(compensationKey(pendingTransferId));
        if (leg2.isPresent()) {
            if (existingCompensation.isEmpty()) {
                log.warn("pending_fx_transfer {}: leg 2 already committed ({}); marking COMPLETED "
                        + "instead of compensating", pendingTransferId, leg2.get().getId());
                transfer.markLeg2Posted(leg2.get().getId());
                pendingFxTransferRepository.save(transfer);
                return;
            }
            // Both leg 2 and the compensation committed: the destination was paid AND the source
            // refunded. This cannot be repaired automatically; record reality and alert.
            log.error("pending_fx_transfer {}: BOTH leg 2 ({}) and compensation ({}) are committed -- "
                            + "manual reconciliation required", pendingTransferId, leg2.get().getId(),
                    existingCompensation.get().getId());
            meterRegistry.counter("ledger.fx.saga.double_settlement").increment();
        }

        Optional<Transaction> leg1 = transactionRepository.findByIdempotencyKey(leg1Key(pendingTransferId));
        if (leg1.isEmpty()) {
            transfer.markFailed(reason != null ? reason : "Leg 1 never posted; nothing to compensate");
            pendingFxTransferRepository.save(transfer);
            return;
        }

        meterRegistry.counter("ledger.fx.saga.compensation").increment();
        if (status != PendingFxTransferStatus.COMPENSATING) {
            transfer.markCompensating(reason);
            // save() returns the managed/merged instance with the DB-incremented @Version;
            // the original `transfer` reference stays detached with its pre-save version, so
            // it must be reassigned here. Otherwise the second save() below would send a
            // stale version and spuriously fail with ObjectOptimisticLockingFailureException
            // even with no real concurrent writer involved.
            transfer = pendingFxTransferRepository.save(transfer);
        }

        String sourceCurrency = currencyOf(transfer.getSourceAccountRef());
        String clearingAccountRef = clearingAccounts.require(sourceCurrency);

        TransactionResponse reversal = transactionService.postTransaction(
                new CreateTransactionRequest(clearingAccountRef, transfer.getSourceAccountRef(),
                        transfer.getSourceAmountMinor(), sourceCurrency, "fx-transfer-compensation"),
                compensationKey(pendingTransferId));

        transfer.markCompensated(reversal.transactionId());
        pendingFxTransferRepository.save(transfer);
    }

    private PendingFxTransfer load(UUID pendingTransferId) {
        return pendingFxTransferRepository.findById(pendingTransferId).orElseThrow(
                () -> new IllegalStateException("pending_fx_transfer not found: " + pendingTransferId));
    }

    private String currencyOf(String accountRef) {
        return accountRepository.findByAccountRef(accountRef)
                .orElseThrow(() -> new AccountNotFoundException(accountRef))
                .getCurrency();
    }
}
