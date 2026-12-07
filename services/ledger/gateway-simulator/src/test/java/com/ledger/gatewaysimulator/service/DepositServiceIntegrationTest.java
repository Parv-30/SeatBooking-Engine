package com.ledger.gatewaysimulator.service;

import com.ledger.gatewaysimulator.api.dto.DepositResponse;
import com.ledger.gatewaysimulator.api.dto.DepositWebhookRequest;
import com.ledger.gatewaysimulator.api.dto.SimulateDepositRequest;
import com.ledger.gatewaysimulator.domain.DepositStatus;
import com.ledger.gatewaysimulator.domain.ExternalDeposit;
import com.ledger.gatewaysimulator.ledger.LedgerServiceUnavailableException;
import com.ledger.gatewaysimulator.repository.ExternalDepositRepository;
import com.ledger.gatewaysimulator.repository.WebhookDedupRepository;
import com.ledger.gatewaysimulator.support.StubLedger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
@ActiveProfiles("test")
class DepositServiceIntegrationTest {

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
        registry.add("ledger.base-url", stubLedger::baseUrl);
    }

    @AfterEach
    void resetStub() {
        stubLedger.reset();
    }

    @Autowired
    private DepositService depositService;
    @Autowired
    private ExternalDepositRepository depositRepository;
    @Autowired
    private WebhookDedupRepository webhookDedupRepository;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private TestRestTemplate restTemplate;
    @LocalServerPort
    private int port;

    private String url(String path) {
        return "http://localhost:" + port + path;
    }

    private Integer webhookCount(String externalReference) {
        return jdbcTemplate.queryForObject(
                "SELECT webhook_count FROM webhook_dedup WHERE external_reference = ?", Integer.class, externalReference);
    }

    @Test
    void firstWebhookDeliveryCreditsTheAccountAndMarksDepositCredited() {
        String externalReference = "ext-ref-" + UUID.randomUUID();
        DepositWebhookRequest request = new DepositWebhookRequest(externalReference, "acct-1", 5000, "USD");

        DepositResponse response = depositService.handleWebhook(request);

        assertThat(response.status()).isEqualTo("CREDITED");
        assertThat(response.transactionId()).isNotNull();
        assertThat(response.externalReference()).isEqualTo(externalReference);

        ExternalDeposit persisted = depositRepository.findByExternalReference(externalReference).orElseThrow();
        assertThat(persisted.getStatus().name()).isEqualTo("CREDITED");
        assertThat(persisted.getTransactionId()).isEqualTo(response.transactionId());

        assertThat(webhookDedupRepository.findById(externalReference)).isPresent();
        assertThat(webhookDedupRepository.findById(externalReference).orElseThrow().getWebhookCount()).isEqualTo(1);

        assertThat(stubLedger.idempotencyKeys()).containsExactly("external-deposit-" + externalReference);
        assertThat(stubLedger.internalCallerHeaders()).containsExactly("gateway-simulator");
        assertThat(stubLedger.requestBodies().get(0)).contains("\"debitAccountRef\":\"external-clearing-USD\"");
    }

    @Test
    void duplicateWebhookDeliveryIsIgnoredAndReturnsTheOriginalOutcome() {
        String externalReference = "ext-ref-" + UUID.randomUUID();
        DepositWebhookRequest request = new DepositWebhookRequest(externalReference, "acct-2", 7500, "USD");

        DepositResponse firstResponse = depositService.handleWebhook(request);
        DepositResponse secondResponse = depositService.handleWebhook(request);

        assertThat(secondResponse.status()).isEqualTo(firstResponse.status());
        assertThat(secondResponse.transactionId()).isEqualTo(firstResponse.transactionId());
        assertThat(webhookCount(externalReference)).isEqualTo(2);

        Integer depositRowCount = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM external_deposits WHERE external_reference = ?",
                Integer.class, externalReference);
        assertThat(depositRowCount).isEqualTo(1);

        assertThat(stubLedger.requestCount()).isEqualTo(1);
    }

    /** M20: concurrent duplicates must all succeed -- no duplicate-key 500s -- and credit once. */
    @Test
    void concurrentDuplicateWebhooksAllSucceedAndCreditExactlyOnce() throws Exception {
        String externalReference = "ext-ref-" + UUID.randomUUID();
        DepositWebhookRequest request = new DepositWebhookRequest(externalReference, "acct-concurrent", 1000, "USD");
        int deliveries = 8;
        ExecutorService pool = Executors.newFixedThreadPool(deliveries);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<ResponseEntity<DepositResponse>>> futures = new ArrayList<>();
            for (int i = 0; i < deliveries; i++) {
                Callable<ResponseEntity<DepositResponse>> call = () -> {
                    start.await();
                    return restTemplate.postForEntity(url("/webhooks/deposits"), request, DepositResponse.class);
                };
                futures.add(pool.submit(call));
            }
            start.countDown();
            for (Future<ResponseEntity<DepositResponse>> future : futures) {
                ResponseEntity<DepositResponse> response = future.get();
                assertThat(response.getStatusCode().value()).isEqualTo(200);
                assertThat(response.getBody().status()).isEqualTo("CREDITED");
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(webhookCount(externalReference)).isEqualTo(deliveries);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM external_deposits WHERE external_reference = ?",
                Integer.class, externalReference)).isEqualTo(1);
        // Every ledger call (if more than one raced) used the same key, so the ledger credits once.
        assertThat(stubLedger.idempotencyKeys()).containsOnly("external-deposit-" + externalReference);
    }

    /** H14: a transient ledger failure must not permanently reject the deposit. */
    @Test
    void transientLedgerFailureLeavesTheDepositRetryableAndTheRedeliveryCreditsIt() {
        String externalReference = "ext-ref-" + UUID.randomUUID();
        DepositWebhookRequest request = new DepositWebhookRequest(externalReference, "acct-transient", 3000, "USD");

        stubLedger.respondWith(503);
        assertThatThrownBy(() -> depositService.handleWebhook(request))
                .isInstanceOf(LedgerServiceUnavailableException.class);
        assertThat(depositRepository.findByExternalReference(externalReference).orElseThrow().getStatus())
                .isEqualTo(DepositStatus.RECEIVED);

        stubLedger.respondWith(201);
        DepositResponse retried = depositService.handleWebhook(request);

        assertThat(retried.status()).isEqualTo("CREDITED");
        assertThat(stubLedger.idempotencyKeys()).hasSize(2).containsOnly("external-deposit-" + externalReference);
    }

    @Test
    void webhookEndpointReturns503WhenTheLedgerIsUnavailable() {
        stubLedger.respondWith(500);
        DepositWebhookRequest request = new DepositWebhookRequest("ext-ref-" + UUID.randomUUID(), "acct-503", 1000, "USD");

        ResponseEntity<Map> response = restTemplate.postForEntity(url("/webhooks/deposits"), request, Map.class);

        assertThat(response.getStatusCode().value()).isEqualTo(503);
        assertThat(response.getHeaders().getFirst("Retry-After")).isNotNull();
        assertThat(response.getBody()).containsKey("detail");
    }

    /** H14 / Low: a definitive ledger rejection is REJECTED and reported as 422, not 200/201. */
    @Test
    void definitiveLedgerRejectionMarksTheDepositRejectedAndReturns422() {
        stubLedger.respondWith(422);
        String externalReference = "ext-ref-" + UUID.randomUUID();
        DepositWebhookRequest request = new DepositWebhookRequest(externalReference, "acct-gbp-mismatch", 1000, "GBP");

        ResponseEntity<DepositResponse> response =
                restTemplate.postForEntity(url("/webhooks/deposits"), request, DepositResponse.class);

        assertThat(response.getStatusCode().value()).isEqualTo(422);
        assertThat(response.getBody().status()).isEqualTo("REJECTED");
        assertThat(depositRepository.findByExternalReference(externalReference).orElseThrow().getStatus())
                .isEqualTo(DepositStatus.REJECTED);

        // A redelivery of a REJECTED deposit does not call the ledger again.
        stubLedger.respondWith(201);
        ResponseEntity<DepositResponse> redelivery =
                restTemplate.postForEntity(url("/webhooks/deposits"), request, DepositResponse.class);
        assertThat(redelivery.getStatusCode().value()).isEqualTo(422);
        assertThat(stubLedger.requestCount()).isEqualTo(1);
    }

    @Test
    void invalidWebhookPayloadsAreRejectedWith400WithoutTouchingTheLedger() {
        Object[] invalid = {
                Map.of("accountRef", "acct-1", "amountMinor", 100, "currency", "USD"),
                Map.of("externalReference", "x-" + UUID.randomUUID(), "accountRef", "acct-1", "amountMinor", 100),
                Map.of("externalReference", "x-" + UUID.randomUUID(), "accountRef", "acct-1", "amountMinor", 100, "currency", "JPY"),
                Map.of("externalReference", "x-" + UUID.randomUUID(), "accountRef", "acct-1", "amountMinor", 0, "currency", "USD"),
                Map.of("externalReference", "x-" + UUID.randomUUID(), "accountRef", "external-clearing-USD",
                        "amountMinor", 100, "currency", "USD"),
        };
        for (Object body : invalid) {
            ResponseEntity<String> response = restTemplate.postForEntity(url("/webhooks/deposits"), body, String.class);
            assertThat(response.getStatusCode().value()).as("payload %s", body).isEqualTo(400);
        }
        assertThat(stubLedger.requestCount()).isZero();
    }

    @Test
    void aFractionalAmountIsRejectedByBothDepositEndpointsAndNothingIsPosted() {
        String externalReference = "ext-ref-" + UUID.randomUUID();
        String accountRef = "acct-fraction-" + UUID.randomUUID();
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        Map<String, String> requests = Map.of(
                "/webhooks/deposits", "{\"externalReference\":\"" + externalReference + "\",\"accountRef\":\""
                        + accountRef + "\",\"amountMinor\":1.9,\"currency\":\"USD\"}",
                "/simulator/deposits", "{\"accountRef\":\"" + accountRef
                        + "\",\"amountMinor\":1.9,\"currency\":\"USD\"}");

        requests.forEach((path, json) -> {
            ResponseEntity<String> response =
                    restTemplate.postForEntity(url(path), new HttpEntity<>(json, headers), String.class);
            assertThat(response.getStatusCode().value()).as(path).isEqualTo(400);
        });

        assertThat(stubLedger.requestCount()).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM external_deposits WHERE account_ref = ?",
                Integer.class, accountRef)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM webhook_dedup WHERE external_reference = ?",
                Integer.class, externalReference)).isZero();
    }

    @Test
    void simulateDepositsEndpointGeneratesAReferenceAndInvokesTheRealWebhookPath() {
        SimulateDepositRequest request = new SimulateDepositRequest("acct-3", 12000, "USD");

        ResponseEntity<DepositResponse> response = restTemplate.postForEntity(
                url("/simulator/deposits"), request, DepositResponse.class);

        assertThat(response.getStatusCode().value()).isEqualTo(201);
        DepositResponse body = response.getBody();
        assertThat(body).isNotNull();
        assertThat(body.externalReference()).isNotBlank();
        assertThat(body.status()).isEqualTo("CREDITED");

        ExternalDeposit persisted = depositRepository.findByExternalReference(body.externalReference())
                .orElseThrow();
        assertThat(persisted.getStatus().name()).isEqualTo("CREDITED");
        assertThat(persisted.getAccountRef()).isEqualTo("acct-3");
        assertThat(persisted.getAmountMinor()).isEqualTo(12000);
    }
}
