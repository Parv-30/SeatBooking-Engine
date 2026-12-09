package com.ledger.ledgerservice.service;

import tools.jackson.databind.ObjectMapper;
import com.ledger.ledgerservice.api.dto.CreateTransactionRequest;
import com.ledger.ledgerservice.api.dto.TransactionResponse;
import com.ledger.ledgerservice.domain.*;
import com.ledger.ledgerservice.holds.HoldsServiceClient;
import com.ledger.ledgerservice.repository.AccountRepository;
import com.ledger.ledgerservice.repository.EntryRepository;
import com.ledger.ledgerservice.repository.OutboxRepository;
import com.ledger.ledgerservice.repository.TransactionRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Holds the single @Transactional boundary for posting a transaction. Split out of
 * {@link TransactionService} into its own Spring-managed bean so that {@code @Transactional}
 * is honored via Spring's proxy: a same-class (self-invocation) call to an
 * {@code @Transactional} method silently bypasses the proxy and runs with no transaction at
 * all, which is exactly the bug this split avoids.
 */
@Service
public class TransactionPoster {

    /**
     * Account-ref prefix marking the platform's internal FX clearing accounts, which are allowed
     * to be debited below zero (see the insufficient-funds check below). Because that is a
     * genuine privilege, {@link AccountService} rejects client-supplied account refs carrying
     * this prefix -- the two must stay in lockstep, hence the shared constant.
     */
    public static final String FX_CLEARING_ACCOUNT_REF_PREFIX = "fx-clearing-";

    /**
     * Account-ref prefixes exempt from the synchronous Holds Service held-balance check (see
     * below): FX clearing accounts (see {@link #FX_CLEARING_ACCOUNT_REF_PREFIX}), plus
     * external-clearing accounts, which the Gateway Simulator posts deposit/withdrawal/reversal
     * entries against as an internal suspense account and which likewise should not require an
     * active Holds Service round-trip.
     */
    private static final List<String> CLEARING_ACCOUNT_REF_PREFIXES =
            List.of(FX_CLEARING_ACCOUNT_REF_PREFIX, "external-clearing-");

    public static boolean isClearingAccount(String accountRef) {
        return CLEARING_ACCOUNT_REF_PREFIXES.stream().anyMatch(accountRef::startsWith);
    }

    private final AccountRepository accountRepository;
    private final TransactionRepository transactionRepository;
    private final EntryRepository entryRepository;
    private final OutboxRepository outboxRepository;
    private final ObjectMapper objectMapper;
    private final HoldsServiceClient holdsServiceClient;
    private final io.micrometer.core.instrument.MeterRegistry meterRegistry;
    private final IdempotencyHasher idempotencyHasher;
    private final JdbcTemplate jdbc;
    private final boolean holdsEnabled;
    private final boolean outboxEnabled;

    public TransactionPoster(AccountRepository accountRepository,
                              TransactionRepository transactionRepository,
                              EntryRepository entryRepository,
                              OutboxRepository outboxRepository,
                              ObjectMapper objectMapper,
                              HoldsServiceClient holdsServiceClient,
                              io.micrometer.core.instrument.MeterRegistry meterRegistry,
                              IdempotencyHasher idempotencyHasher,
                              JdbcTemplate jdbc,
                              @Value("${holds.enabled:true}") boolean holdsEnabled,
                              @Value("${ledger.outbox.enabled:true}") boolean outboxEnabled) {
        this.accountRepository = accountRepository;
        this.transactionRepository = transactionRepository;
        this.entryRepository = entryRepository;
        this.outboxRepository = outboxRepository;
        this.objectMapper = objectMapper;
        this.holdsServiceClient = holdsServiceClient;
        this.meterRegistry = meterRegistry;
        this.idempotencyHasher = idempotencyHasher;
        this.jdbc = jdbc;
        this.holdsEnabled = holdsEnabled;
        this.outboxEnabled = outboxEnabled;
    }

