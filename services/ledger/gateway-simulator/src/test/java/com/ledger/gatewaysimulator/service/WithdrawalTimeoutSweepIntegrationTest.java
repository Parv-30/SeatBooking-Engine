package com.ledger.gatewaysimulator.service;

import com.ledger.gatewaysimulator.domain.ExternalWithdrawal;
import com.ledger.gatewaysimulator.domain.WithdrawalStatus;
import com.ledger.gatewaysimulator.repository.ExternalWithdrawalRepository;
import com.ledger.gatewaysimulator.support.StubLedger;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@SpringBootTest
@ActiveProfiles("test")
class WithdrawalTimeoutSweepIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16.4")
            .withDatabaseName("gateway_sim_db").withUsername("gatewaysim").withPassword("gatewaysim");

    @Container
    static RabbitMQContainer rabbitmq = new RabbitMQContainer("rabbitmq:3.13-management");

    static final StubLedger stubLedger = StubLedger.start();

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.rabbitmq.host", rabbitmq::getHost);
        registry.add("spring.rabbitmq.port", rabbitmq::getAmqpPort);
        registry.add("spring.rabbitmq.username", rabbitmq::getAdminUsername);
        registry.add("spring.rabbitmq.password", rabbitmq::getAdminPassword);
        // Disable the real timer during the test; the sweep is invoked manually instead.
        registry.add("gateway-sim.withdrawal-sweep.interval-ms", () -> "3600000");
        registry.add("gateway-sim.withdrawal-timeout-seconds", () -> "60");
        registry.add("ledger.base-url", stubLedger::baseUrl);
    }

    @Autowired
    private WithdrawalTimeoutSweep withdrawalTimeoutSweep;
    @Autowired
    private WithdrawalResolutionService resolutionService;
    @Autowired
    private ExternalWithdrawalRepository withdrawalRepository;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private MeterRegistry meterRegistry;

    @BeforeEach
    void reset() {
        withdrawalRepository.deleteAll();
        stubLedger.reset();
    }

    @AfterEach
    void resetStubAfter() {
        stubLedger.reset();
    }

    private ExternalWithdrawal seedStuckWithdrawal(String accountRef, long amountMinor) {
        ExternalWithdrawal withdrawal = withdrawalRepository.save(new ExternalWithdrawal(
                UUID.randomUUID(), UUID.randomUUID(), accountRef, amountMinor, "USD"));
        // Backdate submitted_at directly via SQL to simulate a row stuck older than the
        // configured timeout, since the entity only sets submitted_at to "now" on construction.
        jdbcTemplate.update("UPDATE external_withdrawals SET submitted_at = ? WHERE id = ?",
                Timestamp.from(Instant.now().minusSeconds(120)), withdrawal.getId());
        return withdrawal;
    }

    private double timeoutCounter() {
        return meterRegistry.counter("gateway_sim.withdrawal.timeout").count();
    }

    private ExternalWithdrawal reload(ExternalWithdrawal withdrawal) {
        return withdrawalRepository.findById(withdrawal.getId()).orElseThrow();
    }

    @Test
    void sweepTimesOutStuckSubmittedWithdrawalsAndReversesThem() {
        ExternalWithdrawal withdrawal = seedStuckWithdrawal("acct-timeout-1", 6_000L);
        double counterBefore = timeoutCounter();

        withdrawalTimeoutSweep.run();

        ExternalWithdrawal resolved = reload(withdrawal);
        assertThat(resolved.getStatus()).isEqualTo(WithdrawalStatus.REVERSED);
        assertThat(resolved.getReversalTransactionId()).isNotNull();
        assertThat(stubLedger.requestCount()).isEqualTo(1);
        assertThat(stubLedger.idempotencyKeys())
                .containsExactly("admin-reversal-" + withdrawal.getSourceTransactionId());
        assertThat(timeoutCounter() - counterBefore).isEqualTo(1.0);
    }

    /**
     * C6: with the ledger down, the row must not be stranded in TIMED_OUT. It stays TIMED_OUT with
     * no reversal, and the next sweep (ledger back) reverses it -- without counting a second timeout.
     */
    @Test
    void reversalFailureLeavesTheRowPendingAndTheNextSweepReversesIt() {
        ExternalWithdrawal withdrawal = seedStuckWithdrawal("acct-timeout-2", 4_000L);
        double counterBefore = timeoutCounter();

        stubLedger.respondWith(503);
        withdrawalTimeoutSweep.run();

        ExternalWithdrawal pending = reload(withdrawal);
        assertThat(pending.getStatus()).isEqualTo(WithdrawalStatus.TIMED_OUT);
        assertThat(pending.getReversalTransactionId()).isNull();
        assertThat(timeoutCounter() - counterBefore).isEqualTo(1.0);

        // Still down: retried, still pending.
        withdrawalTimeoutSweep.run();
        assertThat(reload(withdrawal).getStatus()).isEqualTo(WithdrawalStatus.TIMED_OUT);

        stubLedger.respondWith(201);
        withdrawalTimeoutSweep.run();

        ExternalWithdrawal reversed = reload(withdrawal);
        assertThat(reversed.getStatus()).isEqualTo(WithdrawalStatus.REVERSED);
        assertThat(reversed.getReversalTransactionId()).isNotNull();
        assertThat(stubLedger.idempotencyKeys()).hasSize(3)
                .containsOnly("admin-reversal-" + withdrawal.getSourceTransactionId());
        assertThat(timeoutCounter() - counterBefore).isEqualTo(1.0);
    }

    /** C6: a FAILED confirm whose reversal hit an outage is picked up by the sweep. */
    @Test
    void sweepRetriesTheReversalOfAFailedWithdrawal() {
        ExternalWithdrawal withdrawal = withdrawalRepository.save(new ExternalWithdrawal(
                UUID.randomUUID(), UUID.randomUUID(), "acct-failed-1", 2_000L, "USD"));
        stubLedger.respondWith(503);
        try {
            resolutionService.confirm(withdrawal.getId(), "FAILED");
        } catch (RuntimeException expected) {
            // ledger down
        }
        assertThat(reload(withdrawal).getStatus()).isEqualTo(WithdrawalStatus.FAILED);
        double counterBefore = timeoutCounter();

        stubLedger.respondWith(201);
        withdrawalTimeoutSweep.run();

        assertThat(reload(withdrawal).getStatus()).isEqualTo(WithdrawalStatus.REVERSED);
        assertThat(timeoutCounter() - counterBefore).isZero();
    }

    /** Low: the timeout counter counts only rows actually transitioned by this sweep. */
    @Test
    void sweepIgnoresRowsAlreadyResolvedAndDoesNotCountThem() {
        ExternalWithdrawal confirmed = seedStuckWithdrawal("acct-timeout-3", 1_000L);
        resolutionService.confirm(confirmed.getId(), "CONFIRMED");
        double counterBefore = timeoutCounter();

        withdrawalTimeoutSweep.run();

        assertThat(reload(confirmed).getStatus()).isEqualTo(WithdrawalStatus.CONFIRMED);
        assertThat(stubLedger.requestCount()).isZero();
        assertThat(timeoutCounter() - counterBefore).isZero();
    }
}
