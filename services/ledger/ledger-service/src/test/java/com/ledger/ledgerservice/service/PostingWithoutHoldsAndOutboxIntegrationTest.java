package com.ledger.ledgerservice.service;

import com.ledger.ledgerservice.api.dto.CreateTransactionRequest;
import com.ledger.ledgerservice.api.dto.TransactionResponse;
import com.ledger.ledgerservice.domain.Account;
import com.ledger.ledgerservice.domain.AccountStatus;
import com.ledger.ledgerservice.repository.AccountRepository;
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

/**
 * Posting with the Holds Service and the outbox switched off. {@code holds.base-url} points at a
 * closed port, so any held-balance call would fail the posting.
 */
@Testcontainers
@SpringBootTest(properties = {
        "holds.enabled=false",
        "ledger.outbox.enabled=false",
        "holds.base-url=http://localhost:1",
        "holds.held-balance-timeout-ms=500"
})
@ActiveProfiles("test")
class PostingWithoutHoldsAndOutboxIntegrationTest {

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
    TransactionService transactionService;

    @Autowired
    AccountRepository accountRepository;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Test
    void aFundedDebitPostsAndWritesNoOutboxRow() {
        account("direct-a", 10_000L);
        account("direct-b", 0L);

        TransactionResponse response = transactionService.postTransaction(
                new CreateTransactionRequest("direct-a", "direct-b", 2_500L, "USD", "no holds"),
                "direct-posting-1");

        assertThat(response.status()).isEqualTo("POSTED");
        assertThat(balanceOf("direct-a")).isEqualTo(7_500L);
        assertThat(balanceOf("direct-b")).isEqualTo(2_500L);
        assertThat(outboxRowsFor(response.transactionId())).isZero();
    }

    @Test
    void anOverdraftIsStillRefused() {
        account("short-a", 100L);
        account("short-b", 0L);

        assertThatThrownBy(() -> transactionService.postTransaction(
                new CreateTransactionRequest("short-a", "short-b", 101L, "USD", "too much"),
                "direct-overdraft-1"))
                .isInstanceOf(InsufficientFundsException.class);

        assertThat(balanceOf("short-a")).isEqualTo(100L);
        assertThat(balanceOf("short-b")).isZero();
    }

    private void account(String ref, long balanceMinor) {
        accountRepository.save(new Account(UUID.randomUUID(), ref, ref, "USD",
                balanceMinor, AccountStatus.ACTIVE, null));
    }

    private long balanceOf(String ref) {
        return accountRepository.findByAccountRef(ref).orElseThrow().getBalanceMinor();
    }

    private int outboxRowsFor(UUID transactionId) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM outbox WHERE aggregate_id = ?", Integer.class, transactionId);
    }
}
