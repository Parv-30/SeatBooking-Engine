package com.ledger.gatewaysimulator.service;

import com.ledger.gatewaysimulator.domain.ExternalWithdrawal;
import com.ledger.gatewaysimulator.domain.WithdrawalStatus;
import com.ledger.gatewaysimulator.repository.ExternalWithdrawalRepository;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Two phases per run (C6):
 * <ol>
 *   <li><b>Time out</b>: every SUBMITTED row older than the timeout is re-read under a
 *       PESSIMISTIC_WRITE lock and, if still SUBMITTED, marked TIMED_OUT in its own committed
 *       transaction. {@code gateway_sim.withdrawal.timeout} is incremented only for rows actually
 *       transitioned (not for rows a racing confirm resolved first).</li>
 *   <li><b>Reverse</b>: every FAILED / TIMED_OUT row with {@code reversal_transaction_id IS NULL} --
 *       including rows whose reversal failed on an earlier run or in a confirm call -- gets its
 *       reversal (re-)attempted via {@link WithdrawalReversalService}.</li>
 * </ol>
 * Each row is handled in its own try/catch, so one failing row does not block the rest; a row whose
 * reversal fails stays pending and is retried next run. Transactions are explicit
 * ({@link TransactionTemplate}), so nothing depends on proxy-based {@code @Transactional}
 * self-invocation.
 */
@Component
@ConditionalOnProperty(name = "sim.legacy.enabled", havingValue = "true", matchIfMissing = true)
public class WithdrawalTimeoutSweep {

    private static final Logger log = LoggerFactory.getLogger(WithdrawalTimeoutSweep.class);

    private final ExternalWithdrawalRepository withdrawalRepository;
    private final WithdrawalReversalService reversalService;
    private final MeterRegistry meterRegistry;
    private final TransactionTemplate transactionTemplate;
    private final long timeoutSeconds;

    public WithdrawalTimeoutSweep(ExternalWithdrawalRepository withdrawalRepository,
                                   WithdrawalReversalService reversalService,
                                   MeterRegistry meterRegistry,
                                   PlatformTransactionManager transactionManager,
                                   @Value("${gateway-sim.withdrawal-timeout-seconds:60}") long timeoutSeconds) {
        this.withdrawalRepository = withdrawalRepository;
        this.reversalService = reversalService;
        this.meterRegistry = meterRegistry;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.timeoutSeconds = timeoutSeconds;
    }

    @Scheduled(fixedDelayString = "${gateway-sim.withdrawal-sweep.interval-ms:15000}")
    public void run() {
        timeOutStuckWithdrawals();
        retryPendingReversals();
    }

    private void timeOutStuckWithdrawals() {
        Instant cutoff = Instant.now().minusSeconds(timeoutSeconds);
        List<UUID> stuck = withdrawalRepository.findIdsByStatusAndSubmittedAtBefore(WithdrawalStatus.SUBMITTED, cutoff);
        for (UUID withdrawalId : stuck) {
            try {
                if (markTimedOut(withdrawalId)) {
                    meterRegistry.counter("gateway_sim.withdrawal.timeout").increment();
                }
            } catch (Exception e) {
                log.error("Failed to time out withdrawal {}: {}", withdrawalId, e.getMessage(), e);
            }
        }
    }

    private void retryPendingReversals() {
        for (UUID withdrawalId : withdrawalRepository.findIdsAwaitingReversal()) {
            try {
                reversalService.reverseIfPending(withdrawalId);
            } catch (Exception e) {
                meterRegistry.counter("gateway_sim.withdrawal.reversal_failure").increment();
                log.error("Reversal of withdrawal {} failed; will retry on the next sweep: {}",
                        withdrawalId, e.getMessage(), e);
            }
        }
    }

    /** @return true only if this call moved the row from SUBMITTED to TIMED_OUT. */
    private boolean markTimedOut(UUID withdrawalId) {
        Boolean transitioned = transactionTemplate.execute(status -> {
            ExternalWithdrawal withdrawal = withdrawalRepository.findByIdForUpdate(withdrawalId).orElse(null);
            if (withdrawal == null || withdrawal.getStatus() != WithdrawalStatus.SUBMITTED) {
                return false; // resolved by a racing confirm between the query and the lock
            }
            withdrawal.markTimedOut();
            withdrawalRepository.save(withdrawal);
            return true;
        });
        return Boolean.TRUE.equals(transitioned);
    }
}