    /**
     * The atomic orchestration: idempotency pre-check, ordered account locking,
     * currency and insufficient-funds checks, transaction+entries insert, balance updates, and
     * outbox row insert all happen in this single @Transactional boundary -- they commit or roll
     * back together.
     *
     * <p>A lost idempotency race makes this method throw instead of returning normally, and
     * that MUST be caught by the caller ({@link TransactionService#postTransaction}) outside
     * this transaction, not with a try/catch in here:
     * {@link org.springframework.dao.DataIntegrityViolationException} from the unique
     * constraint on {@code transactions.idempotency_key} when two requests both pass the
     * pre-check's {@code findByIdempotencyKey} miss and then both try to insert. (The same
     * exception also comes from the unique index on {@code reversal_of_transaction_id} when two
     * reversals of one original race.)
     *
     * <p>Accounts are locked by ref with {@link AccountRepository#lockAccountsByRefForUpdate}
     * and are NOT loaded beforehand. The previous load-then-lock sequence let Hibernate compare
     * a stale, unlocked {@code @Version} with the row re-read under the lock and throw
     * {@link org.springframework.orm.ObjectOptimisticLockingFailureException} whenever any other
     * transfer on the same account (even with a different Idempotency-Key) committed in
     * between -- a 500 on every hot account (bug H1).
     *
     * <p>The exception marks the current Spring transaction rollback-only; any further use
     * of the same transaction (e.g. another repository call to look up the winner) throws
     * {@code UnexpectedRollbackException} on commit. That is why the replay/conflict lookup
     * for the loser must run in a new transaction after this one has finished rolling back,
     * which is why {@link TransactionService#postTransaction} -- not this method -- owns
     * that recovery logic.
     */
    @Transactional
    public TransactionResponse postInTransaction(CreateTransactionRequest request,
                                                   String idempotencyKey, String requestHash) {
        return postInTransaction(request, idempotencyKey, requestHash, PostingOptions.NONE);
    }

    /** As {@link #postInTransaction(CreateTransactionRequest, String, String)}, with {@link PostingOptions}. */
    @Transactional
    public TransactionResponse postInTransaction(CreateTransactionRequest request, String idempotencyKey,
                                                   String requestHash, PostingOptions options) {
        var sample = io.micrometer.core.instrument.Timer.start(meterRegistry);
        try {
            return doPostInTransaction(request, idempotencyKey, requestHash,
                    options == null ? PostingOptions.NONE : options);
        } finally {
            sample.stop(meterRegistry.timer("ledger.transaction.latency"));
        }
    }

