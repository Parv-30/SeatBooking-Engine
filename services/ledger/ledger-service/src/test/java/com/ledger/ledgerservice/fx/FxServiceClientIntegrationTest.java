package com.ledger.ledgerservice.fx;

import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FxServiceClientIntegrationTest {

    HttpServer stubFxService;

    @AfterEach
    void stopStub() {
        if (stubFxService != null) {
            stubFxService.stop(0);
        }
    }

    @Test
    void lockQuoteParsesTheResponseCorrectly() throws Exception {
        stubFxService = HttpServer.create(new InetSocketAddress(0), 0);
        stubFxService.createContext("/conversions/quote", exchange -> {
            String body = "{\"quoteId\":\"11111111-1111-1111-1111-111111111111\","
                    + "\"rateUsed\":0.92000000,\"expiresAt\":\"2026-09-13T12:01:00Z\",\"stale\":false}";
            byte[] response = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        stubFxService.start();

        FxServiceClient client = new FxServiceClient(
                "http://localhost:" + stubFxService.getAddress().getPort(), new SimpleMeterRegistry());

        FxQuote quote = client.lockQuote("USD", "EUR", 10_000L);

        assertThat(quote.quoteId().toString()).isEqualTo("11111111-1111-1111-1111-111111111111");
        assertThat(quote.rateUsed()).isEqualByComparingTo("0.92000000");
        assertThat(quote.stale()).isFalse();
    }

    @Test
    void lockQuoteIncrementsTheFailureCounterWhenTheServerIsUnreachable() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        // Nothing is listening on this port -- connection refused.
        FxServiceClient client = new FxServiceClient("http://localhost:1", meterRegistry);

        assertThatThrownBy(() -> client.lockQuote("USD", "EUR", 10_000L))
                .isInstanceOf(FxServiceUnavailableException.class);

        var counter = meterRegistry.find("ledger.fx.quote.failure").counter();
        assertThat(counter).isNotNull();
        assertThat(counter.count()).isGreaterThanOrEqualTo(1.0);
    }

    @Test
    void lockQuoteIncrementsTheFailureCounterOnServerError() throws Exception {
        stubFxService = HttpServer.create(new InetSocketAddress(0), 0);
        stubFxService.createContext("/conversions/quote", exchange -> {
            byte[] response = "internal error".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(500, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        stubFxService.start();

        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        FxServiceClient client = new FxServiceClient(
                "http://localhost:" + stubFxService.getAddress().getPort(), meterRegistry);

        assertThatThrownBy(() -> client.lockQuote("USD", "EUR", 10_000L))
                .isInstanceOf(FxServiceUnavailableException.class);

        var counter = meterRegistry.find("ledger.fx.quote.failure").counter();
        assertThat(counter).isNotNull();
        assertThat(counter.count()).isGreaterThanOrEqualTo(1.0);
    }

    @Test
    void aClientErrorFromFxServiceIsMappedToRateNotAvailable() throws Exception {
        stubFxService = HttpServer.create(new InetSocketAddress(0), 0);
        stubFxService.createContext("/conversions/quote", exchange -> {
            byte[] response = "{\"error\":\"No exchange rate available\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(422, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        stubFxService.start();

        FxServiceClient client = new FxServiceClient(
                "http://localhost:" + stubFxService.getAddress().getPort(), new SimpleMeterRegistry());

        assertThatThrownBy(() -> client.lockQuote("USD", "XYZ", 10_000L))
                .isInstanceOf(FxRateNotAvailableException.class);
    }

    @Test
    void anEmptyOrIncompleteQuoteBodyIsMappedToUnavailableInsteadOfAnNpe() throws Exception {
        stubFxService = HttpServer.create(new InetSocketAddress(0), 0);
        stubFxService.createContext("/conversions/quote", exchange -> {
            byte[] response = "{\"stale\":false}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        stubFxService.start();

        FxServiceClient client = new FxServiceClient(
                "http://localhost:" + stubFxService.getAddress().getPort(), new SimpleMeterRegistry());

        assertThatThrownBy(() -> client.lockQuote("USD", "EUR", 10_000L))
                .isInstanceOf(FxServiceUnavailableException.class);
    }

    @Test
    void aHungFxServiceTimesOutInsteadOfBlockingForever() throws Exception {
        stubFxService = HttpServer.create(new InetSocketAddress(0), 0);
        stubFxService.createContext("/conversions/quote", exchange -> {
            try {
                Thread.sleep(5_000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
        });
        stubFxService.start();

        FxServiceClient client = new FxServiceClient(
                "http://localhost:" + stubFxService.getAddress().getPort(), 500, 300, new SimpleMeterRegistry());

        long start = System.nanoTime();
        assertThatThrownBy(() -> client.lockQuote("USD", "EUR", 10_000L))
                .isInstanceOf(FxServiceUnavailableException.class);
        assertThat(java.time.Duration.ofNanos(System.nanoTime() - start)).isLessThan(java.time.Duration.ofSeconds(3));
    }
}
