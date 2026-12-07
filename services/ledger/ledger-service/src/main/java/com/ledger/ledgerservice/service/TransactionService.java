package com.ledger.ledgerservice.service;

import com.ledger.ledgerservice.api.dto.CreateTransactionRequest;
import com.ledger.ledgerservice.api.dto.EntryResponse;
import com.ledger.ledgerservice.api.dto.TransactionDetailResponse;
import com.ledger.ledgerservice.api.dto.TransactionResponse;
import com.ledger.ledgerservice.api.dto.TransactionSummaryResponse;
import com.ledger.ledgerservice.domain.Direction;
import com.ledger.ledgerservice.domain.Entry;
import com.ledger.ledgerservice.domain.Transaction;
import com.ledger.ledgerservice.domain.TransactionStatus;
import com.ledger.ledgerservice.holds.HoldsServiceUnavailableException;
import com.ledger.ledgerservice.repository.AccountRepository;
import com.ledger.ledgerservice.repository.EntryRepository;
import com.ledger.ledgerservice.repository.TransactionRepository;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
public class TransactionService {

    /** Idempotency-Key prefix of admin reversals; reserved for internal callers (see TransactionController). */
    public static final String ADMIN_REVERSAL_KEY_PREFIX = "admin-reversal-";

    private final TransactionRepository transactionRepository;
    private final IdempotencyHasher idempotencyHasher;
    private final TransactionPoster transactionPoster;
    private final MeterRegistry meterRegistry;
    private final EntryRepository entryRepository;
    private final AccountRepository accountRepository;

    public TransactionService(TransactionRepository transactionRepository,
                               IdempotencyHasher idempotencyHasher,
                               TransactionPoster transactionPoster,
                               MeterRegistry meterRegistry,
                               EntryRepository entryRepository,
                               AccountRepository accountRepository) {
        this.transactionRepository = transactionRepository;
        this.idempotencyHasher = idempotencyHasher;
        this.transactionPoster = transactionPoster;
        this.meterRegistry = meterRegistry;
        this.entryRepository = entryRepository;
        this.accountRepository = accountRepository;
    }

    /**
     * Public entry point. Deliberately NOT @Transactional itself: it delegates the atomic
     * DB work to {@link TransactionPoster#postInTransaction}, a separate Spring bean, so
     * that call goes through Spring's real transactional proxy (a same-class/self-invocation
     * call would silently skip @Transactional entirely). Staying outside that transaction
     * boundary here also lets this method catch a lost-race exception AFTER Spring has
     * finished rolling the failed transaction back, then perform the idempotency-key replay
     * lookup in a brand new transaction. See {@link TransactionPoster#postInTransaction} for
     * why this split is required.
     *
     * <p>Caller-authorization rules (clearing accounts, reserved idempotency-key prefixes) are
     * NOT enforced here: they belong to the public HTTP API (TransactionController), because
     * in-process callers such as the FX saga legitimately post against clearing accounts.
     */
    public TransactionResponse postTransaction(CreateTransactionRequest request, String idempotencyKey) {
        return postTransaction(request, idempotencyKey, PostingOptions.NONE);
    }

    /**
     * Hold-capture variant: {@code captureHoldId} (may be null) is excluded from the debit
     * account's held balance. See {@link PostingOptions#captureHoldId()}.
     */
    public TransactionResponse postTransaction(CreateTransactionRequest request, String idempotencyKey,
                                                UUID captureHoldId) {
        return postTransaction(request, idempotencyKey, PostingOptions.capturingHold(captureHoldId));
    }

