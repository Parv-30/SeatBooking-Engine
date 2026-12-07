package com.ledger.ledgerservice.api;

import com.ledger.ledgerservice.fx.CrossCurrencyTransferService;
import com.ledger.ledgerservice.fx.CreateCrossCurrencyTransferRequest;
import com.ledger.ledgerservice.service.IdempotencyHasher;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.lang.reflect.Method;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pins what leaves the service (HTTP bodies, byte for byte apart from ids and times) and what it
 * stores (JSON columns, request hashes). The expected text was recorded on Spring Boot 3.3.4 /
 * Jackson 2, so a framework or serializer change that alters a wire or stored format fails here.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"holds.enabled=false", "reconciliation.interval-ms=3600000"})
@ActiveProfiles("test")
class WireFormatIntegrationTest {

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

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcTemplate jdbcTemplate;

    private final HttpClient http = HttpClient.newHttpClient();
    private final StringBuilder actual = new StringBuilder();

    @Test
    void wireAndStoredFormatsAreUnchanged() throws Exception {
        post("create account a", "/accounts", null, "{\"accountRef\":\"wire-a\",\"currency\":\"USD\"}");
        post("create account b", "/accounts", null, "{\"accountRef\":\"wire-b\",\"currency\":\"USD\"}");
        post("fund", "/transactions", "wire-fund", body("external-clearing-USD", "wire-a", "1000"));
        String move = body("wire-a", "wire-b", "250");
        String created = post("post", "/transactions", "wire-move", move);
        post("replay", "/transactions", "wire-move", move);
        post("key conflict", "/transactions", "wire-move", body("wire-a", "wire-b", "251"));
        post("overdraft", "/transactions", "wire-over", body("wire-a", "wire-b", "100000"));
        post("amount missing", "/transactions", "wire-m",
                "{\"debitAccountRef\":\"wire-a\",\"creditAccountRef\":\"wire-b\",\"currency\":\"USD\"}");
        post("amount null", "/transactions", "wire-n", body("wire-a", "wire-b", "null"));
        post("amount string", "/transactions", "wire-s", body("wire-a", "wire-b", "\"1\""));
        post("amount fraction", "/transactions", "wire-f", body("wire-a", "wire-b", "1.9"));
        post("unknown field", "/transactions", "wire-u", body("wire-a", "wire-b", "1,\"extra\":true"));
        post("trailing token", "/transactions", "wire-t", body("wire-a", "wire-b", "1") + " x");
        post("malformed", "/transactions", "wire-x", "{\"debitAccountRef\":");

        Matcher id = Pattern.compile("\"transactionId\":\"([^\"]+)\"").matcher(created);
        assertThat(id.find()).isTrue();
        get("transaction detail", "/transactions/" + id.group(1));
        // The list has no defined order, so it is read for an account with exactly one transaction.
        post("create account c", "/accounts", null, "{\"accountRef\":\"wire-c\",\"currency\":\"USD\"}");
        post("post to c", "/transactions", "wire-c", body("wire-a", "wire-c", "2"));
        get("transaction list", "/transactions?accountRef=wire-c");
        get("account", "/accounts/wire-a");
        get("account lookup", "/accounts/wire-a/lookup");
        get("account not found", "/accounts/wire-none");
        get("bad uuid", "/transactions/not-a-uuid");
        get("unknown route", "/nope");

        // Drop the run the scheduler made at startup, so the lists below hold only the run made here.
        jdbcTemplate.update("DELETE FROM reconciliation_findings");
        jdbcTemplate.update("DELETE FROM reconciliation_runs");
        jdbcTemplate.update("UPDATE accounts SET balance_minor = balance_minor + 1 WHERE account_ref = 'wire-b'");
        post("reconciliation run", "/reconciliation/runs", null, "");
        get("reconciliation list", "/reconciliation/runs");

        stored("outbox payload", "SELECT payload::text FROM outbox o JOIN transactions t ON t.id = o.aggregate_id "
                + "WHERE t.idempotency_key = 'wire-move'");
        stored("request hash column", "SELECT request_payload_hash FROM transactions WHERE idempotency_key = 'wire-move'");
        stored("reconciliation summary", "SELECT summary::text FROM reconciliation_runs");
        stored("finding detail", "SELECT regexp_replace(detail::text, '[0-9a-f-]{36}', '<uuid>', 'g') "
                + "FROM reconciliation_findings WHERE detail->>'accountRef' = 'wire-b'");

        IdempotencyHasher hasher = new IdempotencyHasher();
        line("hash v2", hasher.hash("wire-a", "wire-b", 250L, "USD", "TRANSFER"));
        line("hash legacy", hasher.legacyHash("wire-a", "wire-b", 250L, "USD"));
        line("hash fx", fxHash(new CreateCrossCurrencyTransferRequest("wire-a", "wire-b", 250L, "k")));

        Path out = Path.of("target", "wire-format.actual.txt");
        Files.writeString(out, actual.toString(), StandardCharsets.UTF_8);
        try (var expected = getClass().getResourceAsStream("/wire-format.txt")) {
            assertThat(expected).as("expected formats missing; actual written to " + out).isNotNull();
            assertThat(actual.toString())
                    .isEqualTo(new String(expected.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n"));
        }
    }

    private static String body(String debit, String credit, String amount) {
        return "{\"debitAccountRef\":\"" + debit + "\",\"creditAccountRef\":\"" + credit
                + "\",\"amountMinor\":" + amount + ",\"currency\":\"USD\"}";
    }

    private static String fxHash(CreateCrossCurrencyTransferRequest request) throws Exception {
        Method method = CrossCurrencyTransferService.class
                .getDeclaredMethod("requestHash", CreateCrossCurrencyTransferRequest.class);
        method.setAccessible(true);
        return (String) method.invoke(null, request);
    }

    private String post(String name, String path, String idempotencyKey, String json) throws Exception {
        HttpRequest.Builder request = request(path)
                .header("Content-Type", "application/json")
                .header("X-Internal-Caller", "wire-test")
                .POST(HttpRequest.BodyPublishers.ofString(json));
        if (idempotencyKey != null) {
            request.header("Idempotency-Key", idempotencyKey);
        }
        return send(name, request.build());
    }

    private void get(String name, String path) throws Exception {
        send(name, request(path).GET().build());
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
    }

    private String send(String name, HttpRequest request) throws Exception {
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        line(name, response.statusCode() + " " + response.headers().firstValue("Content-Type").orElse("-")
                + " " + response.body());
        return response.body();
    }

    private void stored(String name, String sql) {
        for (String value : jdbcTemplate.queryForList(sql, String.class)) {
            line(name, value);
        }
    }

    private void line(String name, String value) {
        String normalized = value
                .replaceAll("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?", "<time>")
                .replaceAll("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", "<uuid>");
        actual.append(name).append(": ").append(normalized).append('\n');
    }
}
