package com.ledger.ledgerservice.service;

import com.ledger.ledgerservice.api.dto.AccountResponse;
import com.ledger.ledgerservice.api.dto.CreateAccountRequest;
import com.ledger.ledgerservice.api.dto.CreateTransactionRequest;
import com.ledger.ledgerservice.domain.Account;
import com.ledger.ledgerservice.domain.AccountStatus;
import com.ledger.ledgerservice.repository.AccountRepository;
import com.ledger.ledgerservice.repository.EntryRepository;
import com.ledger.ledgerservice.repository.TransactionRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * First-login onboarding: open the caller's first account and pay the one-time welcome deposit.
 *
 * <p>Two steps. (1) Under a per-username Postgres advisory lock, in one short transaction:
 * create the caller's first account, or -- to repair a crash between the steps -- reuse it when it
 * is their ONLY account, is ACTIVE and has never been in a ledger transaction. Anyone else who
 * already owns an account (several accounts, a non-active one, or one that has moved money) is
 * already onboarded and gets no welcome deposit. The lock serializes concurrent
 * onboardings of the same person (double-click, retries, different currencies), so they can
 * never open two accounts. (2) After that commits, post the welcome deposit through
 * TransactionService (its own transaction boundary, outbox and race handling) with the
 * idempotency key {@link #welcomeKey(String)}, which guarantees at most one welcome deposit per
 * person. A crash between the steps is repaired by calling again.
 */
@Service
public class OnboardingService {

    public static final String WELCOME_KEY_PREFIX = "welcome-";
    static final Set<String> SUPPORTED_CURRENCIES = Set.of("USD", "EUR", "GBP");
    private static final int MAX_BASE_LENGTH = 120; // leaves room for "-NN" under VARCHAR(128)
    private static final int MAX_ALLOCATION_ATTEMPTS = 3;
    private static final int MAX_IDEMPOTENCY_KEY_LENGTH = 255; // transactions.idempotency_key VARCHAR(255)

    private final AccountService accountService;
    private final TransactionService transactionService;
    private final AccountRepository accountRepository;
    private final TransactionRepository transactionRepository;
    private final EntryRepository entryRepository;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final long welcomeDepositMinor;

    public OnboardingService(AccountService accountService, TransactionService transactionService,
                             AccountRepository accountRepository, TransactionRepository transactionRepository,
                             EntryRepository entryRepository, JdbcTemplate jdbcTemplate, PlatformTransactionManager transactionManager,
                             @Value("${ledger.onboarding.welcome-deposit-minor:100000}") long welcomeDepositMinor) {
        this.accountService = accountService;
        this.transactionService = transactionService;
        this.accountRepository = accountRepository;
        this.transactionRepository = transactionRepository;
        this.entryRepository = entryRepository;
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.welcomeDepositMinor = welcomeDepositMinor;
    }

    public AccountResponse onboard(String username, String currency) {
        if (!SUPPORTED_CURRENCIES.contains(currency)
                || accountRepository.findByAccountRef("external-clearing-" + currency).isEmpty()) {
            throw new InvalidRequestException("Unsupported currency: " + currency);
        }
        String welcomeKey = welcomeKey(username);
        if (transactionRepository.findByIdempotencyKey(welcomeKey).isPresent()) {
            throw new AlreadyOnboardedException();
        }

        Account target = firstAccountOf(username, currency);

        if (welcomeDepositMinor <= 0) {
            return accountService.getAccount(target.getAccountRef()); // welcome deposit disabled
        }
        try {
            transactionService.postTransaction(new CreateTransactionRequest(
                    "external-clearing-" + target.getCurrency(), target.getAccountRef(), welcomeDepositMinor,
                    target.getCurrency(), "Welcome deposit", "DEPOSIT_EXTERNAL"), welcomeKey);
        } catch (IdempotencyConflictException alreadyPaid) {
            // A concurrent onboarding paid the welcome deposit with a different payload.
            throw new AlreadyOnboardedException();
        }

        return accountService.getAccount(target.getAccountRef());
    }

    /**
     * {@code welcome-<username>}, or {@code welcome-<sha-256 hex of username>} when that would not
     * fit the idempotency-key column. Either way it keeps the reserved {@code welcome-} prefix.
     */
    public static String welcomeKey(String username) {
        String plain = WELCOME_KEY_PREFIX + username;
        if (plain.length() <= MAX_IDEMPOTENCY_KEY_LENGTH) {
            return plain;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(username.getBytes(StandardCharsets.UTF_8));
            return WELCOME_KEY_PREFIX + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    /**
     * The account to pay the welcome deposit into: a new first account when the caller owns none,
     * or (crash recovery) their only account if it is ACTIVE and has no ledger entries; otherwise
     * {@link AlreadyOnboardedException}. Runs under
     * {@code pg_advisory_xact_lock(hashtext(username))}, released when the transaction ends.
     * Losing a ref race to a different user rolls the transaction back, so it is retried whole.
     */
    private Account firstAccountOf(String username, String currency) {
        for (int attempt = 1; ; attempt++) {
            try {
                return transactionTemplate.execute(status -> {
                    jdbcTemplate.query("SELECT pg_advisory_xact_lock(hashtext(?))", rs -> null, username);
                    List<Account> owned = accountRepository.findByOwnerUsernameOrderByAccountRefAsc(username);
                    if (owned.isEmpty()) {
                        return createFirstAccount(username, currency);
                    }
                    Account only = owned.get(0);
                    if (owned.size() == 1 && only.getStatus() == AccountStatus.ACTIVE
                            && !entryRepository.existsByAccountId(only.getId())) {
                        return only;
                    }
                    throw new AlreadyOnboardedException();
                });
            } catch (AccountRefAlreadyExistsException refTakenByOtherUser) {
                if (attempt >= MAX_ALLOCATION_ATTEMPTS) {
                    throw new InvalidRequestException("Could not allocate an account ref for " + username);
                }
            }
        }
    }

    /** Called inside the locked transaction; AccountService joins it (no own boundary). */
    private Account createFirstAccount(String username, String currency) {
        String base = baseRef(username, currency);
        for (int n = 1; n < 100; n++) {
            String ref = n == 1 ? base : base + "-" + n;
            Optional<Account> existing = accountRepository.findByAccountRef(ref);
            if (existing.isPresent()) {
                if (username.equals(existing.get().getOwnerUsername())) {
                    return existing.get();
                }
                continue; // someone else's ref: try the next suffix
            }
            accountService.createAccount(new CreateAccountRequest(ref, currency, null), username);
            return accountRepository.findByAccountRef(ref).orElseThrow();
        }
        throw new InvalidRequestException("Could not allocate an account ref for " + username);
    }

    /** {@code <sanitized-username>-<ccy>}: lowercase, only [a-z0-9-], never a clearing/reserved ref. */
    public static String baseRef(String username, String currency) {
        String cleaned = username.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9-]", "-");
        if (cleaned.length() > MAX_BASE_LENGTH - 4) {
            cleaned = cleaned.substring(0, MAX_BASE_LENGTH - 4);
        }
        String ref = cleaned + "-" + currency.toLowerCase(Locale.ROOT);
        if (TransactionPoster.isClearingAccount(ref) || AccountService.RESERVED_ACCOUNT_REFS.contains(ref)) {
            ref = "u-" + ref;
        }
        return ref;
    }
}
