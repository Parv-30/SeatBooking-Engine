package com.ledger.ledgerservice.security;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.ledger.ledgerservice.domain.Account;
import com.ledger.ledgerservice.domain.AccountStatus;
import com.ledger.ledgerservice.holds.HoldsServiceClient;
import com.ledger.ledgerservice.repository.AccountRepository;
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
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * End-to-end ownership rules (CallerContext / AccountAccessGuard) over real HTTP, with tokens
 * minted by {@link TestJwtIssuer} and verified by the production NimbusJwtDecoder. No
 * Authorization header = INTERNAL (unrestricted); a non-admin token = USER (scoped to accounts
 * whose owner_username is its preferred_username); a token with realm role "admin" = ADMIN.
 * Each test uses fresh random usernames/refs, so tests are independent.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "fx.transfer-sweep.enabled=false")
@ActiveProfiles("test")
class AccountOwnershipIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16")
            .withDatabaseName("ledger_db")
            .withUsername("ledger")
            .withPassword("ledger");

    static TestJwtIssuer issuer;
    static HttpServer stubHoldsService;
    static HttpServer stubFxService;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) throws IOException {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        stubHoldsService = StubHoldsService.startAlwaysZero(registry);
        issuer = TestJwtIssuer.start(registry);

        stubFxService = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stubFxService.createContext("/conversions/quote", exchange -> {
            byte[] body = ("{\"quoteId\":\"" + UUID.randomUUID() + "\","
                    + "\"rateUsed\":0.92000000,\"expiresAt\":\"2099-01-01T00:00:00Z\",\"stale\":false}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        stubFxService.start();
        registry.add("fx.base-url", () -> "http://127.0.0.1:" + stubFxService.getAddress().getPort());
    }

    @AfterAll
    static void stopStubs() {
        issuer.stop();
        stubFxService.stop(0);
    }

    @LocalServerPort
    int port;

    @Autowired
    AccountRepository accountRepository;

    @Autowired
    ObjectMapper objectMapper;

    @MockitoSpyBean
    HoldsServiceClient holdsServiceClient;

    final HttpClient http = HttpClient.newHttpClient();

    /** Per-test users: "owner" owns ownerUsd/ownerEur (one wallet group); "stranger" owns strangerUsd. */
    String owner;
    String stranger;
    String ownerUsd;
    String ownerEur;
    String strangerUsd;
    String unownedUsd;
    UUID ownerGroup;
    UUID strangerGroup;

    @BeforeEach
    void seed() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        owner = "owner-" + suffix;
        stranger = "stranger-" + suffix;
        ownerUsd = owner + "-usd";
        ownerEur = owner + "-eur";
        strangerUsd = stranger + "-usd";
        unownedUsd = "legacy-" + suffix;
        ownerGroup = UUID.randomUUID();
        strangerGroup = UUID.randomUUID();
        save(ownerUsd, "USD", 100_000L, ownerGroup, owner);
        save(ownerEur, "EUR", 0L, ownerGroup, owner);
        save(strangerUsd, "USD", 100_000L, strangerGroup, stranger);
        save(unownedUsd, "USD", 100_000L, null, null);
    }

    private void save(String ref, String currency, long balance, UUID group, String ownerUsername) {
        accountRepository.save(new Account(UUID.randomUUID(), ref, null, currency, balance,
                AccountStatus.ACTIVE, group, ownerUsername));
    }

    // ---- V11 seed + contract for other services ---------------------------------------------

    @Test
    void v11SeedsTheDemoAccountsWithOwnersAndAliceSharesOneWalletGroup() {
        Account aliceUsd = accountRepository.findByAccountRef("alice-usd").orElseThrow();
        Account aliceEur = accountRepository.findByAccountRef("alice-eur").orElseThrow();
        Account bobUsd = accountRepository.findByAccountRef("bob-usd").orElseThrow();

        assertThat(aliceUsd.getOwnerUsername()).isEqualTo("alice");
        assertThat(aliceUsd.getCurrency()).isEqualTo("USD");
        assertThat(aliceEur.getOwnerUsername()).isEqualTo("alice");
        assertThat(aliceEur.getCurrency()).isEqualTo("EUR");
        assertThat(aliceUsd.getAccountGroupId()).isNotNull().isEqualTo(aliceEur.getAccountGroupId());
        assertThat(bobUsd.getOwnerUsername()).isEqualTo("bob");
        assertThat(bobUsd.getAccountGroupId()).isNotEqualTo(aliceUsd.getAccountGroupId());
        assertThat(accountRepository.findByAccountRef("external-clearing-USD").orElseThrow().getOwnerUsername()).isNull();
    }

    @Test
    void internalCallerWithoutAuthorizationGetsAnyAccountIncludingOwnerUsername() throws Exception {
        Resp r = get("/accounts/" + ownerUsd, null);
        assertThat(r.status).isEqualTo(200);
        assertThat(r.json.get("accountRef").asText()).isEqualTo(ownerUsd);
        assertThat(r.json.get("ownerUsername").asText()).isEqualTo(owner);
        assertThat(r.json.get("currency").asText()).isEqualTo("USD");
        assertThat(r.json.get("balanceMinor").asLong()).isEqualTo(100_000L);

        Resp clearing = get("/accounts/external-clearing-USD", null);
        assertThat(clearing.status).isEqualTo(200);
        assertThat(clearing.json.get("ownerUsername").isNull()).isTrue();
    }

    // ---- token verification -----------------------------------------------------------------

    @Test
    void invalidTokensAre401WithAnErrorBody() throws Exception {
        for (String header : List.of(
                "Bearer " + issuer.expiredToken(owner),
                "Bearer " + issuer.wrongIssuerToken(owner),
                "Bearer " + issuer.foreignSignedToken(owner),
                "Bearer " + issuer.tokenWithoutUsername(),
                "Bearer not-a-jwt",
                "Basic dXNlcjpwYXNz",
                "")) {
            Resp r = send(HttpRequest.newBuilder(uri("/accounts/" + ownerUsd)).header("Authorization", header).GET());
            assertThat(r.status).as(header).isEqualTo(401);
            assertThat(r.json.get("error").asText()).as(header).isNotBlank();
        }
    }

    // ---- GET /accounts/{ref} ----------------------------------------------------------------

    @Test
    void userCanReadOwnAccountButGets404ForOthersUnownedAndMissing() throws Exception {
        String token = issuer.userToken(owner);
        Resp own = get("/accounts/" + ownerUsd, token);
        assertThat(own.status).isEqualTo(200);
        assertThat(own.json.get("ownerUsername").asText()).isEqualTo(owner);

        Resp others = get("/accounts/" + strangerUsd, token);
        Resp unowned = get("/accounts/" + unownedUsd, token);
        Resp clearing = get("/accounts/fx-clearing-USD", token);
        Resp missing = get("/accounts/does-not-exist-" + UUID.randomUUID(), token);
        assertThat(List.of(others.status, unowned.status, clearing.status, missing.status)).containsOnly(404);
        assertThat(others.json.get("error").asText()).isEqualTo("Account not found: " + strangerUsd);
    }

    @Test
    void adminCanReadAnyAccount() throws Exception {
        String admin = issuer.adminToken("admin-" + owner);
        assertThat(get("/accounts/" + strangerUsd, admin).status).isEqualTo(200);
        assertThat(get("/accounts/" + unownedUsd, admin).status).isEqualTo(200);
    }

    // ---- GET /accounts/mine -----------------------------------------------------------------

    @Test
    void mineListsOnlyTheCallersAccounts() throws Exception {
        Resp r = get("/accounts/mine", issuer.userToken(owner));
        assertThat(r.status).isEqualTo(200);
        assertThat(refs(r.json)).containsExactly(ownerEur, ownerUsd);

        Resp alice = get("/accounts/mine", issuer.userToken("alice"));
        assertThat(refs(alice.json)).contains("alice-usd", "alice-eur").doesNotContain("bob-usd");

        Resp admin = get("/accounts/mine", issuer.adminToken("admin-" + owner));
        assertThat(admin.status).isEqualTo(200);
        assertThat(refs(admin.json)).isEmpty();
    }

    @Test
    void mineWithoutAnIdentityIs400() throws Exception {
        Resp r = get("/accounts/mine", null);
        assertThat(r.status).isEqualTo(400);
        assertThat(r.json.get("error").asText()).isNotBlank();
    }

    // ---- GET /accounts ----------------------------------------------------------------------

    @Test
    void listingAllAccountsIsAdminOrInternalOnly() throws Exception {
        Resp user = get("/accounts", issuer.userToken(owner));
        assertThat(user.status).isEqualTo(403);
        assertThat(user.json.get("error").asText()).isNotBlank();

        Resp admin = get("/accounts?accountRef=" + owner, issuer.adminToken("admin-" + owner));
        assertThat(admin.status).isEqualTo(200);
        assertThat(refs(admin.json)).containsExactlyInAnyOrder(ownerUsd, ownerEur);

        assertThat(get("/accounts?accountRef=" + owner, null).status).isEqualTo(200);
    }

    // ---- POST /accounts ---------------------------------------------------------------------

    @Test
    void userCreatedAccountIsOwnedByTheCallerWhateverTheBodySays() throws Exception {
        String ref = owner + "-gbp";
        Resp r = post("/accounts", issuer.userToken(owner),
                Map.of("accountRef", ref, "currency", "GBP", "ownerUsername", stranger), Map.of());
        assertThat(r.status).isEqualTo(201);
        assertThat(r.json.get("ownerUsername").asText()).isEqualTo(owner);
        assertThat(accountRepository.findByAccountRef(ref).orElseThrow().getOwnerUsername()).isEqualTo(owner);
    }

    @Test
    void adminAndInternalMayChooseTheOwner() throws Exception {
        Resp admin = post("/accounts", issuer.adminToken("admin-" + owner),
                Map.of("accountRef", owner + "-adm", "currency", "USD", "ownerUsername", stranger), Map.of());
        assertThat(admin.status).isEqualTo(201);
        assertThat(admin.json.get("ownerUsername").asText()).isEqualTo(stranger);

        Resp internal = post("/accounts", null,
                Map.of("accountRef", owner + "-int", "currency", "USD", "ownerUsername", stranger), Map.of());
        assertThat(internal.status).isEqualTo(201);
        assertThat(internal.json.get("ownerUsername").asText()).isEqualTo(stranger);

        Resp unowned = post("/accounts", null, Map.of("accountRef", owner + "-none", "currency", "USD"), Map.of());
        assertThat(unowned.status).isEqualTo(201);
        assertThat(unowned.json.get("ownerUsername").isNull()).isTrue();
    }

    @Test
    void userMayOnlyJoinTheirOwnOrAFreshWalletGroup() throws Exception {
        String token = issuer.userToken(owner);
        Resp own = post("/accounts", token, Map.of("accountRef", owner + "-gbp", "currency", "GBP",
                "accountGroupId", ownerGroup.toString()), Map.of());
        assertThat(own.status).isEqualTo(201);
        assertThat(own.json.get("accountGroupId").asText()).isEqualTo(ownerGroup.toString());

        Resp fresh = post("/accounts", token, Map.of("accountRef", owner + "-new", "currency", "USD",
                "accountGroupId", UUID.randomUUID().toString()), Map.of());
        assertThat(fresh.status).isEqualTo(201);

        Resp foreign = post("/accounts", token, Map.of("accountRef", owner + "-hijack", "currency", "USD",
                "accountGroupId", strangerGroup.toString()), Map.of());
        assertThat(foreign.status).isEqualTo(403);
        assertThat(accountRepository.findByAccountRef(owner + "-hijack")).isEmpty();
    }

    @Test
    void mineIsAReservedAccountRef() throws Exception {
        Resp r = post("/accounts", null, Map.of("accountRef", "mine", "currency", "USD"), Map.of());
        assertThat(r.status).isEqualTo(400);
        assertThat(accountRepository.findByAccountRef("mine")).isEmpty();
    }

    // ---- GET /wallets/{groupId}/accounts ----------------------------------------------------

    @Test
    void userSeesOnlyWalletGroupsTheyOwnAnAccountIn() throws Exception {
        Resp own = get("/wallets/" + ownerGroup + "/accounts", issuer.userToken(owner));
        assertThat(own.status).isEqualTo(200);
        assertThat(refs(own.json)).containsExactlyInAnyOrder(ownerUsd, ownerEur);

        Resp foreign = get("/wallets/" + strangerGroup + "/accounts", issuer.userToken(owner));
        assertThat(foreign.status).isEqualTo(404);
        Resp unknown = get("/wallets/" + UUID.randomUUID() + "/accounts", issuer.userToken(owner));
        assertThat(unknown.status).isEqualTo(404);

        Resp admin = get("/wallets/" + strangerGroup + "/accounts", issuer.adminToken("admin-" + owner));
        assertThat(admin.status).isEqualTo(200);
        assertThat(refs(admin.json)).containsExactly(strangerUsd);
        assertThat(get("/wallets/" + strangerGroup + "/accounts", null).status).isEqualTo(200);
    }

    // ---- POST /transactions -----------------------------------------------------------------

    @Test
    void userMayDebitOwnAccount() throws Exception {
        Resp r = postTransaction(issuer.userToken(owner), ownerUsd, strangerUsd, Map.of());
        assertThat(r.status).isEqualTo(201);
    }

    @Test
    void userCannotDebitSomeoneElsesOrAnUnownedAccount() throws Exception {
        String token = issuer.userToken(owner);
        for (String debit : List.of(strangerUsd, unownedUsd, "does-not-exist-" + owner)) {
            Resp r = postTransaction(token, debit, ownerUsd, Map.of());
            assertThat(r.status).as(debit).isEqualTo(403);
            assertThat(r.json.get("error").asText()).isEqualTo("You can only move money out of your own accounts");
        }
        assertThat(accountRepository.findByAccountRef(strangerUsd).orElseThrow().getBalanceMinor()).isEqualTo(100_000L);
    }

    @Test
    void adminMayDebitAnyNonClearingAccountButClearingRulesStillApply() throws Exception {
        String admin = issuer.adminToken("admin-" + owner);
        assertThat(postTransaction(admin, strangerUsd, ownerUsd, Map.of()).status).isEqualTo(201);
        assertThat(postTransaction(admin, unownedUsd, ownerUsd, Map.of()).status).isEqualTo(201);

        Resp clearing = postTransaction(admin, "external-clearing-USD", ownerUsd, Map.of());
        assertThat(clearing.status).isEqualTo(403);
        assertThat(clearing.json.get("error").asText()).contains("Clearing accounts");
    }

    @Test
    void internalCallsKeepTheirExistingBehaviour() throws Exception {
        // No Authorization header at all: trusted internal caller, no ownership check.
        assertThat(postTransaction(null, strangerUsd, ownerUsd, Map.of()).status).isEqualTo(201);
        // X-Internal-Caller: existing rules only, even with a user token.
        assertThat(postTransaction(issuer.userToken(owner), strangerUsd, ownerUsd,
                Map.of("X-Internal-Caller", "holds-service")).status).isEqualTo(201);
        // Holds Service sends no token with its captures.
        assertThat(postTransaction(null, strangerUsd, ownerUsd,
                Map.of("X-Capture-Hold-Id", UUID.randomUUID().toString())).status).isEqualTo(201);
    }

    @Test
    void aCaptureHoldIdDoesNotLetAUserDebitSomeoneElse() throws Exception {
        String token = issuer.userToken(owner);
        for (String debit : List.of(strangerUsd, unownedUsd)) {
            Resp r = postTransaction(token, debit, ownerUsd,
                    Map.of("X-Capture-Hold-Id", UUID.randomUUID().toString()));
            assertThat(r.status).as(debit).isEqualTo(403);
        }
        assertThat(accountRepository.findByAccountRef(strangerUsd).orElseThrow().getBalanceMinor()).isEqualTo(100_000L);
    }

    @Test
    void aUsersCaptureHoldIdIsIgnored() throws Exception {
        UUID holdId = UUID.randomUUID();

        // Neither the reserved capture key nor the held-balance exclusion is a user's to claim.
        assertThat(post("/transactions", issuer.userToken(owner),
                Map.of("debitAccountRef", ownerUsd, "creditAccountRef", strangerUsd,
                        "amountMinor", 100, "currency", "USD"),
                Map.of("X-Capture-Hold-Id", holdId.toString(), "Idempotency-Key", "hold-capture-" + holdId))
                .status).isEqualTo(403);
        assertThat(postTransaction(issuer.userToken(owner), ownerUsd, strangerUsd,
                Map.of("X-Capture-Hold-Id", holdId.toString())).status).isEqualTo(201);

        verify(holdsServiceClient).getHeldBalance(ownerUsd, null);
        verify(holdsServiceClient, never()).getHeldBalance(ownerUsd, holdId);
    }

    // ---- GET /transactions, GET /transactions/{id} ------------------------------------------

    @Test
    void userListingTransactionsMustNameAnOwnedAccount() throws Exception {
        String txnId = postTransaction(null, strangerUsd, ownerUsd, Map.of()).json.get("transactionId").asText();
        String token = issuer.userToken(owner);

        Resp missingRef = get("/transactions", token);
        assertThat(missingRef.status).isEqualTo(400);
        assertThat(missingRef.json.get("error").asText()).isNotBlank();

        assertThat(get("/transactions?accountRef=" + strangerUsd, token).status).isEqualTo(404);

        Resp own = get("/transactions?accountRef=" + ownerUsd, token);
        assertThat(own.status).isEqualTo(200);
        assertThat(own.json.findValuesAsString("transactionId")).contains(txnId);

        Resp admin = get("/transactions", issuer.adminToken("admin-" + owner));
        assertThat(admin.status).isEqualTo(200);
        assertThat(admin.json.findValuesAsString("transactionId")).contains(txnId);
        assertThat(get("/transactions", null).status).isEqualTo(200);
    }

    @Test
    void userCanFetchATransactionOnlyIfItTouchesOneOfTheirAccounts() throws Exception {
        // stranger -> owner: owner is on the credit side, a third user is on neither.
        String txnId = postTransaction(null, strangerUsd, ownerUsd, Map.of()).json.get("transactionId").asText();

        assertThat(get("/transactions/" + txnId, issuer.userToken(owner)).status).isEqualTo(200);
        assertThat(get("/transactions/" + txnId, issuer.userToken(stranger)).status).isEqualTo(200);

        Resp outsider = get("/transactions/" + txnId, issuer.userToken("outsider-" + owner));
        assertThat(outsider.status).isEqualTo(404);
        assertThat(outsider.json.get("error").asText()).isEqualTo("Transaction not found: " + txnId);

        assertThat(get("/transactions/" + txnId, issuer.adminToken("admin-" + owner)).status).isEqualTo(200);
    }

    // ---- POST /transfers/cross-currency -----------------------------------------------------

    @Test
    void crossCurrencyTransferRequiresOwningTheSourceAccount() throws Exception {
        Resp foreign = post("/transfers/cross-currency", issuer.userToken(owner),
                Map.of("sourceAccountRef", strangerUsd, "destAccountRef", ownerEur,
                        "sourceAmountMinor", 1_000, "idempotencyKey", "own-fx-" + UUID.randomUUID()), Map.of());
        assertThat(foreign.status).isEqualTo(403);
        assertThat(foreign.json.get("error").asText()).isEqualTo("You can only move money out of your own accounts");

        Resp own = post("/transfers/cross-currency", issuer.userToken(owner),
                Map.of("sourceAccountRef", ownerUsd, "destAccountRef", ownerEur,
                        "sourceAmountMinor", 1_000, "idempotencyKey", "own-fx-" + UUID.randomUUID()), Map.of());
        assertThat(own.status).isEqualTo(200);
        assertThat(own.json.get("status").asText()).isEqualTo("COMPLETED");
    }

    @Test
    void lookupRevealsOnlyRefAndCurrencyOfSomeoneElsesAccount() throws Exception {
        Resp r = get("/accounts/" + strangerUsd + "/lookup", issuer.userToken(owner));
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.json().get("accountRef").asText()).isEqualTo(strangerUsd);
        assertThat(r.json().get("currency").asText()).isEqualTo("USD");
        List<String> fields = new ArrayList<>();
        fields.addAll(r.json().propertyNames());
        assertThat(fields).containsExactlyInAnyOrder("accountRef", "currency");
    }

    @Test
    void lookupOfAnUnknownRefIs404() throws Exception {
        assertThat(get("/accounts/nope-" + UUID.randomUUID() + "/lookup", issuer.userToken(owner)).status()).isEqualTo(404);
    }

    @Test
    void usersCannotLookUpClearingAccountsButAdminsCan() throws Exception {
        assertThat(get("/accounts/external-clearing-USD/lookup", issuer.userToken(owner)).status()).isEqualTo(404);
        assertThat(get("/accounts/fx-clearing-EUR/lookup", issuer.userToken(owner)).status()).isEqualTo(404);
        assertThat(get("/accounts/external-clearing-USD/lookup", issuer.adminToken("ops")).status()).isEqualTo(200);
    }

    // ---- helpers ------------------------------------------------------------------------------

    record Resp(int status, JsonNode json) {
    }

    private Resp postTransaction(String token, String debit, String credit, Map<String, String> headers) throws Exception {
        Map<String, String> allHeaders = new java.util.HashMap<>(headers);
        allHeaders.put("Idempotency-Key", "own-" + UUID.randomUUID());
        return post("/transactions", token, Map.of("debitAccountRef", debit, "creditAccountRef", credit,
                "amountMinor", 100, "currency", "USD"), allHeaders);
    }

    private Resp get(String path, String token) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri(path)).GET();
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        return send(b);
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

    private static List<String> refs(JsonNode array) {
        List<String> refs = new ArrayList<>();
        array.forEach(n -> refs.add(n.get("accountRef").asText()));
        return refs;
    }
}
