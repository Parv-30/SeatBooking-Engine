package com.ledger.gatewaysimulator.repository;

import com.ledger.gatewaysimulator.domain.ExternalDeposit;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

public interface ExternalDepositRepository extends JpaRepository<ExternalDeposit, UUID> {
    Optional<ExternalDeposit> findByExternalReference(String externalReference);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select d from ExternalDeposit d where d.externalReference = :ref")
    Optional<ExternalDeposit> findByExternalReferenceForUpdate(@Param("ref") String externalReference);
}
