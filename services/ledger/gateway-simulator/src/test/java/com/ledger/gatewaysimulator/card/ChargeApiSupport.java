package com.ledger.gatewaysimulator.card;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/** The internal card API over real HTTP and Postgres. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "sim.legacy.enabled=false", "spring.rabbitmq.host=127.0.0.1", "spring.rabbitmq.port=1"})
abstract class ChargeApiSupport extends CardTestSupport {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @LocalServerPort
    int internal;
    @Autowired
    TokenService tokens;
    @Autowired
    JdbcTemplate jdbc;

    /** Object ids are unique per test: all card tests share one database. */
    static String object(String prefix) {
        return prefix + "-" + UUID.randomUUID();
    }

    String token() {
        return tokens.create("1111", "VISA", null).token();
    }

    HttpResponse<String> post(String path, String key, String body) {
        List<String> headers = new ArrayList<>(List.of(
                "X-Sim-Service-Key", SERVICE_KEY, "Content-Type", "application/json"));
        if (key != null) {
            headers.add("Idempotency-Key");
            headers.add(key);
        }
        return send(internal, "POST", path, body, headers.toArray(String[]::new));
    }

    static String authorizeBody(String token, long amountMinor, String currency, Instant captureBy) {
        return "{\"token\":\"" + token + "\",\"amountMinor\":" + amountMinor + ",\"currency\":\"" + currency
                + "\",\"captureBy\":\"" + captureBy + "\"}";
    }

    static Instant inTenMinutes() {
        return Instant.now().plus(10, ChronoUnit.MINUTES);
    }

    HttpResponse<String> authorize(String key, String token, long amountMinor) {
        return post("/v1/charges", key, authorizeBody(token, amountMinor, "INR", inTenMinutes()));
    }

    /** A new AUTHORIZED charge of {@code objectId}. */
    String authorized(String objectId, long amountMinor) {
        HttpResponse<String> response = authorize(objectId + ":authorize:1", token(), amountMinor);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return json(response).path("chargeId").asString();
    }

    String captured(String objectId, long amountMinor) {
        String chargeId = authorized(objectId, amountMinor);
        assertThat(capture(chargeId, objectId + ":capture:1").statusCode()).isEqualTo(200);
        return chargeId;
    }

    HttpResponse<String> capture(String chargeId, String key) {
        return post("/v1/charges/" + chargeId + "/capture", key, "{}");
    }

    HttpResponse<String> voidCharge(String chargeId, String key) {
        return post("/v1/charges/" + chargeId + "/void", key, "{}");
    }

    HttpResponse<String> refund(String chargeId, String key, long amountMinor) {
        return post("/v1/charges/" + chargeId + "/refunds", key, "{\"amountMinor\":" + amountMinor + "}");
    }

    HttpResponse<String> byKey(String key) {
        return send(internal, "GET", "/v1/operations/by-key/" + key, null, "X-Sim-Service-Key", SERVICE_KEY);
    }

    HttpResponse<String> resolve(String key) {
        return post("/v1/operations/by-key/" + key + "/resolve", null, null);
    }

    static JsonNode json(HttpResponse<String> response) {
        return JSON.readTree(response.body());
    }

    static void assertRefused(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(json(response).path("code").asString()).isEqualTo(code);
    }

    String status(String chargeId) {
        return jdbc.queryForObject("SELECT status FROM sim_charge WHERE charge_id = ?::uuid", String.class, chargeId);
    }

    long refunded(String chargeId) {
        return jdbc.queryForObject("SELECT refunded_minor FROM sim_charge WHERE charge_id = ?::uuid",
                Long.class, chargeId);
    }

    int charges(String objectId) {
        return jdbc.queryForObject("SELECT count(*) FROM sim_charge WHERE object_id = ?", Integer.class, objectId);
    }

    String consumedBy(String token) {
        return jdbc.queryForObject("SELECT consumed_by_key FROM sim_card_token WHERE token = ?", String.class, token);
    }

    /** Starts every task at the same moment and returns their results in order. */
    static <T> List<T> together(List<Callable<T>> tasks) throws Exception {
        try (ExecutorService pool = Executors.newFixedThreadPool(tasks.size())) {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<T>> futures = new ArrayList<>();
            for (Callable<T> task : tasks) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return task.call();
                }));
            }
            start.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get());
            }
            return results;
        }
    }
}
