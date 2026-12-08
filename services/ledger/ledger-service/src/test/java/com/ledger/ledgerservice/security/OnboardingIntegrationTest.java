package com.ledger.ledgerservice.security;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.ledger.ledgerservice.domain.Account;
import com.ledger.ledgerservice.domain.AccountStatus;
import com.ledger.ledgerservice.repository.AccountRepository;
import com.ledger.ledgerservice.repository.TransactionRepository;
import com.ledger.ledgerservice.service.OnboardingService;
import com.ledger.ledgerservice.testsupport.StubHoldsService;
import com.ledger.ledgerservice.testsupport.TestJwtIssuer;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * First-login onboarding ({@code POST /accounts/onboarding}) over real HTTP: one owned account
 * plus exactly one welcome deposit per user, even under concurrent calls, and the
 * {@code welcome-} idempotency-key prefix reserved for internal use.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "fx.transfer-sweep.enabled=false")
@ActiveProfiles("test")
class OnboardingIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16")
            .withDatabaseName("ledger_db")
            .withUsername("ledger")
            .withPassword("ledger");

    static TestJwtIssuer issuer;
    static HttpServer stubHoldsService;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) throws IOException {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        stubHoldsService = StubHoldsService.startAlwaysZero(registry);
        issuer = TestJwtIssuer.start(registry);
    }

    @AfterAll
    static void stopStubs() {
        issuer.stop();
    }

    @LocalServerPort
    int port;

    @Autowired
    AccountRepository accountRepository;

    @Autowired
    TransactionRepository transactionRepository;

    @Autowired
    ObjectMapper objectMapper;

    final HttpClient http = HttpClient.newHttpClient();

    String user;

    @BeforeEach
    void freshUser() {
        user = "Carol." + UUID.randomUUID().toString().substring(0, 6);
    }

    private Resp onboard(String token, String currency) throws Exception {
        return post("/accounts/onboarding", token, Map.of("currency", currency), Map.of());
    }

    @Test
    void firstOnboardingCreatesAnOwnedAccountWithTheWelcomeDeposit() throws Exception {
        Resp r = onboard(issuer.userToken(user), "EUR");
        assertThat(r.status()).isEqualTo(201);
        String ref = r.json().get("accountRef").asText();
        assertThat(ref).isEqualTo(OnboardingService.baseRef(user, "EUR"));
        assertThat(ref).matches("[a-z0-9-]+-eur");
        assertThat(r.json().get("ownerUsername").asText()).isEqualTo(user);
        assertThat(r.json().get("balanceMinor").asLong()).isEqualTo(100_000L);
        assertThat(transactionRepository.findByIdempotencyKey("welcome-" + user)).isPresent();
    }

    @Test
    void secondOnboardingIs409AndPaysNothingMore() throws Exception {
        String token = issuer.userToken(user);
        String ref = onboard(token, "USD").json().get("accountRef").asText();
        Resp again = onboard(token, "GBP");
        assertThat(again.status()).isEqualTo(409);
        assertThat(again.json().get("error").asText()).isEqualTo("Already onboarded");
        assertThat(accountRepository.findByOwnerUsernameOrderByAccountRefAsc(user)).hasSize(1);
        assertThat(accountRepository.findByAccountRef(ref).orElseThrow().getBalanceMinor()).isEqualTo(100_000L);
    }

    @Test
    void concurrentOnboardingYieldsOneAccountAndOneDeposit() throws Exception {
        String token = issuer.userToken(user);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(4);
        List<java.util.concurrent.Future<Resp>> calls = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            calls.add(pool.submit(() -> onboard(token, "USD")));
        }
        List<Resp> responses = new ArrayList<>();
        for (var f : calls) {
            responses.add(f.get());
        }
        pool.shutdown();
        assertOneAccountAndOneWelcome(responses);
    }

    @Test
    void concurrentOnboardingInDifferentCurrenciesYieldsOneAccountAndOneDeposit() throws Exception {
        String token = issuer.userToken(user);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(4);
        List<java.util.concurrent.Future<Resp>> calls = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            String currency = i % 2 == 0 ? "USD" : "EUR";
            calls.add(pool.submit(() -> onboard(token, currency)));
        }
        List<Resp> responses = new ArrayList<>();
        for (var f : calls) {
            responses.add(f.get());
        }
        pool.shutdown();
        assertOneAccountAndOneWelcome(responses);
    }

    @Test
    void anOwnedBaseRefWithoutAWelcomeIsReusedNotSuffixed() throws Exception {
        String ref = OnboardingService.baseRef(user, "USD");
        accountRepository.save(new Account(UUID.randomUUID(), ref, null, "USD", 0L, AccountStatus.ACTIVE, UUID.randomUUID(), user));
        Resp r = onboard(issuer.userToken(user), "USD");
        assertThat(r.status()).isEqualTo(201);
        assertThat(r.json().get("accountRef").asText()).isEqualTo(ref);
        assertThat(accountRepository.findByOwnerUsernameOrderByAccountRefAsc(user)).hasSize(1);
        assertThat(accountRepository.findByAccountRef(ref + "-2")).isEmpty();
    }

    private void assertOneAccountAndOneWelcome(List<Resp> responses) {
        assertThat(responses).allMatch(r -> r.status() == 201 || r.status() == 409);
        assertThat(responses).anyMatch(r -> r.status() == 201);
        responses.stream().filter(r -> r.status() == 409)
                .forEach(r -> assertThat(r.json().get("error").asText()).isEqualTo("Already onboarded"));
        var accounts = accountRepository.findByOwnerUsernameOrderByAccountRefAsc(user);
        assertThat(accounts).hasSize(1);
        assertThat(accounts.get(0).getBalanceMinor()).isEqualTo(100_000L);
        assertThat(transactionRepository.findAll())
                .filteredOn(t -> t.getIdempotencyKey().equals("welcome-" + user))
                .hasSize(1);
    }

    @Test
    void aRefTakenBySomeoneElseGetsANumericSuffix() throws Exception {
        String base = OnboardingService.baseRef(user, "USD");
        accountRepository.save(new Account(UUID.randomUUID(), base, null, "USD", 0L, AccountStatus.ACTIVE, null, "someone-else"));
        Resp r = onboard(issuer.userToken(user), "USD");
        assertThat(r.status()).isEqualTo(201);
        assertThat(r.json().get("accountRef").asText()).isEqualTo(base + "-2");
    }

    @Test
    void recoveryCompletesTheDepositForAUserWhoHasAnAccountButNoWelcome() throws Exception {
        String ref = OnboardingService.baseRef(user, "USD");
        accountRepository.save(new Account(UUID.randomUUID(), ref, null, "USD", 0L, AccountStatus.ACTIVE, UUID.randomUUID(), user));
        Resp r = onboard(issuer.userToken(user), "EUR");
        assertThat(r.status()).isEqualTo(201);
        assertThat(r.json().get("accountRef").asText()).isEqualTo(ref);
        assertThat(r.json().get("balanceMinor").asLong()).isEqualTo(100_000L);
    }

    @Test
    void aUserWhoseOnlyAccountHasTransactionsIs409AndGetsNoDeposit() throws Exception {
        String ref = OnboardingService.baseRef(user, "USD");
        String funder = "w-funder-" + UUID.randomUUID().toString().substring(0, 8);
        accountRepository.save(new Account(UUID.randomUUID(), funder, null, "USD", 1_000L, AccountStatus.ACTIVE, null, null));
        accountRepository.save(new Account(UUID.randomUUID(), ref, null, "USD", 0L, AccountStatus.ACTIVE, UUID.randomUUID(), user));
        Resp paid = post("/transactions", null, Map.of("debitAccountRef", funder, "creditAccountRef", ref,
                "amountMinor", 500, "currency", "USD"), Map.of("Idempotency-Key", UUID.randomUUID().toString()));
        assertThat(paid.status()).isEqualTo(201);

        Resp r = onboard(issuer.userToken(user), "USD");
        assertThat(r.status()).isEqualTo(409);
        assertThat(r.json().get("error").asText()).isEqualTo("Already onboarded");
        assertThat(accountRepository.findByAccountRef(ref).orElseThrow().getBalanceMinor()).isEqualTo(500L);
        assertThat(transactionRepository.findByIdempotencyKey(OnboardingService.welcomeKey(user))).isEmpty();
    }

    @Test
    void aUserWhoOwnsTwoAccountsIs409AndGetsNoDeposit() throws Exception {
        UUID group = UUID.randomUUID();
        accountRepository.save(new Account(UUID.randomUUID(), OnboardingService.baseRef(user, "USD"), null, "USD", 0L, AccountStatus.ACTIVE, group, user));
        accountRepository.save(new Account(UUID.randomUUID(), OnboardingService.baseRef(user, "EUR"), null, "EUR", 0L, AccountStatus.ACTIVE, group, user));
        Resp r = onboard(issuer.userToken(user), "USD");
        assertThat(r.status()).isEqualTo(409);
        assertThat(transactionRepository.findByIdempotencyKey(OnboardingService.welcomeKey(user))).isEmpty();
        assertThat(accountRepository.findByOwnerUsernameOrderByAccountRefAsc(user))
                .allMatch(a -> a.getBalanceMinor() == 0L);
    }

    @Test
    void aUserWhoseOnlyAccountIsNotActiveIs409AndGetsNoDeposit() throws Exception {
        String ref = OnboardingService.baseRef(user, "USD");
        accountRepository.save(new Account(UUID.randomUUID(), ref, null, "USD", 0L, AccountStatus.FROZEN, UUID.randomUUID(), user));
        Resp r = onboard(issuer.userToken(user), "USD");
        assertThat(r.status()).isEqualTo(409);
        assertThat(transactionRepository.findByIdempotencyKey(OnboardingService.welcomeKey(user))).isEmpty();
        assertThat(accountRepository.findByAccountRef(ref).orElseThrow().getBalanceMinor()).isZero();
    }

    @Test
    void theSeededDemoUserAliceWithTwoAccountsIs409() throws Exception {
        assertThat(accountRepository.findByOwnerUsernameOrderByAccountRefAsc("alice")).hasSize(2);
        Resp r = onboard(issuer.userToken("alice"), "USD");
        assertThat(r.status()).isEqualTo(409);
        assertThat(transactionRepository.findByIdempotencyKey(OnboardingService.welcomeKey("alice"))).isEmpty();
    }

    @Test
    void aVeryLongUsernameGetsAHashedWelcomeKeyThatFitsTheColumn() {
        String longName = "u".repeat(300);
        String key = OnboardingService.welcomeKey(longName);
        assertThat(key).startsWith(OnboardingService.WELCOME_KEY_PREFIX).hasSizeLessThanOrEqualTo(255);
        assertThat(key).isEqualTo(OnboardingService.welcomeKey(longName));
        assertThat(key).isNotEqualTo(OnboardingService.welcomeKey("u".repeat(301)));
        assertThat(key).matches("welcome-[0-9a-f]{64}");
        assertThat(OnboardingService.welcomeKey("carol")).isEqualTo("welcome-carol");
        String atLimit = "v".repeat(255 - OnboardingService.WELCOME_KEY_PREFIX.length());
        assertThat(OnboardingService.welcomeKey(atLimit)).isEqualTo("welcome-" + atLimit);
    }

    @Test
    void usernamesThatWouldProduceAClearingRefArePrefixed() {
        assertThat(OnboardingService.baseRef("external-clearing", "USD")).isEqualTo("u-external-clearing-usd");
        assertThat(OnboardingService.baseRef("A b@c", "GBP")).isEqualTo("a-b-c-gbp");
        assertThat(OnboardingService.baseRef("Merchant-Jo", "USD")).isEqualTo("u-merchant-jo-usd");
    }

    @Test
    void unsupportedCurrencyAndInternalCallersAre400() throws Exception {
        assertThat(onboard(issuer.userToken(user), "JPY").status()).isEqualTo(400);
        assertThat(onboard(null, "USD").status()).isEqualTo(400);
    }

    @Test
    void anExternalCallerCannotUseAWelcomeIdempotencyKey() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        accountRepository.save(new Account(UUID.randomUUID(), "w-a-" + suffix, null, "USD", 1_000L, AccountStatus.ACTIVE, null, null));
        accountRepository.save(new Account(UUID.randomUUID(), "w-b-" + suffix, null, "USD", 0L, AccountStatus.ACTIVE, null, null));
        Resp r = post("/transactions", null, Map.of("debitAccountRef", "w-a-" + suffix, "creditAccountRef", "w-b-" + suffix,
                "amountMinor", 1, "currency", "USD"), Map.of("Idempotency-Key", "welcome-" + suffix));
        assertThat(r.status()).isEqualTo(403);
        assertThat(r.json().get("error").asText()).contains("prefix reserved for internal");
    }

    // ---- helpers ------------------------------------------------------------------------------

    record Resp(int status, JsonNode json) {
    }

    private Resp post(String path, String token, Map<String, ?> body, Map<String, String> headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri(path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)));
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        headers.forEach(b::header);
        return send(b);
    }

    private Resp send(HttpRequest.Builder b) throws Exception {
        HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        JsonNode json = r.body() == null || r.body().isBlank()
                ? objectMapper.nullNode() : objectMapper.readTree(r.body());
        return new Resp(r.statusCode(), json);
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }
}
