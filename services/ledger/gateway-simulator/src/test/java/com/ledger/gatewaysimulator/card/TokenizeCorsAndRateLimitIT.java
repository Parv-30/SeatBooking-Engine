package com.ledger.gatewaysimulator.card;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"sim.public-port=0", "sim.legacy.enabled=false"})
class TokenizeCorsAndRateLimitIT extends CardTestSupport {

    private static final String VALID = card("4111111111111111", 12, 2030, "123");

    @Autowired
    ConnectorConfig connectors;
    @Autowired
    TokenRateLimiter limiter;
    @Autowired
    TokenService tokens;
    @Autowired
    JdbcTemplate jdbc;

    int port;

    @BeforeEach
    void freshBucket() {
        port = connectors.publicPort();
        limiter.reset();
    }

    @Test
    void createsAToken() {
        HttpResponse<String> response = tokenize(port, VALID);

        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(response.body()).matches(
                "\\{\"token\":\"tok_[0-9a-f]{32}\",\"last4\":\"1111\",\"brand\":\"VISA\",\"expiresAt\":\"[^\"]+Z\"\\}");
        assertThat(response.headers().firstValue("Cache-Control")).contains("no-store");
    }

    @Test
    void preflightFromAnAllowedOriginAllowsItWithoutCredentials() {
        HttpResponse<String> response = preflight(ORIGIN);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Access-Control-Allow-Origin")).contains(ORIGIN);
        assertThat(response.headers().firstValue("Access-Control-Allow-Credentials")).isEmpty();
    }

    @Test
    void anotherOriginGetsNoCorsHeader() {
        assertThat(preflight("http://evil.test").headers().firstValue("Access-Control-Allow-Origin")).isEmpty();

        HttpResponse<String> response = send(port, "POST", "/v1/card-tokens", VALID, "Content-Type",
                "application/json", "Authorization", "Bearer " + KEY, "Origin", "http://evil.test");
        assertThat(response.headers().firstValue("Access-Control-Allow-Origin")).isEmpty();
        assertThat(response.statusCode()).isEqualTo(403);
    }

    @Test
    void theEleventhRapidRequestIsRateLimitedAndTheBrowserCanReadWhy() {
        for (int i = 0; i < 10; i++) {
            assertThat(tokenize(port, VALID).statusCode()).as("request %d", i + 1).isEqualTo(201);
        }
        HttpResponse<String> limited = send(port, "POST", "/v1/card-tokens", VALID, "Content-Type",
                "application/json", "Authorization", "Bearer " + KEY, "Origin", ORIGIN);

        assertThat(limited.statusCode()).isEqualTo(429);
        assertThat(limited.body()).contains("\"code\":\"RATE_LIMITED\"");
        assertThat(limited.headers().firstValue("Access-Control-Allow-Origin")).contains(ORIGIN);
    }

    @Test
    void aBodyOverTwoKilobytesIsRefused() {
        String body = VALID + " ".repeat(2049 - VALID.length());

        assertThat(tokenize(port, body).statusCode()).isEqualTo(413);
        assertThat(tokenize(port, body.substring(0, 2048)).statusCode()).isEqualTo(201);
    }