    private TransactionResponse postTransaction(CreateTransactionRequest request, String idempotencyKey,
                                                 PostingOptions options) {
        try {
            validate(request);
            String requestHash = idempotencyHasher.hash(
                    request.debitAccountRef(), request.creditAccountRef(),
                    request.amountMinor(), request.currency(), request.transactionType());
            try {
                return transactionPoster.postInTransaction(request, idempotencyKey, requestHash, options);
            } catch (DataIntegrityViolationException | ObjectOptimisticLockingFailureException raceLost) {
                // Lost a race to another concurrent request with the same Idempotency-Key (or,
                // for reversals, the same original transaction). The winner has, by definition,
                // already committed by the time either of these exceptions surfaces here (both
                // only happen after Postgres's row/unique-key lock releases, which only happens
                // on commit or rollback of the winning transaction) -- so a fresh, separate
                // transaction now sees its committed row. Accounts are no longer pre-loaded
                // before locking (see TransactionPoster), so an optimistic-lock failure is not
                // expected from concurrent transfers with different keys; if one ever surfaces
                // without a winner row it is rethrown rather than misreported as a replay.
                Transaction winner = transactionRepository.findByIdempotencyKey(idempotencyKey)
                        .orElseThrow(() -> raceLost);
                return transactionPoster.replayOrConflict(winner, requestHash, request, options);
            }
        } catch (AccountNotFoundException | InsufficientFundsException | AccountNotActiveException
                 | IdempotencyConflictException | HoldsServiceUnavailableException
                 | CurrencyMismatchException | InvalidRequestException genuineFailure) {
            // Real, user-visible transaction failures -- as opposed to the idempotency-race
            // replay handled above, which is expected/handled behavior and must never count
            // as a failure. This single point sees every genuine failure on every call path
            // (direct Java call or via TransactionController), so it is also the sole place
            // this counter is incremented -- do not duplicate it in ApiExceptionHandler.
            meterRegistry.counter("ledger.transaction.failed",
                    "exception", genuineFailure.getClass().getSimpleName()).increment();
            throw genuineFailure;
        }
    }

    /**
     * Shape checks that hold for every caller, HTTP or in-process (Bean Validation on the DTO
     * only covers the HTTP path). Without them a non-positive amount reaches the entries CHECK
     * constraint as a 500, and a self-transfer posts two entries that cancel out on one account.
     */
    private static void validate(CreateTransactionRequest request) {
        if (request.debitAccountRef() == null || request.creditAccountRef() == null || request.currency() == null) {
            throw new InvalidRequestException("debitAccountRef, creditAccountRef and currency are required");
        }
        if (request.amountMinor() <= 0) {
            throw new InvalidRequestException("amountMinor must be positive");
        }
        if (request.debitAccountRef().equals(request.creditAccountRef())) {
            throw new InvalidRequestException("debitAccountRef and creditAccountRef must differ");
        }
    }

    /**
     * Deliberately NOT @Transactional, for the same reason as {@link #postTransaction}: it
     * calls {@code postTransaction}, which owns its own transaction (and race-recovery logic
     * that depends on running in its own transaction -- see that method's Javadoc). If this
     * method were @Transactional, that call would join this method's transaction instead
     * (Spring's default REQUIRED propagation), silently defeating postTransaction's isolation
     * and risking an UnexpectedRollbackException on commit even when postTransaction's own
     * race handling has already resolved things correctly. So this method does its own
     * pre-checks as plain reads and delegates the compensating posting to postTransaction with
     * {@link PostingOptions#reversing}, which writes the reversal's entries, its
     * {@code reversal_of_transaction_id} link and the original's REVERSED status in ONE
     * database transaction. (They used to be two transactions, so a crash in between left a
     * posted reversal that was not linked and could itself be reversed -- bug M1.)
     *
     * <p>Order of checks matters for idempotent-retry semantics: checking already-reversed
     * before is-a-reversal (though a transaction can never be both) mirrors the concurrent-
     * retry scenario this task's tests cover -- once an original has committed to REVERSED, a
     * second top-level call must reject via {@link TransactionAlreadyReversedException} rather
     * than silently returning the existing reversal. Two genuinely concurrent calls are
     * serialized by the deterministic idempotency key and the unique index on
     * {@code reversal_of_transaction_id}: the loser replays the winner's reversal.
     *
     * <p>The internal key {@code admin-reversal-<id>} cannot be pre-claimed by a client:
     * TransactionController rejects reserved key prefixes from external callers (bug M2).
     */
    public TransactionSummaryResponse reverseTransaction(UUID transactionId) {
        Transaction original = transactionRepository.findById(transactionId)
                .orElseThrow(() -> new TransactionNotFoundException(transactionId));
        if (original.getReversalOfTransactionId() != null) {
            throw new CannotReverseAReversalException(transactionId);
        }
        if (original.getStatus() == TransactionStatus.REVERSED) {
            throw new TransactionAlreadyReversedException(transactionId);
        }

        List<Entry> entries = entryRepository.findByTransactionId(transactionId);
        Entry originalDebitEntry = entries.stream().filter(e -> e.getDirection() == Direction.DEBIT).findFirst().orElseThrow();
        Entry originalCreditEntry = entries.stream().filter(e -> e.getDirection() == Direction.CREDIT).findFirst().orElseThrow();
        String originalDebitAccountRef = accountRepository.findById(originalDebitEntry.getAccountId()).orElseThrow().getAccountRef();
        String originalCreditAccountRef = accountRepository.findById(originalCreditEntry.getAccountId()).orElseThrow().getAccountRef();

        CreateTransactionRequest reversalRequest = new CreateTransactionRequest(
                originalCreditAccountRef, originalDebitAccountRef, originalDebitEntry.getAmountMinor(),
                originalDebitEntry.getCurrency(), "Reversal of transaction " + transactionId, "REVERSAL");
        String reversalIdempotencyKey = ADMIN_REVERSAL_KEY_PREFIX + transactionId;

        TransactionResponse reversalResponse = postTransaction(reversalRequest, reversalIdempotencyKey,
                PostingOptions.reversing(transactionId));

        Transaction reversalTransaction = transactionRepository.findById(reversalResponse.transactionId()).orElseThrow();
        return toSummary(reversalTransaction);
    }

