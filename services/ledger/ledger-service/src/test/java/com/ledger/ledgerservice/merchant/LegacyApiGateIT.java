package com.ledger.ledgerservice.merchant;

import com.ledger.ledgerservice.service.IdempotencyHasher;
import com.ledger.ledgerservice.service.PostingOptions;
import com.ledger.ledgerservice.service.TransactionPoster;
import com.ledger.ledgerservice.testsupport.ProviderPostingFixture;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.ledger.ledgerservice.merchant.MerchantTestSupport.send;
import static com.ledger.ledgerservice.testsupport.ProviderPostingFixture.CLEARING;
import static com.ledger.ledgerservice.testsupport.ProviderPostingFixture.REVENUE;
import static org.assertj.core.api.Assertions.assertThat;

/** The SeatFlow setting: no legacy route answers, so nothing outside can post a transaction. */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "holds.enabled=false", "ledger.outbox.enabled=false", "ledger.api.legacy.enabled=false"})
@ActiveProfiles("test")
class LegacyApiGateIT {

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

    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionPoster poster;
    @Autowired IdempotencyHasher hasher;
    @Autowired @Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping mappings;

    private static final Map<String, String> INTERNAL = Map.of("X-Internal-Caller", "x",
            "Content-Type", "application/json");

    private void assertNotFound(String method, String path, Map<String, String> headers, String body) {
        HttpResponse<String> response = send(port, method, path, headers, body);
        assertThat(response.statusCode()).as(method + " " + path).isEqualTo(404);
        // The gate's 404, not one from a controller that was reached.
        assertThat(response.body()).as(method + " " + path).doesNotContain("Account not found");
    }

    @Test
    void everyLegacyRouteAnswers404() {
        assertNotFound("GET", "/accounts", Map.of(), null);
        assertNotFound("GET", "/accounts/" + REVENUE, Map.of(), null);
        assertNotFound("POST", "/accounts", INTERNAL, "{\"accountRef\":\"x-1\",\"currency\":\"INR\"}");
        assertNotFound("POST", "/accounts/onboarding", INTERNAL, "{\"currency\":\"USD\"}");
        assertNotFound("GET", "/wallets/" + UUID.randomUUID() + "/accounts", Map.of(), null);
        assertNotFound("GET", "/transactions", Map.of(), null);
        assertNotFound("GET", "/transactions/" + UUID.randomUUID(), Map.of(), null);
        assertNotFound("POST", "/transactions/" + UUID.randomUUID() + "/reverse", INTERNAL, null);
        assertNotFound("POST", "/transfers/cross-currency", INTERNAL, "{}");
        assertNotFound("GET", "/reconciliation/runs", Map.of(), null);
        assertNotFound("POST", "/reconciliation/runs", Map.of(), null);
        assertNotFound("DELETE", "/accounts", Map.of(), null);

        assertThat(send(port, "GET", "/actuator/health", Map.of(), null).statusCode()).isEqualTo(200);
    }

    @Test
    void anotherSpellingOfALegacyPathDoesNotGetThrough() {
        for (String path : List.of("/%61ccounts", "//accounts", "/accounts;a=b", "/x/../accounts",
                "/./accounts", "/accounts/", "/reconciliation;a=b/runs", "/%72econciliation/runs")) {
            assertNotFound("GET", path, Map.of(), null);
        }
    }

    @Test
    void dotSegmentsDoNotCarryARequestAroundTheGate() {
        // Tomcat resolves these away from the legacy root; Spring still routes them to it.
        for (String path : List.of("/accounts/%2e%2e", "/accounts/%2e%2e/lookup", "/accounts/..;/lookup",
                "/accounts/..;", "/%61ccounts/%2E%2E/lookup", "/wallets/%2e%2e/accounts",
                "/transactions/%2e%2e", "/transactions/..;")) {
            assertNotFound("GET", path, Map.of(), null);
        }
        assertNotFound("POST", "/transactions/%2e%2e/reverse", INTERNAL, null);
    }

    @Test
    void noOutsideClientCanClaimAProviderPostingKey() {
        String chargeKey = "pay:" + UUID.randomUUID();
        String refundKey = "rfnd:" + UUID.randomUUID();
        String body = "{\"debitAccountRef\":\"" + CLEARING + "\",\"creditAccountRef\":\"" + REVENUE
                + "\",\"amountMinor\":100,\"currency\":\"INR\",\"transactionType\":\"CHARGE\"}";
        for (String key : List.of(chargeKey, refundKey)) {
            for (String path : List.of("/transactions", "/%74ransactions", "//transactions", "/transactions;a=b")) {
                assertNotFound("POST", path, Map.of("X-Internal-Caller", "x", "Idempotency-Key", key,
                        "Content-Type", "application/json"), body);
                assertNotFound("POST", path, Map.of("Idempotency-Key", key,
                        "Content-Type", "application/json"), body);
            }
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM transactions WHERE idempotency_key IN (?, ?)",
                Integer.class, chargeKey, refundKey)).isZero();

        // The in-process provider path still owns both keys.
        var fixture = new ProviderPostingFixture(poster, hasher, jdbc);
        UUID charge = fixture.post(CLEARING, REVENUE, 100, "CHARGE", chargeKey,
                PostingOptions.charging("booking-1", "{}"));
        fixture.refund(charge, 40, refundKey);
        assertThat(fixture.refundedMinor(charge)).isEqualTo(40);
    }

    @Test
    void everyApplicationRouteIsEitherGatedOrTheProviderApi() {
        List<String> patterns = mappings.getHandlerMethods().keySet().stream()
                .flatMap(info -> info.getPatternValues().stream())
                .toList();

        assertThat(patterns).isNotEmpty().allSatisfy(pattern -> assertThat(pattern)
                .matches("/(transactions|accounts|wallets|transfers|reconciliation|v1)(/.*)?|/error"));
    }
}
