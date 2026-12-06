package com.ledger.gatewaysimulator.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ledger.gatewaysimulator.api.dto.DepositResponse;
import com.ledger.gatewaysimulator.api.dto.DepositWebhookRequest;
import com.ledger.gatewaysimulator.domain.DepositStatus;
import com.ledger.gatewaysimulator.domain.ExternalDeposit;
import com.ledger.gatewaysimulator.ledger.LedgerRejectedException;
import com.ledger.gatewaysimulator.ledger.LedgerServiceUnavailableException;
import com.ledger.gatewaysimulator.ledger.LedgerTransactionClient;
import com.ledger.gatewaysimulator.repository.ExternalDepositRepository;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

/**
 * Handles inbound deposit webhook delivery.
 *
 * <ol>
 *   <li><b>Record (own transaction, committed before any HTTP call -- M21).</b> Atomically upsert
 *       {@code webhook_dedup} ({@code INSERT ... ON CONFLICT DO UPDATE ... RETURNING webhook_count},
 *       so concurrent duplicates never collide on the primary key -- M20). On first delivery insert
 *       the {@code external_deposits} row as RECEIVED in the same transaction.</li>
 *   <li><b>Short-circuit</b> a redelivery whose deposit is already CREDITED or REJECTED.</li>
 *   <li><b>Credit</b> via Ledger Service, outside any DB transaction, with the deterministic
 *       Idempotency-Key {@code external-deposit-{externalReference}}.</li>
 *   <li><b>Resolve (own transaction, row locked)</b> -- H14:
 *     <ul>
 *       <li>success: CREDITED;</li>
 *       <li>definitive ledger rejection (400/403/404/409/422): REJECTED;</li>
 *       <li>anything transient (5xx, I/O, timeout): the row stays RECEIVED and
 *           {@link LedgerServiceUnavailableException} propagates (503), so the rail retries. The
 *           retry finds the RECEIVED row and re-attempts the credit with the same key, which the
 *           ledger replays if the earlier attempt actually committed.</li>
 *     </ul></li>
 * </ol>
 */
@Service
public class DepositService {

    private static final Logger log = LoggerFactory.getLogger(DepositService.class);

    private static final String EXTERNAL_CLEARING_PREFIX = "external-clearing-";

    private static final String UPSERT_DEDUP_SQL =
            "INSERT INTO webhook_dedup (external_reference, webhook_count, first_seen_at, last_seen_at) "
                    + "VALUES (?, 1, now(), now()) "
                    + "ON CONFLICT (external_reference) DO UPDATE "
                    + "SET webhook_count = webhook_dedup.webhook_count + 1, last_seen_at = now() "
                    + "RETURNING webhook_count";

    private final ExternalDepositRepository depositRepository;
    private final JdbcTemplate jdbcTemplate;
    private final LedgerTransactionClient ledgerTransactionClient;
    private final MeterRegistry meterRegistry;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;

    public DepositService(ExternalDepositRepository depositRepository,
                          JdbcTemplate jdbcTemplate,
                          LedgerTransactionClient ledgerTransactionClient,
                          MeterRegistry meterRegistry,
                          ObjectMapper objectMapper,
                          PlatformTransactionManager transactionManager) {
        this.depositRepository = depositRepository;
        this.jdbcTemplate = jdbcTemplate;
        this.ledgerTransactionClient = ledgerTransactionClient;
        this.meterRegistry = meterRegistry;
        this.objectMapper = objectMapper;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    /**
     * @return the deposit's state: CREDITED or REJECTED
     * @throws LedgerServiceUnavailableException if the ledger could not give a definitive answer;
     *         the deposit stays RECEIVED and a redelivery retries it
     */
    public DepositResponse handleWebhook(DepositWebhookRequest request) {
        ExternalDeposit recorded = transactionTemplate.execute(status -> recordDelivery(request));
        if (recorded.getStatus() != DepositStatus.RECEIVED) {
            return toResponse(recorded);
        }

        UUID transactionId;
        try {
            transactionId = ledgerTransactionClient.postTransaction(
                    EXTERNAL_CLEARING_PREFIX + recorded.getCurrency(), recorded.getAccountRef(),
                    recorded.getAmountMinor(), recorded.getCurrency(), "simulated external deposit",
                    "external-deposit-" + recorded.getExternalReference());
        } catch (LedgerRejectedException rejected) {
            log.warn("Ledger rejected deposit {} with HTTP {}: {}", recorded.getExternalReference(),
                    rejected.getStatusCode(), rejected.getResponseBody());
            return toResponse(resolve(recorded.getExternalReference(), null));
        } catch (LedgerServiceUnavailableException unavailable) {
            meterRegistry.counter("gateway_sim.deposit.ledger_unavailable").increment();
            throw unavailable;
        }
        return toResponse(resolve(recorded.getExternalReference(), transactionId));
    }

    private ExternalDeposit recordDelivery(DepositWebhookRequest request) {
        Integer webhookCount = jdbcTemplate.queryForObject(UPSERT_DEDUP_SQL, Integer.class, request.externalReference());
        if (webhookCount != null && webhookCount > 1) {
            meterRegistry.counter("gateway_sim.webhook.duplicate").increment();
        }
        // The dedup upsert blocks on a concurrent first delivery's uncommitted row until that
        // transaction commits, and the deposit row is inserted in the same transaction as the
        // dedup row, so a redelivery always sees it.
        return depositRepository.findByExternalReference(request.externalReference())
                .orElseGet(() -> depositRepository.saveAndFlush(new ExternalDeposit(UUID.randomUUID(),
                        request.externalReference(), request.accountRef(), request.amountMinor(),
                        request.currency(), DepositStatus.RECEIVED, toJson(request))));
    }

    /** @param transactionId the ledger transaction, or {@code null} for a definitive rejection */
    private ExternalDeposit resolve(String externalReference, UUID transactionId) {
        return transactionTemplate.execute(status -> {
            ExternalDeposit deposit = depositRepository.findByExternalReferenceForUpdate(externalReference)
                    .orElseThrow();
            if (deposit.getStatus() != DepositStatus.RECEIVED) {
                return deposit; // a concurrent delivery resolved it first
            }
            if (transactionId != null) {
                deposit.markCredited(transactionId);
            } else {
                deposit.markRejected();
                meterRegistry.counter("gateway_sim.deposit.rejected").increment();
            }
            return depositRepository.save(deposit);
        });
    }

    private String toJson(DepositWebhookRequest request) {
        try {
            return objectMapper.writeValueAsString(request);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize webhook payload", e);
        }
    }

    private DepositResponse toResponse(ExternalDeposit deposit) {
        return new DepositResponse(deposit.getExternalReference(), deposit.getAccountRef(),
                deposit.getAmountMinor(), deposit.getCurrency(), deposit.getStatus().name(),
                deposit.getTransactionId());
    }
}
