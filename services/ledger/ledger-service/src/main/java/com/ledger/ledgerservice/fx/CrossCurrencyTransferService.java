package com.ledger.ledgerservice.fx;

import com.ledger.ledgerservice.repository.AccountRepository;
import com.ledger.ledgerservice.service.AccountNotFoundException;
import com.ledger.ledgerservice.service.TransactionPoster;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

/**
 * Orchestrates the cross-currency transfer saga. Deliberately NOT @Transactional itself: the
 * saga spans several separate transactions (the quote-lock is a remote call in no transaction
 * at all; each leg and the compensation are their own transaction, owned by
 * {@link CrossCurrencyTransferPoster}). Calling into the poster -- a different bean -- is what
 * makes Spring's transactional proxy apply to each step.
 *
 * <p>Failure handling is split by leg (C3):
 * <ul>
 *   <li>leg 1 fails -> no money moved -> the row is marked {@code FAILED}; nothing is compensated;</li>
 *   <li>leg 2 fails -> leg 1's debit is reversed via {@link CrossCurrencyTransferPoster#compensate},
 *       which itself re-checks the ledger and never reverses a delivered transfer (C4).</li>
 * </ul>
 * If the outcome cannot be decided right now (e.g. compensation itself failed) the row is left in
 * its in-progress status for the recovery sweep and the caller gets that status back (202).
 */
@Service
public class CrossCurrencyTransferService {

    private static final Logger log = LoggerFactory.getLogger(CrossCurrencyTransferService.class);

    /** In-process retries for short DB contention (e.g. the hot clearing-account row) on each leg. */
    private static final int LEG_ATTEMPTS = 3;
    private static final long LEG_RETRY_BACKOFF_MS = 50;
    private static final int MAX_IDEMPOTENCY_KEY_LENGTH = 255;

    private final FxServiceClient fxServiceClient;
    private final PendingFxTransferRepository pendingFxTransferRepository;
    private final CrossCurrencyTransferPoster poster;
    private final AccountRepository accountRepository;
    private final FxClearingAccountsProperties clearingAccounts;
    private final MeterRegistry meterRegistry;

    public CrossCurrencyTransferService(FxServiceClient fxServiceClient,
                                        PendingFxTransferRepository pendingFxTransferRepository,
                                        CrossCurrencyTransferPoster poster,
                                        AccountRepository accountRepository,
                                        FxClearingAccountsProperties clearingAccounts,
                                        MeterRegistry meterRegistry) {
        this.fxServiceClient = fxServiceClient;
        this.pendingFxTransferRepository = pendingFxTransferRepository;
        this.poster = poster;
        this.accountRepository = accountRepository;
        this.clearingAccounts = clearingAccounts;
        this.meterRegistry = meterRegistry;
    }

    public PendingFxTransferResponse transfer(CreateCrossCurrencyTransferRequest request) {
        validateShape(request);
        String requestHash = requestHash(request);

        Optional<PendingFxTransfer> existing = pendingFxTransferRepository.findByIdempotencyKey(request.idempotencyKey());
        if (existing.isPresent()) {
            return replay(existing.get(), requestHash);
        }

        // Currency lookup here (for the quote request) duplicates the lookup
        // CrossCurrencyTransferPoster does again inside postLeg1/postLeg2 -- deliberate,
        // since this service needs the currencies up front to know which pair to quote,
        // before any PendingFxTransfer row exists for the poster to work from.
        String sourceCurrency = resolveCurrency(request.sourceAccountRef());
        String destCurrency = resolveCurrency(request.destAccountRef());
        if (sourceCurrency.equals(destCurrency)) {
            // M8: there is no X/X rate; a same-currency move is an ordinary POST /transactions.
            throw new InvalidCrossCurrencyTransferException(
                    "Source and destination accounts are both " + sourceCurrency
                            + "; use POST /transactions for same-currency transfers");
        }
        // M10: both clearing accounts must exist before a quote is locked or a row is created.
        requireClearingAccount(sourceCurrency);
        requireClearingAccount(destCurrency);

        FxQuote quote = fxServiceClient.lockQuote(sourceCurrency, destCurrency, request.sourceAmountMinor());
        // M9/H3: minor-unit aware, HALF_EVEN, overflow-checked, and never <= 0.
        long destAmountMinor = FxAmounts.convertMinor(
                request.sourceAmountMinor(), sourceCurrency, destCurrency, quote.rateUsed());

        PendingFxTransfer transfer = new PendingFxTransfer(UUID.randomUUID(), request.idempotencyKey(),
                quote.quoteId(), request.sourceAccountRef(), request.destAccountRef(),
                request.sourceAmountMinor(), quote.rateUsed(), destAmountMinor, quote.expiresAt(),
                requestHash);
        try {
            pendingFxTransferRepository.saveAndFlush(transfer);
        } catch (DataIntegrityViolationException raceLost) {
            // H4: a concurrent request with the same key inserted first (unique constraint on
            // idempotency_key). Its row is committed by now, so replay it (or 409 on mismatch).
            PendingFxTransfer winner = pendingFxTransferRepository.findByIdempotencyKey(request.idempotencyKey())
                    .orElseThrow(() -> raceLost);
            return replay(winner, requestHash);
        }

        UUID id = transfer.getId();
        runSaga(id);

        PendingFxTransfer finalState = pendingFxTransferRepository.findById(id).orElseThrow();
        return toResponse(finalState);
    }

