package com.ledger.gatewaysimulator.api;

import com.ledger.gatewaysimulator.support.StubLedger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pins the simulator's HTTP bodies, the stored webhook JSON and the body it sends to the ledger.
 * The expected text was recorded on Spring Boot 3.3.4 / Jackson 2.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class WireFormatIntegrationTest {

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

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcTemplate jdbcTemplate;

    private final HttpClient http = HttpClient.newHttpClient();
    private final StringBuilder actual = new StringBuilder();

    @Test
    void wireAndStoredFormatsAreUnchanged() throws Exception {
        String delivery = "{\"externalReference\":\"wire-1\",\"accountRef\":\"acct-w\","
                + "\"amountMinor\":500,\"currency\":\"USD\"}";
        post("webhook", "/webhooks/deposits", delivery);
        post("webhook redelivery", "/webhooks/deposits", delivery);
        get("deposit", "/external-deposits/wire-1");
        get("deposit not found", "/external-deposits/wire-none");
        post("amount missing", "/webhooks/deposits",
                "{\"externalReference\":\"wire-2\",\"accountRef\":\"acct-w\",\"currency\":\"USD\"}");
        post("amount null", "/simulator/deposits",
                "{\"accountRef\":\"acct-w\",\"amountMinor\":null,\"currency\":\"USD\"}");
        post("malformed", "/webhooks/deposits", "{");
        post("bad outcome", "/simulator/withdrawals/" + UUID.randomUUID() + "/confirm", "{\"outcome\":\"NO\"}");
        get("unknown route", "/nope");

        stored("stored webhook", "SELECT raw_payload::text FROM external_deposits WHERE external_reference = 'wire-1'");
        for (String body : stubLedger.requestBodies()) {
            line("ledger request", body);
        }

        Path out = Path.of("target", "wire-format.actual.txt");
        Files.writeString(out, actual.toString(), StandardCharsets.UTF_8);
        try (var expected = getClass().getResourceAsStream("/wire-format.txt")) {
            assertThat(expected).as("expected formats missing; actual written to " + out).isNotNull();
            assertThat(actual.toString())
                    .isEqualTo(new String(expected.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n"));
        }
    }

    private void post(String name, String path, String json) throws Exception {
        send(name, request(path).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json)).build());
    }

    private void get(String name, String path) throws Exception {
        send(name, request(path).GET().build());
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
    }

    private void send(String name, HttpRequest request) throws Exception {
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        line(name, response.statusCode() + " " + response.headers().firstValue("Content-Type").orElse("-")
                + " " + response.body());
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
