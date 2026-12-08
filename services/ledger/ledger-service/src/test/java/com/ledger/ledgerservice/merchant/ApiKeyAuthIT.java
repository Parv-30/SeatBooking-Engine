package com.ledger.ledgerservice.merchant;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;

import static com.ledger.ledgerservice.merchant.MerchantTestSupport.KEY_1;
import static com.ledger.ledgerservice.merchant.MerchantTestSupport.KEY_2;
import static com.ledger.ledgerservice.merchant.MerchantTestSupport.probe;
import static com.ledger.ledgerservice.merchant.MerchantTestSupport.send;
import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "holds.enabled=false", "ledger.outbox.enabled=false", "ledger.merchant.enabled=true",
        "logging.level.org.springframework.web=DEBUG", "logging.level.com.ledger=TRACE"})
@ActiveProfiles("test")
class ApiKeyAuthIT {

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
        registry.add("ledger.merchant.secret-keys", () -> KEY_1 + "," + KEY_2);
        registry.add("ledger.merchant.webhook-secrets", () -> MerchantTestSupport.WEBHOOK_VALUE);
        registry.add("ledger.merchant.webhook-url", () -> MerchantTestSupport.WEBHOOK_URL);
    }

    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;

    private static void assertBadKey(HttpResponse<String> response) {
        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.headers().firstValue("Content-Type")).contains("application/json");
        assertThat(response.body()).contains("\"code\":\"BAD_KEY\"").contains("\"message\":");
    }

    @Test
    void aValidKeyIsTheSeatflowMerchant() {
        HttpResponse<String> response = probe(port, KEY_1);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo("{\"merchantId\":\"seatflow\"}");
    }

    @Test
    void missingMalformedWrongUnknownAndPublishableKeysAreRefused() {
        assertBadKey(probe(port, null));
        assertBadKey(probe(port, "invalid"));
        assertBadKey(probe(port, "sk_test_k1_" + "00".repeat(32)));
        assertBadKey(probe(port, "sk_test_nope_" + "a1".repeat(32)));
        assertBadKey(probe(port, KEY_1 + "x"));
        assertBadKey(probe(port, "pk_test_" + "a1".repeat(16)));
        assertBadKey(probe(port, "sk_live_k1_" + "a1".repeat(32)));
        assertBadKey(send(port, "GET", "/v1/test-probe", Map.of("Authorization", "Basic " + KEY_1), null));
        assertBadKey(send(port, "GET", "/v1/test-probe", Map.of("Authorization", KEY_1), null));
    }

    @Test
    void aRevokedKeyIsRefused() {
        jdbc.update("UPDATE merchant_api_key SET status = 'REVOKED' WHERE key_id = 'k2'");
        try {
            assertBadKey(probe(port, KEY_2));
        } finally {
            jdbc.update("UPDATE merchant_api_key SET status = 'ACTIVE' WHERE key_id = 'k2'");
        }
    }

    @Test
    void everyV1PathNeedsAKeyHoweverItIsWritten() {
        for (String path : List.of("/v1/test-probe", "/%761/test-probe", "/v%31/test-probe", "//v1/test-probe",
                "/v1;a=b/test-probe", "/x/../v1/test-probe", "/v1/does-not-exist", "/v1")) {
            HttpResponse<String> response = send(port, "GET", path, Map.of(), null);
            assertThat(response.statusCode()).as(path).isNotEqualTo(200);
            assertThat(response.body()).as(path).doesNotContain("merchantId");
        }
        assertBadKey(send(port, "GET", "/%761/test-probe", Map.of(), null));
        assertBadKey(send(port, "POST", "/v1/does-not-exist", Map.of(), "{}"));
        assertThat(send(port, "GET", "/actuator/health", Map.of(), null).statusCode()).isEqualTo(200);
    }

    @Test
    void dotSegmentsDoNotCarryARequestAroundTheKey() {
        // Tomcat resolves these away from /v1; Spring still routes them to the /v1 mapping.
        for (String path : List.of("/v1/test-probe/%2e%2e/%2e%2e", "/v1/test-probe/%2E%2E/%2E%2E",
                "/v1/test-probe/.%2e/%2e.", "/v1/test-probe/..;/..;", "/v1/test-probe/..;a=b/%2e%2e",
                "/%761/test-probe/%2e%2e/%2e%2e", "/v1;a=b/test-probe/%2e%2e/%2e%2e")) {
            HttpResponse<String> response = send(port, "GET", path, Map.of(), null);
            assertThat(response.body()).as(path).doesNotContain("reached");
            assertThat(response.statusCode()).as(path).isEqualTo(401);
        }
    }

    @Test
    void aProviderErrorIsRenderedWithCodeMessageAndExtraFields() {
        HttpResponse<String> response = send(port, "GET", "/v1/test-probe/error",
                Map.of("Authorization", "Bearer " + KEY_1), null);

        assertThat(response.statusCode()).isEqualTo(409);
        assertThat(response.body())
                .isEqualTo("{\"code\":\"SOME_CODE\",\"message\":\"SOME_CODE\",\"paymentId\":\"p-1\"}");
    }

    @Test
    void theSecretNeverReachesTheLogsOrTheDatabase(CapturedOutput output) {
        String wrong = "sk_test_k1_" + "cd".repeat(32);
        probe(port, KEY_1);
        probe(port, wrong);

        assertThat(output.getAll())
                .contains("/v1/test-probe")
                .doesNotContain("a1".repeat(32))
                .doesNotContain("cd".repeat(32))
                .doesNotContain(MerchantTestSupport.WEBHOOK_VALUE);
        assertThat(jdbc.queryForList("SELECT row_to_json(k)::text FROM merchant_api_key k", String.class))
                .hasSize(2)
                .noneMatch(row -> row.contains("a1".repeat(32)));
        assertThat(jdbc.queryForList("SELECT row_to_json(m)::text FROM merchant m", String.class))
                .noneMatch(row -> row.contains(MerchantTestSupport.WEBHOOK_VALUE));
    }
}