    private void runSaga(UUID id) {
        try {
            withRetry(() -> poster.postLeg1(id));
        } catch (RuntimeException leg1Failure) {
            log.warn("Cross-currency transfer {}: leg 1 failed; no compensation needed", id, leg1Failure);
            PendingFxTransferStatus resolved;
            try {
                resolved = poster.resolveLeg1Failure(id, leg1Failure);
            } catch (RuntimeException resolutionFailure) {
                // Could not decide (DB blip, lost a race to the sweep): the row stays PENDING and
                // the sweep resolves it from the ledger; the caller gets the in-progress state.
                log.error("Cross-currency transfer {}: could not resolve leg-1 failure; leaving it "
                        + "to the recovery sweep", id, resolutionFailure);
                return;
            }
            if (resolved != PendingFxTransferStatus.LEG1_POSTED) {
                return; // FAILED (no money moved), or already advanced by someone else.
            }
            // Leg 1 had in fact committed (the failure came after it); carry on with leg 2.
        }

        try {
            withRetry(() -> poster.postLeg2(id));
        } catch (RuntimeException leg2Failure) {
            log.warn("Cross-currency transfer {}: leg 2 failed; compensating", id, leg2Failure);
            try {
                poster.compensate(id, FxFailureClassifier.describe(leg2Failure));
            } catch (RuntimeException compensationFailure) {
                // The row stays LEG1_POSTED/COMPENSATING for the recovery sweep; the caller sees
                // that in-progress status (202) instead of a 500.
                log.error("Cross-currency transfer {}: compensation did not complete; leaving it "
                        + "to the recovery sweep", id, compensationFailure);
            }
        }
    }

    private void withRetry(Runnable step) {
        for (int attempt = 1; ; attempt++) {
            try {
                step.run();
                return;
            } catch (RuntimeException e) {
                if (attempt >= LEG_ATTEMPTS || !FxFailureClassifier.isRetryableNow(e)) {
                    throw e;
                }
                try {
                    Thread.sleep(LEG_RETRY_BACKOFF_MS * attempt);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    private PendingFxTransferResponse replay(PendingFxTransfer existing, String requestHash) {
        if (existing.getRequestHash() != null && !existing.getRequestHash().equals(requestHash)) {
            throw new FxIdempotencyConflictException(existing.getIdempotencyKey());
        }
        meterRegistry.counter("ledger.fx.transfer.idempotency.replay").increment();
        return toResponse(existing);
    }

    /** Request-only checks (no DB): 400 on failure. Runs before the idempotency lookup. */
    private static void validateShape(CreateCrossCurrencyTransferRequest request) {
        if (request == null) {
            throw new InvalidCrossCurrencyTransferException("Request body is required");
        }
        requireText(request.sourceAccountRef(), "sourceAccountRef");
        requireText(request.destAccountRef(), "destAccountRef");
        requireText(request.idempotencyKey(), "idempotencyKey");
        if (request.idempotencyKey().length() > MAX_IDEMPOTENCY_KEY_LENGTH) {
            throw new InvalidCrossCurrencyTransferException(
                    "idempotencyKey must be at most " + MAX_IDEMPOTENCY_KEY_LENGTH + " characters");
        }
        if (request.sourceAmountMinor() <= 0) {
            throw new InvalidCrossCurrencyTransferException("sourceAmountMinor must be positive");
        }
        if (request.sourceAccountRef().equals(request.destAccountRef())) {
            throw new InvalidCrossCurrencyTransferException("sourceAccountRef and destAccountRef must differ");
        }
        // C1: clearing accounts are overdraft-exempt platform accounts; letting a client name one
        // as the source mints money, and as the destination drains platform suspense.
        if (TransactionPoster.isClearingAccount(request.sourceAccountRef())
                || TransactionPoster.isClearingAccount(request.destAccountRef())) {
            throw new InvalidCrossCurrencyTransferException(
                    "Clearing accounts cannot be used as the source or destination of a transfer");
        }
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new InvalidCrossCurrencyTransferException(field + " is required");
        }
    }

    private void requireClearingAccount(String currency) {
        String ref = clearingAccounts.require(currency);
        if (accountRepository.findByAccountRef(ref).isEmpty()) {
            throw new UnprocessableFxTransferException(
                    "FX clearing account " + ref + " for currency " + currency + " does not exist");
        }
    }

    private String resolveCurrency(String accountRef) {
        return accountRepository.findByAccountRef(accountRef)
                .orElseThrow(() -> new AccountNotFoundException(accountRef))
                .getCurrency();
    }

    /** Length-prefixed fields so that no two distinct requests share a pre-image. */
    static String requestHash(CreateCrossCurrencyTransferRequest request) {
        String normalized = field(request.sourceAccountRef()) + field(request.destAccountRef())
                + field(Long.toString(request.sourceAmountMinor()));
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(normalized.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    private static String field(String value) {
        return value.length() + ":" + value + ";";
    }

    private static PendingFxTransferResponse toResponse(PendingFxTransfer transfer) {
        String errorMessage = transfer.getStatus() == PendingFxTransferStatus.COMPLETED
                ? null : transfer.getErrorMessage();
        return new PendingFxTransferResponse(transfer.getId(), transfer.getStatus().name(),
                transfer.getSourceAccountRef(), transfer.getDestAccountRef(),
                transfer.getSourceAmountMinor(), transfer.getDestAmountMinor(), errorMessage);
    }
}
