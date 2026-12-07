package com.ledger.ledgerservice.api;

import com.ledger.ledgerservice.domain.Account;
import com.ledger.ledgerservice.domain.AccountStatus;
import com.ledger.ledgerservice.repository.AccountRepository;
import com.ledger.ledgerservice.testsupport.StubHoldsService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * HTTP-level rules of {@code POST /transactions} that live in TransactionController / the
 * exception handler rather than the service: internal-caller gating of clearing accounts (C1)
 * and reserved idempotency keys (M2), and request validation (M4). Each test uses its own
 * random account refs, so no cleanup between tests is needed.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "fx.transfer-sweep.enabled=false")
@ActiveProfiles("test")
class TransactionControllerIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16")
            .withDatabaseName("ledger_db")
            .withUsername("ledger")
            .withPassword("ledger");

    static HttpServer stubHoldsService;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        stubHoldsService = StubHoldsService.startAlwaysZero(registry);
    }

    @LocalServerPort
    int port;

    @Autowired
    AccountRepository accountRepository;

    TestRestTemplate restTemplate = new TestRestTemplate();

    String alice;
    String bob;

    @BeforeEach
    void seedAccounts() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        alice = "ctl-alice-" + suffix;
        bob = "ctl-bob-" + suffix;
        accountRepository.save(new Account(UUID.randomUUID(), alice, null, "USD", 10_000L, AccountStatus.ACTIVE, null));
        accountRepository.save(new Account(UUID.randomUUID(), bob, null, "USD", 0L, AccountStatus.ACTIVE, null));
    }

    // ---- amounts are whole minor units -------------------------------------------------------

    @Test
    void aFractionalAmountIsRejectedWith400AndPostsNothing() {
        // 1.9 used to be truncated to 1 and posted. A fraction written as 1.0 is refused too.
        for (String amount : new String[] {"1.9", "1.0", "0.5", "\"1.9\""}) {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.set("Idempotency-Key", "fraction-" + alice);
            String json = "{\"debitAccountRef\":\"" + alice + "\",\"creditAccountRef\":\"" + bob
                    + "\",\"amountMinor\":" + amount + ",\"currency\":\"USD\"}";

            ResponseEntity<String> response = restTemplate.postForEntity(
                    "http://localhost:" + port + "/transactions", new HttpEntity<>(json, headers), String.class);

            assertThat(response.getStatusCode()).as("amount %s", amount).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(balanceOf(alice)).isEqualTo(10_000L);
            assertThat(balanceOf(bob)).isZero();
        }

        // The key was not claimed: a whole amount posts under it.
        var response = post(body(alice, bob, 2L, "USD"), "fraction-" + alice, null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(balanceOf(alice)).isEqualTo(9_998L);
        assertThat(balanceOf(bob)).isEqualTo(2L);
    }

    // ---- C1: clearing accounts -------------------------------------------------------------

    @Test
    void debitingAClearingAccountWithoutTheInternalCallerHeaderIsForbiddenAndMintsNothing() {
        long clearingBefore = balanceOf("external-clearing-USD");

        var response = post(body("external-clearing-USD", alice, 100_000_000L, "USD"), "c1-mint-" + alice, null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(response.getBody()).containsKey("error");
        assertThat(balanceOf(alice)).isEqualTo(10_000L);
        assertThat(balanceOf("external-clearing-USD")).isEqualTo(clearingBefore);
    }

    @Test
    void creditingAClearingAccountWithoutTheInternalCallerHeaderIsForbidden() {
        var response = post(body(alice, "fx-clearing-USD", 100L, "USD"), "c1-credit-" + alice, null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(balanceOf(alice)).isEqualTo(10_000L);
    }

    @Test
    void aClientMayCreditTheExternalRailToStartAWithdrawal() {
        long clearingBefore = balanceOf("external-clearing-USD");

        var response = post(body(alice, "external-clearing-USD", 300L, "USD"), "c1-withdraw-" + alice, null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(balanceOf(alice)).isEqualTo(9_700L);
        assertThat(balanceOf("external-clearing-USD")).isEqualTo(clearingBefore + 300L);
    }

    @Test
    void aClientCannotWithdrawMoreThanItsOwnBalanceToTheExternalRail() {
        var response = post(body(alice, "external-clearing-USD", 1_000_000L, "USD"), "c1-overdraw-" + alice, null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(balanceOf(alice)).isEqualTo(10_000L);
    }

    @Test
    void aBlankInternalCallerHeaderDoesNotCount() {
        var response = post(body("external-clearing-USD", alice, 100L, "USD"), "c1-blank-" + alice,
                Map.of("X-Internal-Caller", "  "));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void anInternalCallerMayPostAgainstAClearingAccount() {
        var response = post(body("external-clearing-USD", alice, 500L, "USD"), "external-deposit-" + alice,
                Map.of("X-Internal-Caller", "gateway-simulator"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(balanceOf(alice)).isEqualTo(10_500L);
    }

    @Test
    void ordinaryTransfersNeedNoInternalCallerHeader() {
        var response = post(body(alice, bob, 500L, "USD"), "plain-" + alice, null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(balanceOf(bob)).isEqualTo(500L);
    }

    // ---- M2: reserved idempotency-key prefixes ---------------------------------------------

    @Test
    void anExternalCallerCannotPreClaimAnInternalIdempotencyKey() {
        String reservedKey = "admin-reversal-" + UUID.randomUUID();

        var response = post(body(alice, bob, 1L, "USD"), reservedKey, null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(balanceOf(alice)).isEqualTo(10_000L);
        assertThat(post(body(alice, bob, 1L, "USD"), "fx-leg1-" + UUID.randomUUID(), null).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(post(body(alice, bob, 1L, "USD"), "external-deposit-x" + alice, null).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(post(body(alice, bob, 1L, "USD"), "hold-capture-" + UUID.randomUUID(), null).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void aHoldCaptureKeyIsAcceptedTogetherWithTheCaptureHoldIdHeader() {
        UUID holdId = UUID.randomUUID();

        var response = post(body(alice, bob, 600L, "USD"), "hold-capture-" + holdId,
                Map.of("X-Capture-Hold-Id", holdId.toString()));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(balanceOf(bob)).isEqualTo(600L);
    }

    // ---- M4 / C2: validation ---------------------------------------------------------------

    @Test
    void debitAndCreditBeingTheSameAccountIsRejectedWith400() {
        var response = post(body(alice, alice, 100L, "USD"), "same-" + alice, null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(balanceOf(alice)).isEqualTo(10_000L);
    }

    @Test
    void nonPositiveAmountsAreRejectedWith400() {
        assertThat(post(body(alice, bob, 0L, "USD"), "zero-" + alice, null).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(post(body(alice, bob, -5L, "USD"), "neg-" + alice, null).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(balanceOf(alice)).isEqualTo(10_000L);
    }

    @Test
    void malformedCurrencyAndMissingRefsAreRejectedWith400() {
        assertThat(post(body(alice, bob, 1L, "usd"), "lc-" + alice, null).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(post(body(alice, bob, 1L, "USDX"), "long-" + alice, null).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(post(body(alice, bob, 1L, null), "nullccy-" + alice, null).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(post(body(null, bob, 1L, "USD"), "nullref-" + alice, null).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void anIdempotencyKeyLongerThanTheColumnIsRejectedWith400() {
        var response = post(body(alice, bob, 1L, "USD"), "k".repeat(256), null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void aCurrencyThatDoesNotMatchTheAccountsIsRejectedWith422() {
        var response = post(body(alice, bob, 100L, "GBP"), "ccy-" + alice, null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(balanceOf(alice)).isEqualTo(10_000L);
    }

    @Test
    void unknownStatusFiltersAreRejectedWith400() {
        assertThat(restTemplate.getForEntity(url("/transactions?status=BOGUS"), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(restTemplate.getForEntity(url("/accounts?status=BOGUS"), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void createAccountWithoutAnAccountRefIsRejectedWith400() {
        Map<String, Object> request = new HashMap<>();
        request.put("currency", "USD");

        var response = restTemplate.postForEntity(url("/accounts"), request, Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    private Map<String, Object> body(String debit, String credit, long amountMinor, String currency) {
        Map<String, Object> body = new HashMap<>();
        body.put("debitAccountRef", debit);
        body.put("creditAccountRef", credit);
        body.put("amountMinor", amountMinor);
        body.put("currency", currency);
        body.put("description", "controller test");
        return body;
    }

    @SuppressWarnings("rawtypes")
    private ResponseEntity<Map> post(Map<String, Object> body, String idempotencyKey, Map<String, String> extraHeaders) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.add("Idempotency-Key", idempotencyKey);
        if (extraHeaders != null) {
            extraHeaders.forEach(headers::add);
        }
        return restTemplate.postForEntity(url("/transactions"), new HttpEntity<>(body, headers), Map.class);
    }

    private String url(String path) {
        return "http://localhost:" + port + path;
    }

    private long balanceOf(String accountRef) {
        return accountRepository.findByAccountRef(accountRef).orElseThrow().getBalanceMinor();
    }
}
