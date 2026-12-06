package com.ledger.ledgerservice.security;

import com.ledger.ledgerservice.repository.AccountRepository;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Ownership checks for {@link CallerContext}. INTERNAL and ADMIN callers are unrestricted; an
 * ordinary USER owns exactly the accounts whose {@code owner_username} equals their
 * {@code preferred_username}. Accounts with {@code owner_username IS NULL} (clearing / legacy)
 * are owned by nobody, so no USER ever passes these checks for them.
 *
 * <p>Callers turn a failed check into 404 for reads (so existence is not leaked) and 403 for
 * money movement.
 */
@Component
public class AccountAccessGuard {

    private final AccountRepository accountRepository;

    public AccountAccessGuard(AccountRepository accountRepository) {
        this.accountRepository = accountRepository;
    }

    /** True if the caller may see / act on the account. False for unknown refs (for a USER). */
    public boolean canAccessAccount(CallerContext caller, String accountRef) {
        if (caller.isUnrestricted()) {
            return true;
        }
        return accountRef != null && accountRepository.existsByAccountRefAndOwnerUsername(accountRef, caller.username());
    }

    /** True if the caller may see the wallet group: a USER must own at least one account in it. */
    public boolean canAccessWalletGroup(CallerContext caller, UUID groupId) {
        if (caller.isUnrestricted()) {
            return true;
        }
        return accountRepository.existsByAccountGroupIdAndOwnerUsername(groupId, caller.username());
    }

    /**
     * Whether the caller may put a new account into {@code groupId}. A USER may use a fresh
     * (unused) group id or one in which they already own an account, so they cannot attach an
     * account to someone else's wallet.
     */
    public boolean canAttachToWalletGroup(CallerContext caller, UUID groupId) {
        if (caller.isUnrestricted() || groupId == null) {
            return true;
        }
        return !accountRepository.existsByAccountGroupId(groupId)
                || accountRepository.existsByAccountGroupIdAndOwnerUsername(groupId, caller.username());
    }
}