    private TransactionResponse doPostInTransaction(CreateTransactionRequest request, String idempotencyKey,
                                                      String requestHash, PostingOptions requestedOptions) {
        var existing = transactionRepository.findByIdempotencyKey(idempotencyKey);
        if (existing.isPresent()) {
            TransactionResponse replay = replayOrConflict(existing.get(), requestHash, request, requestedOptions);
            if (requestedOptions.reversalOfTransactionId() != null) {
                // An admin reversal replaying a reversal that was posted earlier WITHOUT the link
                // (e.g. by Gateway Simulator through POST /transactions before the admin call, or
                // a row written before this fix): link it now, in this transaction, so the
                // original reads REVERSED and the reversal itself cannot be reversed.
                linkReversalIfUnlinked(existing.get(), requestedOptions.reversalOfTransactionId());
            }
            return replay;
        }

        // Same key and body as TransactionService.reverseTransaction (Gateway Simulator posts its
        // withdrawal compensations this way so the two cannot double-refund): treat it as the
        // reversal of the original so the link is written atomically whichever side posts first.
        UUID derivedReversalOf = requestedOptions.reversalOfTransactionId() == null
                ? derivedReversalTarget(idempotencyKey, request) : null;
        final PostingOptions options = derivedReversalOf == null ? requestedOptions
                : new PostingOptions(requestedOptions.captureHoldId(), derivedReversalOf,
                        requestedOptions.refundOf(), requestedOptions.reference(),
                        requestedOptions.metadataJson(), requestedOptions.charge());

        Map<String, Account> byRef = accountRepository
                .lockAccountsByRefForUpdate(List.of(request.debitAccountRef(), request.creditAccountRef()))
                .stream()
                .collect(java.util.stream.Collectors.toMap(Account::getAccountRef, a -> a));
        if (options.refundOf() != null) {
            // A concurrent retry with the same key may have committed while this one waited for the
            // locks. Replay it here: the cap check below would otherwise count the winner against
            // its own retry and report a posted refund as refused.
            var committed = transactionRepository.findByIdempotencyKey(idempotencyKey);
            if (committed.isPresent()) {
                return replayOrConflict(committed.get(), requestHash, request, options);
            }
        }
        Account debitAccount = byRef.get(request.debitAccountRef());
        if (debitAccount == null) {
            throw new AccountNotFoundException(request.debitAccountRef());
        }
        Account creditAccount = byRef.get(request.creditAccountRef());
        if (creditAccount == null) {
            throw new AccountNotFoundException(request.creditAccountRef());
        }

        if (debitAccount.getStatus() != AccountStatus.ACTIVE || creditAccount.getStatus() != AccountStatus.ACTIVE) {
            throw new AccountNotActiveException("One or both accounts are not ACTIVE");
        }
        // Both entries are written in request.currency(), so it must be each account's own
        // currency: otherwise 100 USD debited would become 100 GBP credited with no FX (bug C2).
        // Checked under the row locks so it is evaluated against the committed account rows.
        if (!request.currency().equals(debitAccount.getCurrency())) {
            throw new CurrencyMismatchException(request.currency(), debitAccount.getAccountRef(),
                    debitAccount.getCurrency());
        }
        if (!request.currency().equals(creditAccount.getCurrency())) {
            throw new CurrencyMismatchException(request.currency(), creditAccount.getAccountRef(),
                    creditAccount.getCurrency());
        }
        // Refund cap and reversal rule. Lock order is always accounts (id order), then the original
        // charge row. Checked BEFORE the funds check: the revenue account is funds-checked, and an
        // over-cap refund or a blocked reversal must not surface as InsufficientFundsException.
        if (options.refundOf() != null) {
            ChargeRow charge = lockCharge(options.refundOf());
            if (charge == null || !"CHARGE".equals(charge.type()) || !"POSTED".equals(charge.status())
                    || charge.chargedMinor() == null
                    || request.amountMinor() > charge.chargedMinor() - charge.refundedMinor()) {
                throw new RefundCapExceededException(options.refundOf());
            }
        }
        if (options.reversalOfTransactionId() != null) {
            requireReversible(options.reversalOfTransactionId());
        }
        // Clearing accounts are the platform's internal netting/suspense mechanism, not real
        // funded accounts: e.g. leg 2 of a cross-currency transfer debits the destination-
        // currency FX clearing account, and the Gateway Simulator debits/credits an
        // external-clearing suspense account when posting deposits/withdrawals/reversals. Both
        // are expected to run negative by convention. This bypass is narrowly scoped to the
        // known clearing-account ref prefixes; ordinary accounts keep the check unchanged.
        // AccountService refuses to create accounts under either prefix, and TransactionController
        // refuses clearing refs from callers without X-Internal-Caller, so neither can be reached
        // by an end user over HTTP.
        boolean debitAccountAllowsNegativeBalance = isClearingAccount(debitAccount.getAccountRef());
        if (!debitAccountAllowsNegativeBalance) {
            // When this posting is a hold capture, the hold being captured is excluded from the
            // held balance -- otherwise the capture would be blocked by its own hold (bug C5).
            // Without a Holds Service nothing can be held, so the whole balance is available.
            long heldBalanceMinor = holdsEnabled
                    ? holdsServiceClient.getHeldBalance(debitAccount.getAccountRef(), options.captureHoldId())
                    : 0L;
            long availableBalanceMinor = debitAccount.getBalanceMinor() - heldBalanceMinor;
            if (request.amountMinor() > availableBalanceMinor) {
                throw new InsufficientFundsException(debitAccount.getAccountRef());
            }
        }

        UUID transactionId = UUID.randomUUID();
        Transaction transaction = new Transaction(transactionId, idempotencyKey, TransactionStatus.POSTED,
                request.transactionType(), request.description(), requestHash);
        if (options.reversalOfTransactionId() != null) {
            // Linked in the same DB transaction as the reversal's entries (bug M1): previously
            // the link and the original's REVERSED status were written in a second transaction,
            // so a crash in between left a posted reversal that was itself reversible.
            transaction.setReversalOfTransactionId(options.reversalOfTransactionId());
        }

        transactionRepository.saveAndFlush(transaction);

        // JdbcTemplate shares this transaction's connection; these columns are not JPA-mapped.
        // created_at is restamped with the database clock: the merchant report's hold-back compares it with
        // the database's now(), and the JVM's clock may differ.
        jdbc.update("UPDATE transactions SET reference = ?, metadata = ?::jsonb, charged_minor = ?, "
                        + "refund_of_transaction_id = ?, created_at = clock_timestamp() WHERE id = ?",
                options.reference(), options.metadataJson(),
                options.charge() ? request.amountMinor() : null, options.refundOf(), transactionId);
        if (options.refundOf() != null) {
            int updated = jdbc.update("UPDATE transactions SET refunded_minor = refunded_minor + ? "
                            + "WHERE id = ? AND refunded_minor + ? <= charged_minor",
                    request.amountMinor(), options.refundOf(), request.amountMinor());
            if (updated != 1) {
                throw new RefundCapExceededException(options.refundOf());
            }
        }

        if (options.reversalOfTransactionId() != null) {
            Transaction original = transactionRepository.findById(options.reversalOfTransactionId())
                    .orElseThrow(() -> new TransactionNotFoundException(options.reversalOfTransactionId()));
            original.markReversed();
            transactionRepository.save(original);
        }

        Entry debitEntry = new Entry(UUID.randomUUID(), transactionId, debitAccount.getId(),
                Direction.DEBIT, request.amountMinor(), request.currency());
        Entry creditEntry = new Entry(UUID.randomUUID(), transactionId, creditAccount.getId(),
                Direction.CREDIT, request.amountMinor(), request.currency());
        entryRepository.save(debitEntry);
        entryRepository.save(creditEntry);

        debitAccount.debit(request.amountMinor());
        creditAccount.credit(request.amountMinor());
        // Flushed (not just saved) so the @Version increment of this update is applied to the
        // entities before the outbox payload reads it.
        accountRepository.saveAndFlush(debitAccount);
        accountRepository.saveAndFlush(creditAccount);

        if (outboxEnabled) {
            String payload = buildOutboxPayload(transaction, debitAccount, creditAccount, request);
            outboxRepository.save(new OutboxEvent(UUID.randomUUID(), "TRANSACTION", transactionId,
                    "TRANSACTION_POSTED", payload));
        }

        return new TransactionResponse(transactionId, transaction.getStatus().name(),
                request.debitAccountRef(), request.creditAccountRef(),
                request.amountMinor(), request.currency(), false);
    }