    @Test
    void aChunkedBodyOverTwoKilobytesIsRefused() throws Exception {
        byte[] body = (VALID + " ".repeat(3000)).getBytes(StandardCharsets.UTF_8);
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/card-tokens"))
                .header("Content-Type", "application/json").header("Authorization", "Bearer " + KEY)
                // A stream of unknown length is sent chunked, with no Content-Length.
                .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(body)))
                .build();

        assertThat(HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString()).statusCode())
                .isEqualTo(413);
    }

    @Test
    void aMissingOrWrongKeyIsRefused() {
        for (String authorization : new String[]{"Bearer pk_test_wrong", "Bearer " + SERVICE_KEY, KEY}) {
            HttpResponse<String> response = send(port, "POST", "/v1/card-tokens", VALID,
                    "Content-Type", "application/json", "Authorization", authorization);
            assertThat(response.statusCode()).isEqualTo(401);
            assertThat(response.body()).contains("\"code\":\"BAD_KEY\"");
        }
        assertThat(send(port, "POST", "/v1/card-tokens", VALID, "Content-Type", "application/json")
                .statusCode()).isEqualTo(401);
    }

    @Test
    void invalidCardsAreRefusedWithOneFixedMessage() {
        String[] bodies = {
                card("4111111111111111", 1, 2020, "123"),   // expired
                card("4111111111111112", 12, 2030, "123"),  // checksum
                card("4111111111111111", 13, 2030, "123"),  // month
                card("4111111111111111", 12, 2030, "12"),   // CVC
                "{\"number\":4111111111111111,\"expiryMonth\":12,\"expiryYear\":2030,\"cvc\":\"123\"}",
                "{\"number\":\"4111111111111111\",\"expiryMonth\":12.5,\"expiryYear\":2030,\"cvc\":\"123\"}",
                VALID + "{}",
                "[]",
                "",
        };
        for (String body : bodies) {
            limiter.reset();
            HttpResponse<String> response = tokenize(port, body);
            assertThat(response.statusCode()).as(body).isEqualTo(422);
            assertThat(response.body())
                    .isEqualTo("{\"code\":\"INVALID_CARD\",\"message\":\"Card details are invalid\"}");
        }
    }

    @Test
    void aTokenIsConsumedByOneOperationKeyOnly() {
        String token = newToken("4000000000000002");

        TokenService.CardToken first = tokens.consume(token, "p1:authorize:1");
        assertThat(first.last4()).isEqualTo("0002");
        assertThat(first.brand()).isEqualTo("VISA");
        assertThat(first.merchant()).isEqualTo("seatflow");
        assertThat(first.scenario()).isEqualTo("authorize:DECLINE");
        assertThatThrownBy(() -> tokens.consume(token, "p2:authorize:1")).isInstanceOf(InvalidTokenException.class);

        // A replay of the same operation still succeeds after the token has expired.
        jdbc.update("UPDATE sim_card_token SET expires_at = now() - interval '1 second' WHERE token = ?", token);
        assertThat(tokens.consume(token, "p1:authorize:1").token()).isEqualTo(token);
    }

    @Test
    void anExpiredOrUnknownTokenCannotBeConsumed() {
        String token = newToken("4111111111111111");
        jdbc.update("UPDATE sim_card_token SET expires_at = now() - interval '1 second' WHERE token = ?", token);

        assertThatThrownBy(() -> tokens.consume(token, "p3:authorize:1")).isInstanceOf(InvalidTokenException.class);
        assertThatThrownBy(() -> tokens.consume("tok_unknown", "p3:authorize:1"))
                .isInstanceOf(InvalidTokenException.class);
    }

    /** Different keys at the same moment: the database lets exactly one of them have the token. */
    @Test
    void concurrentConsumersOfOneTokenHaveExactlyOneWinner() throws Exception {
        int threads = 16;
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            for (int round = 0; round < 20; round++) {
                limiter.reset();
                String token = newToken("4111111111111111");
                CountDownLatch start = new CountDownLatch(1);
                List<Future<Boolean>> attempts = new ArrayList<>();
                for (int i = 0; i < threads; i++) {
                    String key = "p" + round + "-" + i + ":authorize:1";
                    attempts.add(pool.submit(() -> {
                        start.await();
                        try {
                            tokens.consume(token, key);
                            return true;
                        } catch (InvalidTokenException e) {
                            return false;
                        }
                    }));
                }
                start.countDown();
                int winners = 0;
                for (Future<Boolean> attempt : attempts) {
                    winners += attempt.get(30, TimeUnit.SECONDS) ? 1 : 0;
                }
                assertThat(winners).as("round %d", round).isEqualTo(1);
            }
        }
    }

    /** A null key would be stored as "not consumed" and let the token be used again. */
    @Test
    void aMissingOperationKeyIsRefusedAndDoesNotUseTheToken() {
        String token = newToken("4111111111111111");

        for (String key : new String[]{null, "", "  "}) {
            assertThatThrownBy(() -> tokens.consume(token, key)).isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(tokens.consume(token, "p4:authorize:1").token()).isEqualTo(token);
    }

    @Test
    void requestsWithAWrongKeyUseUpTheRateLimit() {
        for (int i = 0; i < 10; i++) {
            assertThat(send(port, "POST", "/v1/card-tokens", VALID, "Content-Type", "application/json",
                    "Authorization", "Bearer pk_test_wrong").statusCode()).isEqualTo(401);
        }
        assertThat(tokenize(port, VALID).statusCode()).isEqualTo(429);
    }

    private String newToken(String number) {
        String body = tokenize(port, card(number, 12, 2030, "123")).body();
        return body.substring(body.indexOf("tok_"), body.indexOf("tok_") + 36);
    }

    private HttpResponse<String> preflight(String origin) {
        return send(port, "OPTIONS", "/v1/card-tokens", null, "Origin", origin,
                "Access-Control-Request-Method", "POST",
                "Access-Control-Request-Headers", "authorization,content-type");
    }
}
