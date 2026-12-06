package com.ledger.ledgerservice.api;

import com.ledger.ledgerservice.api.dto.AccountLookupResponse;
import com.ledger.ledgerservice.api.dto.AccountResponse;
import com.ledger.ledgerservice.api.dto.CreateAccountRequest;
import com.ledger.ledgerservice.api.dto.OnboardingRequest;
import com.ledger.ledgerservice.security.AccessForbiddenException;
import com.ledger.ledgerservice.security.AccountAccessGuard;
import com.ledger.ledgerservice.security.CallerContext;
import com.ledger.ledgerservice.service.AccountNotFoundException;
import com.ledger.ledgerservice.service.AccountService;
import com.ledger.ledgerservice.service.InvalidRequestException;
import com.ledger.ledgerservice.service.OnboardingService;
import com.ledger.ledgerservice.service.WalletNotFoundException;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

/**
 * Account endpoints with ownership scoping (see {@link CallerContext}): INTERNAL (no
 * Authorization header) and ADMIN are unrestricted; an ordinary USER only sees accounts whose
 * owner is their {@code preferred_username}. Reads of something a USER does not own answer 404,
 * exactly like a missing account, so existence is not leaked.
 */
@RestController
public class AccountController {

    private final AccountService accountService;
    private final AccountAccessGuard accessGuard;
    private final OnboardingService onboardingService;

    public AccountController(AccountService accountService, AccountAccessGuard accessGuard,
                             OnboardingService onboardingService) {
        this.accountService = accountService;
        this.accessGuard = accessGuard;
        this.onboardingService = onboardingService;
    }

    /**
     * USER: the caller becomes the owner (any {@code ownerUsername} in the body is ignored) and
     * {@code accountGroupId} must be unused or one of the caller's own wallet groups (else 403).
     * ADMIN / INTERNAL: the optional {@code ownerUsername} is used as given.
     */
    @PostMapping("/accounts")
    public ResponseEntity<AccountResponse> create(@Valid @RequestBody CreateAccountRequest request,
                                                  CallerContext caller) {
        String owner = request.ownerUsername();
        if (caller.isRestrictedUser()) {
            owner = caller.username();
            if (!accessGuard.canAttachToWalletGroup(caller, request.accountGroupId())) {
                throw new AccessForbiddenException("You can only add accounts to your own wallet group");
            }
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(accountService.createAccount(request, owner));
    }

    /** First login: open the caller's first account and pay the one-time welcome deposit. */
    @PostMapping("/accounts/onboarding")
    public ResponseEntity<AccountResponse> onboard(@Valid @RequestBody OnboardingRequest request, CallerContext caller) {
        if (caller.isInternal()) {
            throw new InvalidRequestException("Onboarding requires an authenticated user (Authorization: Bearer token)");
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(onboardingService.onboard(caller.username(), request.currency()));
    }

    @GetMapping("/wallets/{groupId}/accounts")
    public ResponseEntity<List<AccountResponse>> listWalletAccounts(@PathVariable("groupId") UUID groupId,
                                                                    CallerContext caller) {
        if (caller.isRestrictedUser()) {
            if (!accessGuard.canAccessWalletGroup(caller, groupId)) {
                throw new WalletNotFoundException(groupId);
            }
            return ResponseEntity.ok(accountService.listWalletAccountsOwnedBy(groupId, caller.username()));
        }
        return ResponseEntity.ok(accountService.listWalletAccounts(groupId));
    }

    /** All accounts (with optional filters): ADMIN / INTERNAL only, USER -> 403. */
    @GetMapping("/accounts")
    public ResponseEntity<List<AccountResponse>> list(
            @RequestParam(value = "accountRef", required = false) String accountRef,
            @RequestParam(value = "status", required = false) String status,
            CallerContext caller) {
        if (caller.isRestrictedUser()) {
            throw new AccessForbiddenException("Listing all accounts requires the admin role");
        }
        return ResponseEntity.ok(accountService.listAccounts(accountRef, status));
    }

    /**
     * The authenticated caller's own accounts. A literal segment, so Spring MVC matches it ahead
     * of {@code /accounts/{accountRef}} ("mine" is a reserved ref in AccountService).
     * INTERNAL callers have no identity -> 400.
     */
    @GetMapping("/accounts/mine")
    public ResponseEntity<List<AccountResponse>> mine(CallerContext caller) {
        if (caller.isInternal()) {
            throw new InvalidRequestException("/accounts/mine requires an authenticated user (Authorization: Bearer token)");
        }
        return ResponseEntity.ok(accountService.listAccountsOwnedBy(caller.username()));
    }

    @GetMapping("/accounts/{accountRef}")
    public ResponseEntity<AccountResponse> get(@PathVariable("accountRef") String accountRef,
                                               CallerContext caller) {
        if (!accessGuard.canAccessAccount(caller, accountRef)) {
            throw new AccountNotFoundException(accountRef);
        }
        return ResponseEntity.ok(accountService.getAccount(accountRef));
    }

    /** Any caller: confirms a destination exists and gives its currency. USER callers never see clearing accounts. */
    @GetMapping("/accounts/{accountRef}/lookup")
    public ResponseEntity<AccountLookupResponse> lookup(@PathVariable("accountRef") String accountRef,
                                                        CallerContext caller) {
        return ResponseEntity.ok(accountService.lookup(accountRef, caller.isUnrestricted()));
    }
}