    public List<TransactionSummaryResponse> listTransactions(String accountRefFilter, String statusFilter,
                                                                Instant since, Instant until) {
        List<Transaction> transactions;
        if (accountRefFilter != null) {
            transactions = transactionRepository.findByAccountRef(accountRefFilter);
        } else {
            transactions = transactionRepository.findAll();
        }
        if (statusFilter != null
                && java.util.Arrays.stream(TransactionStatus.values()).noneMatch(s -> s.name().equals(statusFilter))) {
            throw new InvalidRequestException("Unknown status filter: " + statusFilter);
        }
        return transactions.stream()
                .filter(t -> statusFilter == null || t.getStatus().name().equals(statusFilter))
                .filter(t -> since == null || !t.getCreatedAt().isBefore(since))
                .filter(t -> until == null || !t.getCreatedAt().isAfter(until))
                .map(this::toSummary)
                .toList();
    }

    public TransactionDetailResponse getTransaction(UUID transactionId) {
        Transaction transaction = transactionRepository.findById(transactionId)
                .orElseThrow(() -> new TransactionNotFoundException(transactionId));
        List<Entry> entries = entryRepository.findByTransactionId(transactionId);
        List<EntryResponse> entryResponses = entries.stream().map(this::toEntryResponse).toList();
        return new TransactionDetailResponse(transaction.getId(), transaction.getStatus().name(),
                transaction.getTransactionType(), transaction.getDescription(), transaction.getCreatedAt(),
                transaction.getReversalOfTransactionId(), entryResponses);
    }

    /**
     * Tolerates a malformed transaction (missing debit/credit entry or account): those fields
     * come back null instead of throwing, so one bad row cannot turn the whole
     * {@code GET /transactions} list into a 500. Reconciliation is what reports such rows.
     */
    private TransactionSummaryResponse toSummary(Transaction transaction) {
        List<Entry> entries = entryRepository.findByTransactionId(transaction.getId());
        Entry debitEntry = entries.stream().filter(e -> e.getDirection() == Direction.DEBIT).findFirst().orElse(null);
        Entry creditEntry = entries.stream().filter(e -> e.getDirection() == Direction.CREDIT).findFirst().orElse(null);
        Entry amountSource = debitEntry != null ? debitEntry : creditEntry;
        return new TransactionSummaryResponse(transaction.getId(), transaction.getStatus().name(),
                transaction.getTransactionType(), accountRefOf(debitEntry), accountRefOf(creditEntry),
                amountSource == null ? 0L : amountSource.getAmountMinor(),
                amountSource == null ? null : amountSource.getCurrency(), transaction.getDescription(),
                transaction.getCreatedAt(), transaction.getReversalOfTransactionId());
    }

    private String accountRefOf(Entry entry) {
        if (entry == null) {
            return null;
        }
        return accountRepository.findById(entry.getAccountId()).map(a -> a.getAccountRef()).orElse(null);
    }

    private EntryResponse toEntryResponse(Entry entry) {
        String accountRef = accountRepository.findById(entry.getAccountId()).orElseThrow().getAccountRef();
        return new EntryResponse(entry.getAccountId(), accountRef, entry.getDirection().name(),
                entry.getAmountMinor(), entry.getCurrency());
    }
}