    private void linkReversalIfUnlinked(Transaction reversal, UUID originalTransactionId) {
        if (reversal.getReversalOfTransactionId() != null) {
            return;
        }
        // No account locks are taken on this path, so locking only the charge row cannot deadlock.
        requireReversible(originalTransactionId);
        Transaction original = transactionRepository.findById(originalTransactionId)
                .orElseThrow(() -> new TransactionNotFoundException(originalTransactionId));
        reversal.setReversalOfTransactionId(originalTransactionId);
        transactionRepository.saveAndFlush(reversal);
        original.markReversed();
        transactionRepository.save(original);
    }

    private record ChargeRow(String status, String type, Long chargedMinor, long refundedMinor,
                             UUID refundOfTransactionId) {
    }

    /** Row-locks a transaction until commit and returns its committed refund state, or null. */
    private ChargeRow lockCharge(UUID transactionId) {
        return jdbc.query("SELECT status, transaction_type, charged_minor, refunded_minor, "
                        + "refund_of_transaction_id FROM transactions WHERE id = ? FOR UPDATE",
                rs -> rs.next()
                        ? new ChargeRow(rs.getString("status"), rs.getString("transaction_type"),
                                rs.getObject("charged_minor", Long.class), rs.getLong("refunded_minor"),
                                rs.getObject("refund_of_transaction_id", UUID.class))
                        : null,
                transactionId);
    }

    private void requireReversible(UUID originalTransactionId) {
        ChargeRow original = lockCharge(originalTransactionId);
        if (original == null) {
            throw new TransactionNotFoundException(originalTransactionId);
        }
        if (original.refundedMinor() != 0 || original.refundOfTransactionId() != null) {
            throw new ReversalBlockedException(originalTransactionId);
        }
    }

    /**
     * For an {@code admin-reversal-<originalId>} key (reserved for internal callers by
     * TransactionController), returns {@code originalId} when the request exactly mirrors the
     * original (refs swapped, same amount and currency) and the original is a not-yet-reversed,
     * non-reversal transaction; otherwise null and the posting is treated as an ordinary one.
     */
    private UUID derivedReversalTarget(String idempotencyKey, CreateTransactionRequest request) {
        if (!idempotencyKey.startsWith(TransactionService.ADMIN_REVERSAL_KEY_PREFIX)) {
            return null;
        }
        UUID originalId;
        try {
            originalId = UUID.fromString(idempotencyKey.substring(TransactionService.ADMIN_REVERSAL_KEY_PREFIX.length()));
        } catch (IllegalArgumentException notAUuid) {
            return null;
        }
        Transaction original = transactionRepository.findById(originalId).orElse(null);
        if (original == null || original.getReversalOfTransactionId() != null
                || original.getStatus() != TransactionStatus.POSTED) {
            return null;
        }
        List<Entry> entries = entryRepository.findByTransactionId(originalId);
        Entry debit = entries.stream().filter(e -> e.getDirection() == Direction.DEBIT).findFirst().orElse(null);
        Entry credit = entries.stream().filter(e -> e.getDirection() == Direction.CREDIT).findFirst().orElse(null);
        if (debit == null || credit == null) {
            return null;
        }
        String originalDebitRef = accountRepository.findById(debit.getAccountId()).map(Account::getAccountRef).orElse(null);
        String originalCreditRef = accountRepository.findById(credit.getAccountId()).map(Account::getAccountRef).orElse(null);
        boolean mirrors = request.debitAccountRef().equals(originalCreditRef)
                && request.creditAccountRef().equals(originalDebitRef)
                && request.amountMinor() == debit.getAmountMinor()
                && request.currency().equals(debit.getCurrency());
        return mirrors ? originalId : null;
    }

