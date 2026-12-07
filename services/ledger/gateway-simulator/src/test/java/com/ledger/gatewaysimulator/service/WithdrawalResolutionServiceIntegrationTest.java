package com.ledger.gatewaysimulator.service;

import com.ledger.gatewaysimulator.api.dto.ConfirmWithdrawalRequest;
import com.ledger.gatewaysimulator.api.dto.WithdrawalResponse;
import com.ledger.gatewaysimulator.api.error.InvalidWithdrawalOutcomeException;
import com.ledger.gatewaysimulator.api.error.WithdrawalNotYetSubmittedException;
import com.ledger.gatewaysimulator.api.error.WithdrawalStateConflictException;
import com.ledger.gatewaysimulator.domain.ExternalWithdrawal;
import com.ledger.gatewaysimulator.domain.WithdrawalStatus;
import com.ledger.gatewaysimulator.ledger.LedgerRejectedException;
import com.ledger.gatewaysimulator.ledger.LedgerServiceUnavailableException;
import com.ledger.gatewaysimulator.repository.ExternalWithdrawalRepository;
import com.ledger.gatewaysimulator.support.StubLedger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
@ActiveProfiles("test")
class WithdrawalResolutionServiceIntegrationTest {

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
        // The sweep would otherwise retry pending reversals behind these tests' backs.
        registry.add("gateway-sim.withdrawal-sweep.interval-ms", () -> "3600000");
        registry.add("ledger.base-url", stubLedger::baseUrl);
    }

    @AfterEach
    void resetStub() {
        stubLedger.reset();
    }

    @Autowired
    private WithdrawalResolutionService resolutionService;
    @Autowired
    private ExternalWithdrawalRepository withdrawalRepository;
    @Autowired
    private TestRestTemplate restTemplate;
    @LocalServerPort
    private int port;

    private ExternalWithdrawal seedSubmittedWithdrawal(String accountRef, long amountMinor, String currency) {
        ExternalWithdrawal withdrawal = new ExternalWithdrawal(
                UUID.randomUUID(), UUID.randomUUID(), accountRef, amountMinor, currency);
        return withdrawalRepository.save(withdrawal);
    }

    private ResponseEntity<String> postConfirm(UUID withdrawalId, Object body) {
        return restTemplate.postForEntity(
                "http://localhost:" + port + "/simulator/withdrawals/" + withdrawalId + "/confirm", body, String.class);
    }

    private ExternalWithdrawal reload(ExternalWithdrawal withdrawal) {
        return withdrawalRepository.findById(withdrawal.getId()).orElseThrow();
    }

    @Test
    void confirmingAnUnknownWithdrawalIdThrowsWithdrawalNotYetSubmittedException() {
        UUID unknownId = UUID.randomUUID();

        assertThatThrownBy(() -> resolutionService.confirm(unknownId, "CONFIRMED"))
                .isInstanceOf(WithdrawalNotYetSubmittedException.class);

        assertThat(stubLedger.requestCount()).isEqualTo(0);
    }

    @Test
    void confirmingAWithdrawalAsConfirmedMarksItConfirmedWithNoReversal() {
        ExternalWithdrawal seeded = seedSubmittedWithdrawal("acct-w-1", 4_000L, "USD");

        ExternalWithdrawal resolved = resolutionService.confirm(seeded.getId(), "CONFIRMED");

        assertThat(resolved.getStatus()).isEqualTo(WithdrawalStatus.CONFIRMED);
        assertThat(resolved.getReversalTransactionId()).isNull();
        assertThat(stubLedger.requestCount()).isEqualTo(0);
        assertThat(reload(seeded).getStatus()).isEqualTo(WithdrawalStatus.CONFIRMED);
    }

    /** EUR is valid now that Ledger Service seeds external-clearing-EUR / -GBP. */
    @Test
    void confirmingAWithdrawalAsFailedPostsAReversalAndMarksItReversed() {
        ExternalWithdrawal seeded = seedSubmittedWithdrawal("acct-w-2", 2_500L, "EUR");

        ExternalWithdrawal resolved = resolutionService.confirm(seeded.getId(), "FAILED");

        assertThat(resolved.getStatus()).isEqualTo(WithdrawalStatus.REVERSED);
        assertThat(resolved.getReversalTransactionId()).isNotNull();
        assertThat(stubLedger.requestCount()).isEqualTo(1);

        ExternalWithdrawal persisted = reload(seeded);
        assertThat(persisted.getStatus()).isEqualTo(WithdrawalStatus.REVERSED);
        assertThat(persisted.getReversalTransactionId()).isEqualTo(resolved.getReversalTransactionId());

        String requestBody = stubLedger.requestBodies().get(0);
        assertThat(requestBody).contains("\"debitAccountRef\":\"external-clearing-EUR\"");
        assertThat(requestBody).contains("\"creditAccountRef\":\"acct-w-2\"");
        assertThat(requestBody).contains("\"amountMinor\":2500");
        assertThat(requestBody).contains("\"currency\":\"EUR\"");
        assertThat(requestBody).contains("\"transactionType\":\"REVERSAL\"");
        assertThat(stubLedger.internalCallerHeaders()).containsExactly("gateway-simulator");
    }

    @Test
    void reversalDebitsTheStoredClearingAccount() {
        ExternalWithdrawal seeded = withdrawalRepository.save(new ExternalWithdrawal(
                UUID.randomUUID(), UUID.randomUUID(), "acct-w-gbp", "external-clearing-GBP", 700L, "GBP"));

        resolutionService.confirm(seeded.getId(), "FAILED");

        assertThat(stubLedger.requestBodies().get(0)).contains("\"debitAccountRef\":\"external-clearing-GBP\"");
    }

    /**
     * M23: the reversal key is the one Ledger Service's own admin reversal uses for the same
     * original transaction, so the two collide (idempotent replay) instead of double-refunding.
     */
    @Test
    void reversalUsesTheLedgerAdminReversalIdempotencyKey() {
        ExternalWithdrawal seeded = seedSubmittedWithdrawal("acct-w-3", 1_000L, "USD");

        resolutionService.confirm(seeded.getId(), "FAILED");

        assertThat(stubLedger.idempotencyKeys())
                .containsExactly("admin-reversal-" + seeded.getSourceTransactionId());
    }

    /** C7: a repeated FAILED on an already-REVERSED withdrawal is a no-op -- no second reversal. */
    @Test
    void repeatingFailedOnAReversedWithdrawalIsAnIdempotentNoOp() {
        ExternalWithdrawal seeded = seedSubmittedWithdrawal("acct-w-5", 1_500L, "USD");
        ExternalWithdrawal first = resolutionService.confirm(seeded.getId(), "FAILED");

        ExternalWithdrawal second = resolutionService.confirm(seeded.getId(), "FAILED");

        assertThat(second.getStatus()).isEqualTo(WithdrawalStatus.REVERSED);
        assertThat(second.getReversalTransactionId()).isEqualTo(first.getReversalTransactionId());
        assertThat(stubLedger.requestCount()).isEqualTo(1);

        ResponseEntity<String> overHttp = postConfirm(seeded.getId(), new ConfirmWithdrawalRequest("FAILED"));
        assertThat(overHttp.getStatusCode().value()).isEqualTo(200);
        assertThat(stubLedger.requestCount()).isEqualTo(1);
    }

    @Test
    void repeatingConfirmedOnAConfirmedWithdrawalIsAnIdempotentNoOp() {
        ExternalWithdrawal seeded = seedSubmittedWithdrawal("acct-w-6", 1_500L, "USD");
        resolutionService.confirm(seeded.getId(), "CONFIRMED");

        ResponseEntity<String> repeated = postConfirm(seeded.getId(), new ConfirmWithdrawalRequest("CONFIRMED"));

        assertThat(repeated.getStatusCode().value()).isEqualTo(200);
        assertThat(reload(seeded).getStatus()).isEqualTo(WithdrawalStatus.CONFIRMED);
    }

    /** C7: a late CONFIRMED after the refund must not also pay out. */
    @Test
    void confirmedAfterReversedIsRejectedWith409AndChangesNothing() {
        ExternalWithdrawal seeded = seedSubmittedWithdrawal("acct-w-7", 2_000L, "USD");
        ExternalWithdrawal reversed = resolutionService.confirm(seeded.getId(), "FAILED");

        assertThatThrownBy(() -> resolutionService.confirm(seeded.getId(), "CONFIRMED"))
                .isInstanceOf(WithdrawalStateConflictException.class);
        ResponseEntity<String> overHttp = postConfirm(seeded.getId(), new ConfirmWithdrawalRequest("CONFIRMED"));

        assertThat(overHttp.getStatusCode().value()).isEqualTo(409);
        ExternalWithdrawal persisted = reload(seeded);
        assertThat(persisted.getStatus()).isEqualTo(WithdrawalStatus.REVERSED);
        assertThat(persisted.getReversalTransactionId()).isEqualTo(reversed.getReversalTransactionId());
    }

    /** C7: a FAILED after a successful payout must not post a refund. */
    @Test
    void failedAfterConfirmedIsRejectedWith409AndPostsNoReversal() {
        ExternalWithdrawal seeded = seedSubmittedWithdrawal("acct-w-8", 2_000L, "USD");
        resolutionService.confirm(seeded.getId(), "CONFIRMED");

        ResponseEntity<String> overHttp = postConfirm(seeded.getId(), new ConfirmWithdrawalRequest("FAILED"));

        assertThat(overHttp.getStatusCode().value()).isEqualTo(409);
        assertThat(reload(seeded).getStatus()).isEqualTo(WithdrawalStatus.CONFIRMED);
        assertThat(stubLedger.requestCount()).isZero();
    }

    /** C7: anything but exactly CONFIRMED / FAILED is a 400, never a silent refund. */
    @Test
    void invalidOrMissingOutcomeIsRejectedWith400AndChangesNothing() {
        ExternalWithdrawal seeded = seedSubmittedWithdrawal("acct-w-9", 2_000L, "USD");

        assertThat(postConfirm(seeded.getId(), new ConfirmWithdrawalRequest("confirmed")).getStatusCode().value())
                .isEqualTo(400);
        assertThat(postConfirm(seeded.getId(), new ConfirmWithdrawalRequest("REFUND")).getStatusCode().value())
                .isEqualTo(400);
        assertThat(postConfirm(seeded.getId(), new ConfirmWithdrawalRequest(null)).getStatusCode().value())
                .isEqualTo(400);
        assertThat(postConfirm(seeded.getId(), Map.of()).getStatusCode().value()).isEqualTo(400);
        assertThatThrownBy(() -> resolutionService.confirm(seeded.getId(), "failed"))
                .isInstanceOf(InvalidWithdrawalOutcomeException.class);

        assertThat(reload(seeded).getStatus()).isEqualTo(WithdrawalStatus.SUBMITTED);
        assertThat(stubLedger.requestCount()).isZero();
    }

    /**
     * C6/M24: when the reversal cannot be posted, FAILED is still durable (not rolled back to
     * SUBMITTED), the caller gets a 503, and a repeated FAILED confirm retries the reversal.
     */
    @Test
    void failedConfirmWhoseReversalHitsALedgerOutageStaysFailedAndIsRetried() {
        ExternalWithdrawal seeded = seedSubmittedWithdrawal("acct-w-10", 3_300L, "USD");
        stubLedger.respondWith(503);

        assertThatThrownBy(() -> resolutionService.confirm(seeded.getId(), "FAILED"))
                .isInstanceOf(LedgerServiceUnavailableException.class);
        ExternalWithdrawal pending = reload(seeded);
        assertThat(pending.getStatus()).isEqualTo(WithdrawalStatus.FAILED);
        assertThat(pending.getReversalTransactionId()).isNull();

        ResponseEntity<String> duringOutage = postConfirm(seeded.getId(), new ConfirmWithdrawalRequest("FAILED"));
        assertThat(duringOutage.getStatusCode().value()).isEqualTo(503);

        stubLedger.respondWith(201);
        ExternalWithdrawal retried = resolutionService.confirm(seeded.getId(), "FAILED");
        assertThat(retried.getStatus()).isEqualTo(WithdrawalStatus.REVERSED);
        assertThat(stubLedger.idempotencyKeys()).hasSize(3)
                .containsOnly("admin-reversal-" + seeded.getSourceTransactionId());
    }

    @Test
    void aDefinitiveLedgerRejectionOfTheReversalMapsTo502() {
        ExternalWithdrawal seeded = seedSubmittedWithdrawal("acct-w-11", 3_300L, "USD");
        stubLedger.respondWith(404);

        assertThatThrownBy(() -> resolutionService.confirm(seeded.getId(), "FAILED"))
                .isInstanceOf(LedgerRejectedException.class);
        ResponseEntity<String> overHttp = postConfirm(seeded.getId(), new ConfirmWithdrawalRequest("FAILED"));

        assertThat(overHttp.getStatusCode().value()).isEqualTo(502);
        assertThat(reload(seeded).getStatus()).isEqualTo(WithdrawalStatus.FAILED);
    }

    @Test
    void confirmingByAnUnknownSourceTransactionIdReturns409() {
        UUID unknownSourceTransactionId = UUID.randomUUID();

        ResponseEntity<String> response = restTemplate.postForEntity(
                "http://localhost:" + port + "/simulator/withdrawals/by-transaction/"
                        + unknownSourceTransactionId + "/confirm",
                new ConfirmWithdrawalRequest("CONFIRMED"), String.class);

        assertThat(response.getStatusCode().value()).isEqualTo(409);
    }

    @Test
    void confirmingByAKnownSourceTransactionIdSucceedsIdenticallyToConfirmingByInternalId() {
        ExternalWithdrawal seeded = seedSubmittedWithdrawal("acct-w-4", 6_000L, "USD");
        UUID sourceTransactionId = seeded.getSourceTransactionId();

        ResponseEntity<WithdrawalResponse> response = restTemplate.postForEntity(
                "http://localhost:" + port + "/simulator/withdrawals/by-transaction/"
                        + sourceTransactionId + "/confirm",
                new ConfirmWithdrawalRequest("CONFIRMED"), WithdrawalResponse.class);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        WithdrawalResponse body = response.getBody();
        assertThat(body).isNotNull();
        assertThat(body.id()).isEqualTo(seeded.getId());
        assertThat(body.status()).isEqualTo("CONFIRMED");
        assertThat(body.reversalTransactionId()).isNull();

        assertThat(reload(seeded).getStatus()).isEqualTo(WithdrawalStatus.CONFIRMED);
    }
}
