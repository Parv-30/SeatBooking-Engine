package com.ledger.ledgerservice.service;

import com.ledger.ledgerservice.api.dto.AccountLookupResponse;
import com.ledger.ledgerservice.api.dto.AccountResponse;
import com.ledger.ledgerservice.api.dto.CreateAccountRequest;
import com.ledger.ledgerservice.domain.Account;
import com.ledger.ledgerservice.domain.AccountStatus;
import com.ledger.ledgerservice.repository.AccountRepository;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;

@Service
public class AccountService {

    /**
     * Refs that collide with a literal path segment ({@code GET /accounts/mine},
     * {@code POST /accounts/onboarding}): {@code mine} could never be fetched by
     * {@code GET /accounts/{accountRef}}, and both are kept free so those URLs stay unambiguous.
     */
    static final java.util.Set<String> RESERVED_ACCOUNT_REFS = java.util.Set.of("mine", "onboarding");

    /** Merchant revenue accounts are created by migrations only. */
    private static final String MERCHANT_PREFIX = "merchant-";

    /** True for a ref that no client may create. */
    static boolean isReservedRef(String accountRef) {
        return TransactionPoster.isClearingAccount(accountRef) || accountRef.startsWith(MERCHANT_PREFIX)
                || RESERVED_ACCOUNT_REFS.contains(accountRef);
    }

    private final AccountRepository accountRepository;

    public AccountService(AccountRepository accountRepository) {
        this.accountRepository = accountRepository;
    }

    /**
     * Creates a customer wallet account.
     *
     * <p>Account refs recognized by {@link TransactionPoster#isClearingAccount(String)} are
     * refused: this covers both the {@code fx-clearing-} prefix and the {@code external-clearing-}
     * prefix. {@code TransactionPoster} grants accounts under either prefix an unlimited-overdraft
     * privilege (they are the platform's internal netting/suspense accounts and are expected to
     * run negative). Since this endpoint is customer-facing and the ref is entirely client-chosen,
     * without this guard any authenticated caller could create {@code fx-clearing-<anything>} or
     * {@code external-clearing-<anything>} and then mint money by debiting it arbitrarily far
     * below zero -- a transfer that would still satisfy the zero-sum double-entry invariant and so
     * would not surface as a reconciliation anomaly. The prefix match is case-sensitive, matching
     * the bypass check.
     */
    public AccountResponse createAccount(CreateAccountRequest request) {
        return createAccount(request, request.ownerUsername());
    }

    /**
     * As {@link #createAccount(CreateAccountRequest)} but with an explicit owner (the
     * request's {@code ownerUsername} is ignored). AccountController decides the owner from the
     * caller: an ordinary user always owns what they create.
     */
    public AccountResponse createAccount(CreateAccountRequest request, String ownerUsername) {
        if (request.accountRef() != null && isReservedRef(request.accountRef())) {
            throw new ReservedAccountRefException(request.accountRef());
        }
        String owner = ownerUsername == null || ownerUsername.isBlank() ? null : ownerUsername;

        if (accountRepository.findByAccountRef(request.accountRef()).isPresent()) {
            throw new AccountRefAlreadyExistsException(request.accountRef());
        }

        UUID groupId = request.accountGroupId() != null ? request.accountGroupId() : UUID.randomUUID();
        Account account = new Account(UUID.randomUUID(), request.accountRef(), null,
                request.currency(), 0L, AccountStatus.ACTIVE, groupId, owner);

        try {
            accountRepository.saveAndFlush(account);
        } catch (DataIntegrityViolationException raceLost) {
            throw new AccountRefAlreadyExistsException(request.accountRef());
        }

        return toResponse(account);
    }

    public List<AccountResponse> listWalletAccounts(UUID groupId) {
        return accountRepository.findByAccountGroupId(groupId).stream()
                .map(this::toResponse)
                .toList();
    }

    /** Accounts in the wallet group that {@code ownerUsername} owns (a USER's view of a wallet). */
    public List<AccountResponse> listWalletAccountsOwnedBy(UUID groupId, String ownerUsername) {
        return accountRepository.findByAccountGroupId(groupId).stream()
                .filter(a -> ownerUsername.equals(a.getOwnerUsername()))
                .map(this::toResponse)
                .toList();
    }

    /** {@code GET /accounts/mine}: every account owned by {@code ownerUsername}, by ref. */
    public List<AccountResponse> listAccountsOwnedBy(String ownerUsername) {
        return accountRepository.findByOwnerUsernameOrderByAccountRefAsc(ownerUsername).stream()
                .map(this::toResponse)
                .toList();
    }

    public List<AccountResponse> listAccounts(String accountRefFilter, String statusFilter) {
        List<Account> accounts;
        AccountStatus status = statusFilter == null ? null : parseStatus(statusFilter);
        if (accountRefFilter != null && status != null) {
            accounts = accountRepository.findByAccountRefContainingIgnoreCaseAndStatus(accountRefFilter, status);
        } else if (accountRefFilter != null) {
            accounts = accountRepository.findByAccountRefContainingIgnoreCase(accountRefFilter);
        } else if (status != null) {
            accounts = accountRepository.findByStatus(status);
        } else {
            accounts = accountRepository.findAll();
        }
        return accounts.stream().map(this::toResponse).toList();
    }

    /** An unknown status used to surface as an IllegalArgumentException (500); now 400. */
    private static AccountStatus parseStatus(String statusFilter) {
        try {
            return AccountStatus.valueOf(statusFilter);
        } catch (IllegalArgumentException e) {
            throw new InvalidRequestException("Unknown status filter: " + statusFilter);
        }
    }

    public AccountResponse getAccount(String accountRef) {
        Account account = accountRepository.findByAccountRef(accountRef)
                .orElseThrow(() -> new AccountNotFoundException(accountRef));
        return toResponse(account);
    }

    /**
     * Minimal existence + currency check. Clearing accounts are
     * hidden from ordinary users ({@code includeClearing=false}) so they are never offered as a
     * destination; they answer 404 exactly like a missing ref.
     */
    public AccountLookupResponse lookup(String accountRef, boolean includeClearing) {
        Account account = accountRepository.findByAccountRef(accountRef)
                .filter(a -> includeClearing || !TransactionPoster.isClearingAccount(a.getAccountRef()))
                .orElseThrow(() -> new AccountNotFoundException(accountRef));
        return new AccountLookupResponse(account.getAccountRef(), account.getCurrency());
    }

    private AccountResponse toResponse(Account account) {
        return new AccountResponse(account.getAccountRef(), account.getCurrency(),
                account.getBalanceMinor(), account.getStatus().name(), account.getAccountGroupId(),
                account.getOwnerUsername());
    }
}
