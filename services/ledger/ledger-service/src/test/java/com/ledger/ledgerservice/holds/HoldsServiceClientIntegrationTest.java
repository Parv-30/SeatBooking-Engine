package com.ledger.ledgerservice.holds;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HoldsServiceClientIntegrationTest {

    HttpServer stubHoldsService;

    @AfterEach
    void stopStub() {
        if (stubHoldsService != null) {
            stubHoldsService.stop(0);
        }
    }

    @Test
    void getHeldBalanceParsesTheResponseCorrectly() throws Exception {
        stubHoldsService = HttpServer.create(new InetSocketAddress(0), 0);
        stubHoldsService.createContext("/accounts/held-test-acct/held-balance", exchange -> {
            String body = "{\"accountRef\":\"held-test-acct\",\"heldBalanceMinor\":4200}";
            byte[] response = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        stubHoldsService.start();

        HoldsServiceClient client = new HoldsServiceClient(
                "http://localhost:" + stubHoldsService.getAddress().getPort(), 2000);

        long heldBalance = client.getHeldBalance("held-test-acct");

        assertThat(heldBalance).isEqualTo(4200L);
    }

    @Test
    void getHeldBalanceThrowsHoldsServiceUnavailableWhenTheServerIsUnreachable() {
        // Nothing is listening on this port -- connection refused.
        HoldsServiceClient client = new HoldsServiceClient("http://localhost:1", 500);

        assertThatThrownBy(() -> client.getHeldBalance("held-test-acct"))
                .isInstanceOf(HoldsServiceUnavailableException.class);
    }

    @Test
    void getHeldBalanceThrowsHoldsServiceUnavailableOnTimeout() throws Exception {
        stubHoldsService = HttpServer.create(new InetSocketAddress(0), 0);
        stubHoldsService.createContext("/accounts/slow-acct/held-balance", exchange -> {
            try {
                Thread.sleep(1500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            byte[] response = "{\"accountRef\":\"slow-acct\",\"heldBalanceMinor\":0}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        stubHoldsService.start();

        HoldsServiceClient client = new HoldsServiceClient(
                "http://localhost:" + stubHoldsService.getAddress().getPort(), 200);

        assertThatThrownBy(() -> client.getHeldBalance("slow-acct"))
                .isInstanceOf(HoldsServiceUnavailableException.class);
    }

    @Test
    void anEmptyResponseBodyFailsClosedAsHoldsServiceUnavailable() throws Exception {
        // Previously an empty 200 body NPE'd (500); it must instead fail closed like an
        // unreachable Holds Service (503), never be read as "nothing held".
        stubHoldsService = HttpServer.create(new InetSocketAddress(0), 0);
        stubHoldsService.createContext("/accounts/empty-acct/held-balance", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        stubHoldsService.start();

        HoldsServiceClient client = new HoldsServiceClient(
                "http://localhost:" + stubHoldsService.getAddress().getPort(), 2000);

        assertThatThrownBy(() -> client.getHeldBalance("empty-acct"))
                .isInstanceOf(HoldsServiceUnavailableException.class);
    }

    @Test
    void aBodyWithoutHeldBalanceFailsClosedAsHoldsServiceUnavailable() throws Exception {
        stubHoldsService = HttpServer.create(new InetSocketAddress(0), 0);
        stubHoldsService.createContext("/accounts/partial-acct/held-balance", exchange -> {
            byte[] response = "{\"accountRef\":\"partial-acct\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        stubHoldsService.start();

        HoldsServiceClient client = new HoldsServiceClient(
                "http://localhost:" + stubHoldsService.getAddress().getPort(), 2000);

        assertThatThrownBy(() -> client.getHeldBalance("partial-acct"))
                .isInstanceOf(HoldsServiceUnavailableException.class);
    }

    @Test
    void excludeHoldIdIsSentAsAQueryParameterOnlyWhenGiven() throws Exception {
        java.util.List<String> queries = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        stubHoldsService = HttpServer.create(new InetSocketAddress(0), 0);
        stubHoldsService.createContext("/accounts/capture-acct/held-balance", exchange -> {
            queries.add(String.valueOf(exchange.getRequestURI().getQuery()));
            byte[] response = "{\"accountRef\":\"capture-acct\",\"heldBalanceMinor\":0}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        stubHoldsService.start();

        HoldsServiceClient client = new HoldsServiceClient(
                "http://localhost:" + stubHoldsService.getAddress().getPort(), 2000);
        java.util.UUID holdId = java.util.UUID.randomUUID();

        client.getHeldBalance("capture-acct");
        client.getHeldBalance("capture-acct", holdId);

        assertThat(queries).containsExactly("null", "excludeHoldId=" + holdId);
    }
}
