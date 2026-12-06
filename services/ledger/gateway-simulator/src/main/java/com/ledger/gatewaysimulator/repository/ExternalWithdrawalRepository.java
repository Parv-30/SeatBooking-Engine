package com.ledger.gatewaysimulator.repository;

import com.ledger.gatewaysimulator.domain.ExternalWithdrawal;
import com.ledger.gatewaysimulator.domain.WithdrawalStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ExternalWithdrawalRepository extends JpaRepository<ExternalWithdrawal, UUID> {
    Optional<ExternalWithdrawal> findBySourceTransactionId(UUID sourceTransactionId);

    List<ExternalWithdrawal> findByStatusAndSubmittedAtBefore(WithdrawalStatus status, Instant cutoff);

    /** Row lock for every state transition (C6, C7, M22). Must be called inside a transaction. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select w from ExternalWithdrawal w where w.id = :id")
    Optional<ExternalWithdrawal> findByIdForUpdate(@Param("id") UUID id);

    @Query("select w.id from ExternalWithdrawal w where w.status = :status and w.submittedAt < :cutoff")
    List<UUID> findIdsByStatusAndSubmittedAtBefore(@Param("status") WithdrawalStatus status,
                                                    @Param("cutoff") Instant cutoff);

    @Query("select w.id from ExternalWithdrawal w where w.reversalTransactionId is null and w.status in :statuses")
    List<UUID> findIdsByStatusInAndReversalTransactionIdIsNull(@Param("statuses") Collection<WithdrawalStatus> statuses);

    /** FAILED / TIMED_OUT rows whose reversal was never posted (e.g. the ledger was down) (C6). */
    default List<UUID> findIdsAwaitingReversal() {
        return findIdsByStatusInAndReversalTransactionIdIsNull(
                List.of(WithdrawalStatus.FAILED, WithdrawalStatus.TIMED_OUT));
    }
}
