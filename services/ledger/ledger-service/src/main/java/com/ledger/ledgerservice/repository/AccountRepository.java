package com.ledger.ledgerservice.repository;

import com.ledger.ledgerservice.domain.Account;
import com.ledger.ledgerservice.domain.AccountStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface AccountRepository extends JpaRepository<Account, UUID> {

    Optional<Account> findByAccountRef(String accountRef);

    List<Account> findByAccountGroupId(UUID accountGroupId);

    List<Account> findByAccountRefContainingIgnoreCaseAndStatus(String accountRefPart, AccountStatus status);

    List<Account> findByAccountRefContainingIgnoreCase(String accountRefPart);

    List<Account> findByStatus(AccountStatus status);

    List<Account> findByOwnerUsernameOrderByAccountRefAsc(String ownerUsername);

    boolean existsByAccountRefAndOwnerUsername(String accountRef, String ownerUsername);

    boolean existsByAccountGroupIdAndOwnerUsername(UUID accountGroupId, String ownerUsername);

    boolean existsByAccountGroupId(UUID accountGroupId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT a FROM Account a WHERE a.id IN :ids ORDER BY a.id ASC")
    List<Account> lockAccountsForUpdate(@Param("ids") List<UUID> ids);

    /**
     * Locks accounts by ref ({@code SELECT ... FOR UPDATE}, rows locked in id order so two
     * transfers touching the same pair of accounts can never deadlock). Used by
     * {@code TransactionPoster} INSTEAD of loading the accounts first and then upgrading the lock:
     * the entities are hydrated by this locking read itself, so their {@code @Version} is the
     * committed value seen after the lock is granted. Pre-loading them unlocked and then locking
     * made Hibernate compare the stale in-memory version against the row re-read under the lock
     * and throw {@code ObjectOptimisticLockingFailureException} whenever another transfer on the
     * same account committed in between (bug H1). Callers must not have loaded these accounts
     * earlier in the same persistence context.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT a FROM Account a WHERE a.accountRef IN :refs ORDER BY a.id ASC")
    List<Account> lockAccountsByRefForUpdate(@Param("refs") List<String> refs);
}
