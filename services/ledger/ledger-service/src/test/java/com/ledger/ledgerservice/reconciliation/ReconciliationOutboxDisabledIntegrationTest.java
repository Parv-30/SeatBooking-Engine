package com.ledger.ledgerservice.reconciliation;

import com.ledger.ledgerservice.api.dto.CreateAccountRequest;
import com.ledger.ledgerservice.api.dto.CreateTransactionRequest;
import com.ledger.ledgerservice.domain.ReconciliationRun;
import com.ledger.ledgerservice.service.AccountService;
import com.ledger.ledgerservice.service.TransactionService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Reconciliation with the outbox switched off: nothing publishes, so a missing or unconfirmed
 * outbox row is not a finding. {@code processor.base-url} points at a closed port, so any call to
 * the Transaction Processor would fail the run.
 */
@Testcontainers
@SpringBootTest(properties = {
        "ledger.outbox.enabled=false",
        "holds.enabled=false",
        "processor.base-url=http://localhost:1"
})
@ActiveProfiles("test")
class ReconciliationOutboxDisabledIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16.4")
            .withDatabaseName("ledger_db")
            .withUsername("ledger")
            .withPassword("ledger");

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @Autowired
    ReconciliationService reconciliationService;

    @Autowired
    AccountService accountService;

    @Autowired
    TransactionService transactionService;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Test
    void oldPostingsWithoutOutboxRowsAndOldUnconfirmedRowsAreNotFindings() {
        accountService.createAccount(new CreateAccountRequest("recon-off-a", "USD", null), null);
        UUID transactionId = transactionService.postTransaction(
                new CreateTransactionRequest("external-clearing-USD", "recon-off-a", 5_000L, "USD", "funding"),
                "recon-off-1").transactionId();
        // Past the 1-minute grace window for a missing outbox row.
        jdbcTemplate.update("UPDATE transactions SET created_at = now() - interval '10 minutes'");
        // A row left over from when the outbox was on, past the stuck threshold.
        jdbcTemplate.update("""
                INSERT INTO outbox (id, aggregate_type, aggregate_id, event_type, payload, created_at)
                VALUES (?, 'TRANSACTION', ?, 'TRANSACTION_POSTED', '{}'::jsonb, now() - interval '10 minutes')
                """, UUID.randomUUID(), UUID.randomUUID());
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM outbox WHERE aggregate_id = ?", Integer.class, transactionId)).isZero();

        ReconciliationRun run = reconciliationService.runReconciliation();

        assertThat(run.getStatus()).isEqualTo(ReconciliationRun.Status.COMPLETED);
        assertThat(run.getTransactionsChecked()).isEqualTo(1);
        assertThat(run.getEntriesImbalanceCount()).isZero();
        assertThat(run.getOutboxMissingCount()).isZero();
        assertThat(run.getOutboxStuckCount()).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM reconciliation_findings WHERE run_id = ?", Integer.class, run.getId()))
                .isZero();
    }

    @Test
    void aBalanceThatDisagreesWithItsEntriesIsStillReported() {
        accountService.createAccount(new CreateAccountRequest("recon-off-drift", "USD", null), null);
        jdbcTemplate.update("UPDATE accounts SET balance_minor = 100 WHERE account_ref = 'recon-off-drift'");
        try {
            ReconciliationRun run = reconciliationService.runReconciliation();

            assertThat(run.getStatus()).isEqualTo(ReconciliationRun.Status.COMPLETED);
            assertThat(jdbcTemplate.queryForList(
                    "SELECT finding_type || ':' || (detail ->> 'accountRef') FROM reconciliation_findings "
                            + "WHERE run_id = ?", String.class, run.getId()))
                    .containsExactly("ACCOUNT_BALANCE_MISMATCH:recon-off-drift");
        } finally {
            // The other test in this class expects a clean ledger, whichever runs first.
            jdbcTemplate.update("UPDATE accounts SET balance_minor = 0 WHERE account_ref = 'recon-off-drift'");
        }
    }
}
