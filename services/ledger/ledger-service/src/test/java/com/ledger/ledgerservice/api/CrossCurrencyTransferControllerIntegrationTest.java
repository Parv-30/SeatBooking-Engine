package com.ledger.ledgerservice.api;

import com.ledger.ledgerservice.domain.Account;
import com.ledger.ledgerservice.domain.AccountStatus;
import com.ledger.ledgerservice.fx.CreateCrossCurrencyTransferRequest;
import com.ledger.ledgerservice.fx.PendingFxTransfer;
import com.ledger.ledgerservice.fx.PendingFxTransferRepository;
import com.ledger.ledgerservice.repository.AccountRepository;
import com.ledger.ledgerservice.testsupport.StubHoldsService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "fx.transfer-sweep.enabled=false")
@ActiveProfiles("test")
class CrossCurrencyTransferControllerIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16.4")
            .withDatabaseName("ledger_db")
            .withUsername("ledger")
            .withPassword("ledger");

    static HttpServer stubFxService;
    static HttpServer stubHoldsService;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) throws Exception {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);

        stubHoldsService = StubHoldsService.startAlwaysZero(registry);

        stubFxService = HttpServer.create(new InetSocketAddress(0), 0);
        stubFxService.createContext("/conversions/quote", exchange -> {
            String body = "{\"quoteId\":\"" + UUID.randomUUID() + "\","
                    + "\"rateUsed\":0.92000000,\"expiresAt\":\"2099-01-01T00:00:00Z\",\"stale\":false}";
            byte[] response = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        stubFxService.start();
        registry.add("fx.base-url", () -> "http://localhost:" + stubFxService.getAddress().getPort());
    }

    @LocalServerPort
    int port;

    @Autowired
    AccountRepository accountRepository;

    @Autowired
    PendingFxTransferRepository pendingFxTransferRepository;

    TestRestTemplate restTemplate = new TestRestTemplate();

    @BeforeEach
    void seedAccounts() {
        seedIfAbsent("cc-ctrl-source", "USD", 50_000L);
        seedIfAbsent("cc-ctrl-dest", "EUR", 0L);
        seedIfAbsent("cc-ctrl-source-bad", "USD", 50_000L);
        seedIfAbsent("cc-ctrl-dest-frozen", "EUR", 0L, AccountStatus.FROZEN);
        seedIfAbsent("fx-clearing-USD", "USD", 0L);
        seedIfAbsent("fx-clearing-EUR", "EUR", 0L);
        seedIfAbsent("cc-ctrl-other-usd", "USD", 0L);
        seedIfAbsent("cc-ctrl-poor", "USD", 10L);
    }

    private void seedIfAbsent(String ref, String currency, long balance) {
        seedIfAbsent(ref, currency, balance, AccountStatus.ACTIVE);
    }

    private void seedIfAbsent(String ref, String currency, long balance, AccountStatus status) {
        if (accountRepository.findByAccountRef(ref).isEmpty()) {
            accountRepository.save(new Account(UUID.randomUUID(), ref, null, currency,
                    balance, status, null));
        }
    }

    @Test
    void postTransfersCrossCurrencyReturns200AndACompletedStatus() {
        var request = new CreateCrossCurrencyTransferRequest(
                "cc-ctrl-source", "cc-ctrl-dest", 5_000L, "cc-ctrl-test-1");

        var response = restTemplate.postForEntity(
                "http://localhost:" + port + "/transfers/cross-currency", request, Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsEntry("status", "COMPLETED");
    }

    @Test
    void postTransfersCrossCurrencyReturns422WhenDestAccountIsNotActive() {
        // Dest account "cc-ctrl-dest-frozen" exists (so the up-front currency lookup succeeds
        // and a PendingFxTransfer row is created) but is FROZEN, so leg2 posting fails with
        // AccountNotActiveException and the saga compensates leg1. The transfer is processed
        // (the API did what it safely could) but did not complete, so the caller should see a
        // non-2xx-success-implying status: 422.
        var request = new CreateCrossCurrencyTransferRequest(
                "cc-ctrl-source-bad", "cc-ctrl-dest-frozen", 5_000L, "cc-ctrl-test-2");

        var response = restTemplate.postForEntity(
                "http://localhost:" + port + "/transfers/cross-currency", request, Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(response.getBody()).containsEntry("status", "COMPENSATED");
        assertThat(response.getBody()).containsKey("errorMessage");
    }

    private org.springframework.http.ResponseEntity<Map> post(Object body) {
        return restTemplate.postForEntity(
                "http://localhost:" + port + "/transfers/cross-currency", body, Map.class);
    }

    @Test
    void clearingAccountAsSourceIsRejectedWith400() {
        var response = post(new CreateCrossCurrencyTransferRequest(
                "fx-clearing-USD", "cc-ctrl-dest", 100_000_000L, "cc-ctrl-clearing-src"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(accountRepository.findByAccountRef("cc-ctrl-dest").orElseThrow().getBalanceMinor())
                .isGreaterThanOrEqualTo(0L);
        assertThat(pendingFxTransferRepository.findByIdempotencyKey("cc-ctrl-clearing-src")).isEmpty();
    }

    @Test
    void clearingAccountAsDestinationIsRejectedWith400() {
        var response = post(new CreateCrossCurrencyTransferRequest(
                "cc-ctrl-source", "fx-clearing-EUR", 1_000L, "cc-ctrl-clearing-dst"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void sameAccountSameCurrencyAndNonPositiveAmountAreRejectedWith400() {
        assertThat(post(new CreateCrossCurrencyTransferRequest(
                "cc-ctrl-source", "cc-ctrl-source", 1_000L, "cc-ctrl-same-acct")).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(post(new CreateCrossCurrencyTransferRequest(
                "cc-ctrl-source", "cc-ctrl-other-usd", 1_000L, "cc-ctrl-same-ccy")).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(post(new CreateCrossCurrencyTransferRequest(
                "cc-ctrl-source", "cc-ctrl-dest", 0L, "cc-ctrl-zero")).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(post(Map.of("sourceAccountRef", "cc-ctrl-source", "destAccountRef", "cc-ctrl-dest",
                "sourceAmountMinor", 1_000)).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST); // missing idempotencyKey
    }

    @Test
    void leg1FailureReturns422FailedAndDoesNotCreditTheSource() {
        var response = post(new CreateCrossCurrencyTransferRequest(
                "cc-ctrl-poor", "cc-ctrl-dest", 10_000_000L, "cc-ctrl-leg1-fail"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(response.getBody()).containsEntry("status", "FAILED");
        assertThat(accountRepository.findByAccountRef("cc-ctrl-poor").orElseThrow().getBalanceMinor())
                .isEqualTo(10L);
    }

    @Test
    void reusingAKeyWithADifferentBodyReturns409() {
        assertThat(post(new CreateCrossCurrencyTransferRequest(
                "cc-ctrl-source", "cc-ctrl-dest", 100L, "cc-ctrl-conflict")).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        var response = post(new CreateCrossCurrencyTransferRequest(
                "cc-ctrl-source", "cc-ctrl-dest", 200L, "cc-ctrl-conflict"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void replayOfAnInProgressTransferReturns202() {
        // A row still PENDING (saga in flight on another request/instance). Rows created before
        // V10 have no request hash, so the replay is accepted without a body comparison.
        pendingFxTransferRepository.save(new PendingFxTransfer(UUID.randomUUID(), "cc-ctrl-in-progress",
                UUID.randomUUID(), "cc-ctrl-source", "cc-ctrl-dest", 1_000L,
                new BigDecimal("0.92000000"), 920L, Instant.now().plusSeconds(60)));

        var response = post(new CreateCrossCurrencyTransferRequest(
                "cc-ctrl-source", "cc-ctrl-dest", 1_000L, "cc-ctrl-in-progress"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(response.getBody()).containsEntry("status", "PENDING");
    }
}
