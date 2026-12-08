package com.ledger.ledgerservice;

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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
@SpringBootTest
@ActiveProfiles("test")
class SchemaMigrationIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16")
            .withDatabaseName("ledger_db")
            .withUsername("ledger")
            .withPassword("ledger");

    @DynamicPropertySource
    static void registerDatasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void allExpectedTablesExist() {
        var tables = jdbcTemplate.queryForList(
                "SELECT table_name FROM information_schema.tables WHERE table_schema = 'public'",
                String.class);

        assertThat(tables).containsExactlyInAnyOrder(
                "accounts", "transactions", "entries", "outbox",
                "reconciliation_runs", "reconciliation_findings", "pending_fx_transfers", "flyway_schema_history",
                "reconciliation_outbox_confirmations",
                "merchant", "merchant_api_key", "provider_payment", "provider_refund", "reference_tombstone",
                "webhook_event"
        );
    }

    @Test
    void unbalancedEntriesAreRejectedByConstraintTrigger() {
        jdbcTemplate.execute("""
                INSERT INTO accounts (id, account_ref, balance_minor)
                VALUES ('11111111-1111-1111-1111-111111111111', 'acct-a', 10000)
                """);
        jdbcTemplate.execute("""
                INSERT INTO transactions (id, idempotency_key, request_payload_hash)
                VALUES ('22222222-2222-2222-2222-222222222222', 'test-key-1', repeat('a', 64))
                """);

        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                jdbcTemplate.execute("""
                        INSERT INTO entries (transaction_id, account_id, direction, amount_minor, currency)
                        VALUES ('22222222-2222-2222-2222-222222222222',
                                '11111111-1111-1111-1111-111111111111',
                                'DEBIT', 500, 'USD')
                        """)
        ).hasMessageContaining("do not sum to zero");
    }

    @Test
    void transactionsHasReversalOfTransactionIdWithPartialUniqueIndex() {
        UUID original = UUID.randomUUID();
        UUID reversalA = UUID.randomUUID();
        UUID reversalB = UUID.randomUUID();

        jdbcTemplate.update(
                "INSERT INTO transactions (id, idempotency_key, status, transaction_type, request_payload_hash, created_at) " +
                        "VALUES (?, 'idem-original', 'POSTED', 'TRANSFER', repeat('a', 64), now())", original);
        jdbcTemplate.update(
                "INSERT INTO transactions (id, idempotency_key, status, transaction_type, request_payload_hash, created_at, reversal_of_transaction_id) " +
                        "VALUES (?, 'idem-reversal-a', 'POSTED', 'REVERSAL', repeat('a', 64), now(), ?)", reversalA, original);

        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO transactions (id, idempotency_key, status, transaction_type, request_payload_hash, created_at, reversal_of_transaction_id) " +
                        "VALUES (?, 'idem-reversal-b', 'POSTED', 'REVERSAL', repeat('a', 64), now(), ?)", reversalB, original))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    }

    @Test
    void externalClearingAccountsAreSeededForEveryPlatformCurrency() {
        var seeded = jdbcTemplate.queryForList(
                "SELECT account_ref || ':' || currency || ':' || balance_minor FROM accounts "
                        + "WHERE account_ref LIKE 'external-clearing-%'", String.class);

        assertThat(seeded).contains("external-clearing-USD:USD:0", "external-clearing-EUR:EUR:0",
                "external-clearing-GBP:GBP:0");
    }

    @Test
    void entriesThatBalanceOnlyAcrossCurrenciesAreRejectedByTheConstraintTrigger() {
        UUID usdAccount = UUID.randomUUID();
        UUID gbpAccount = UUID.randomUUID();
        UUID txnId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO accounts (id, account_ref, currency) VALUES (?, ?, 'USD')", usdAccount, "trg-usd-" + usdAccount);
        jdbcTemplate.update("INSERT INTO accounts (id, account_ref, currency) VALUES (?, ?, 'GBP')", gbpAccount, "trg-gbp-" + gbpAccount);
        jdbcTemplate.update("INSERT INTO transactions (id, idempotency_key, request_payload_hash) VALUES (?, ?, repeat('a', 64))",
                txnId, "trg-xccy-" + txnId);

        // Both entries in one statement (one DB transaction), so the deferred trigger sees both.
        assertThatThrownBy(() -> jdbcTemplate.update("""
                INSERT INTO entries (transaction_id, account_id, direction, amount_minor, currency)
                VALUES (?, ?, 'DEBIT', 500, 'USD'), (?, ?, 'CREDIT', 500, 'GBP')
                """, txnId, usdAccount, txnId, gbpAccount))
                .hasMessageContaining("do not sum to zero in currency");
    }

    @Test
    void anEntryInADifferentCurrencyFromItsAccountIsRejectedByTheConstraintTrigger() {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        UUID txnId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO accounts (id, account_ref, currency) VALUES (?, ?, 'USD')", a, "trg-a-" + a);
        jdbcTemplate.update("INSERT INTO accounts (id, account_ref, currency) VALUES (?, ?, 'USD')", b, "trg-b-" + b);
        jdbcTemplate.update("INSERT INTO transactions (id, idempotency_key, request_payload_hash) VALUES (?, ?, repeat('a', 64))",
                txnId, "trg-ccy-" + txnId);

        assertThatThrownBy(() -> jdbcTemplate.update("""
                INSERT INTO entries (transaction_id, account_id, direction, amount_minor, currency)
                VALUES (?, ?, 'DEBIT', 500, 'EUR'), (?, ?, 'CREDIT', 500, 'EUR')
                """, txnId, a, txnId, b))
                .hasMessageContaining("does not match account");
    }

    @Test
    void balancedSameCurrencyEntriesAreAccepted() {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        UUID txnId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO accounts (id, account_ref, currency) VALUES (?, ?, 'EUR')", a, "trg-ok-a-" + a);
        jdbcTemplate.update("INSERT INTO accounts (id, account_ref, currency) VALUES (?, ?, 'EUR')", b, "trg-ok-b-" + b);
        jdbcTemplate.update("INSERT INTO transactions (id, idempotency_key, request_payload_hash) VALUES (?, ?, repeat('a', 64))",
                txnId, "trg-ok-" + txnId);

        jdbcTemplate.update("""
                INSERT INTO entries (transaction_id, account_id, direction, amount_minor, currency)
                VALUES (?, ?, 'DEBIT', 500, 'EUR'), (?, ?, 'CREDIT', 500, 'EUR')
                """, txnId, a, txnId, b);

        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM entries WHERE transaction_id = ?",
                Integer.class, txnId)).isEqualTo(2);
    }

    @Test
    void theProviderInrAccountsAreSeeded() {
        var seeded = jdbcTemplate.queryForList(
                "SELECT account_ref || ':' || currency || ':' || balance_minor || ':' || status FROM accounts "
                        + "WHERE currency = 'INR'", String.class);

        assertThat(seeded).containsExactlyInAnyOrder("external-clearing-INR:INR:0:ACTIVE",
                "merchant-seatflow-revenue-INR:INR:0:ACTIVE");
    }

    @Test
    void refundedMinorCannotExceedTheChargedAmount() {
        UUID charge = UUID.randomUUID();
        UUID plain = UUID.randomUUID();
        String insert = "INSERT INTO transactions (id, idempotency_key, request_payload_hash, charged_minor) "
                + "VALUES (?, ?, repeat('a', 64), ?)";
        jdbcTemplate.update(insert, charge, "cap-" + charge, 100L);
        jdbcTemplate.update(insert, plain, "cap-" + plain, null);
        String refund = "UPDATE transactions SET refunded_minor = ? WHERE id = ?";

        jdbcTemplate.update(refund, 100L, charge);
        for (var bad : java.util.List.of(new Object[]{101L, charge}, new Object[]{-1L, charge},
                new Object[]{1L, plain})) {
            assertThatThrownBy(() -> jdbcTemplate.update(refund, bad))
                    .hasMessageContaining("ck_refunded_within_charge");
        }
    }
}