    /**
     * Not transactional itself: called both from within {@link #postInTransaction}'s
     * transaction (fast-path replay) and from {@link TransactionService#postTransaction}
     * after a lost race, outside any transaction (a plain read via
     * {@code transactionRepository.findByIdempotencyKey}, already committed, needs none).
     */
    TransactionResponse replayOrConflict(Transaction existing, String requestHash,
                                          CreateTransactionRequest request, PostingOptions options) {
        if (!matchesStoredHash(existing, requestHash, request)
                || !matchesStoredRefundTerms(existing.getId(), request, options)) {
            throw new IdempotencyConflictException(existing.getIdempotencyKey());
        }
        meterRegistry.counter("ledger.idempotency.replay").increment();
        return new TransactionResponse(existing.getId(), existing.getStatus().name(),
                request.debitAccountRef(), request.creditAccountRef(),
                request.amountMinor(), request.currency(), true);
    }

    /**
     * The request hash does not cover what a posting means for the refund cap. Replaying a refund
     * of another charge, or a plain posting as a charge or refund (or the reverse), would report
     * success while the cap was never counted, so the stored columns must match too.
     */
    private boolean matchesStoredRefundTerms(UUID transactionId, CreateTransactionRequest request,
                                             PostingOptions options) {
        Long chargedMinor = options.charge() ? request.amountMinor() : null;
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT refund_of_transaction_id IS NOT DISTINCT FROM ?::uuid "
                        + "AND charged_minor IS NOT DISTINCT FROM ?::bigint FROM transactions WHERE id = ?",
                Boolean.class, options.refundOf(), chargedMinor, transactionId));
    }

    /**
     * True when the stored request hash belongs to the same request: either it equals the
     * current (v2) hash, or the row predates v2 and stored the legacy hash, in which case the
     * stored transaction_type must also match (v1 did not hash it). See {@link IdempotencyHasher}.
     */
    private boolean matchesStoredHash(Transaction existing, String requestHash, CreateTransactionRequest request) {
        String stored = existing.getRequestPayloadHash();
        if (stored.equals(requestHash)) {
            return true;
        }
        String legacyHash = idempotencyHasher.legacyHash(request.debitAccountRef(), request.creditAccountRef(),
                request.amountMinor(), request.currency());
        return stored.equals(legacyHash) && Objects.equals(existing.getTransactionType(), request.transactionType());
    }

    private String buildOutboxPayload(Transaction transaction, Account debitAccount,
                                       Account creditAccount, CreateTransactionRequest request) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("transactionId", transaction.getId().toString());
            payload.put("idempotencyKey", transaction.getIdempotencyKey());
            payload.put("debitAccountRef", debitAccount.getAccountRef());
            payload.put("creditAccountRef", creditAccount.getAccountRef());
            payload.put("amountMinor", request.amountMinor());
            payload.put("currency", request.currency());
            payload.put("debitAccountBalanceAfter", debitAccount.getBalanceMinor());
            payload.put("creditAccountBalanceAfter", creditAccount.getBalanceMinor());
            // The accounts' @Version after this transaction's balance update (the entities were
            // flushed before this is called, so these are the values now in the rows). Hibernate
            // bumps it on every update of the account row, and balance updates happen only under
            // the row lock, so it increases strictly per account in commit order: consumers (e.g.
            // Holds Service's balance cache) can drop events older than what they have applied.
            payload.put("debitAccountVersion", debitAccount.getVersion());
            payload.put("creditAccountVersion", creditAccount.getVersion());
            payload.put("occurredAt", Instant.now().toString());
            payload.put("transactionType", transaction.getTransactionType());
            return objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize outbox payload", e);
        }
    }
}
