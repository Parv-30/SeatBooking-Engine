package com.ledger.gatewaysimulator.service;

import com.ledger.gatewaysimulator.domain.ExternalWithdrawal;
import com.ledger.gatewaysimulator.messaging.ProcessedEventGate;
import com.ledger.gatewaysimulator.repository.ExternalWithdrawalRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
public class WithdrawalSubmissionService {

    private static final Logger log = LoggerFactory.getLogger(WithdrawalSubmissionService.class);

    private final ExternalWithdrawalRepository withdrawalRepository;
    private final ProcessedEventGate processedEventGate;

    public WithdrawalSubmissionService(ExternalWithdrawalRepository withdrawalRepository,
                                       ProcessedEventGate processedEventGate) {
        this.withdrawalRepository = withdrawalRepository;
        this.processedEventGate = processedEventGate;
    }

    /**
     * H9: records the {@code processed_events} dedup row and the {@code external_withdrawals} row in
     * ONE transaction. If anything fails, both roll back, so the redelivered message is processed
     * again rather than being mistaken for a duplicate.
     *
     * @return true if this delivery created the withdrawal, false if it was a duplicate
     */
    @Transactional
    public boolean submitIfNew(UUID eventId, UUID sourceTransactionId, String accountRef,
                               String clearingAccountRef, long amountMinor, String currency) {
        if (!processedEventGate.markProcessedIfNew(eventId)) {
            return false;
        }
        if (withdrawalRepository.findBySourceTransactionId(sourceTransactionId).isPresent()) {
            // Same ledger transaction re-published under a different outbox event id.
            log.warn("Withdrawal for source transaction {} already exists; event {} treated as duplicate",
                    sourceTransactionId, eventId);
            return false;
        }
        ExternalWithdrawal withdrawal = new ExternalWithdrawal(
                UUID.randomUUID(), sourceTransactionId, accountRef, clearingAccountRef, amountMinor, currency);
        withdrawalRepository.saveAndFlush(withdrawal);
        submitToSimulatedRail(withdrawal);
        return true;
    }

    /**
     * Stands in for a real payment rail's submission call. No real external call, no
     * synchronous outcome — resolution always arrives later via the confirm endpoint
     * or the timeout sweep, never from this method.
     */
    private void submitToSimulatedRail(ExternalWithdrawal withdrawal) {
        log.info("Submitted withdrawal {} for account {} ({} {}) to simulated rail",
                withdrawal.getId(), withdrawal.getAccountRef(), withdrawal.getAmountMinor(), withdrawal.getCurrency());
    }
}
