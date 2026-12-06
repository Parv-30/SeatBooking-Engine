package com.ledger.gatewaysimulator.ledger;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LedgerTransactionClientIntegrationTest {

    HttpServer stubLedgerService;

    @AfterEach
    void stopStub() {
        if (stubLedgerService != null) {
            stubLedgerService.stop(0);
        }
    }

    private void startStub(int status, String body) throws Exception {
        startStub(status, body, new AtomicReference<>());
    }

    private void startStub(int status, String body, AtomicReference<String> capturedInternalCaller) throws Exception {
        stubLedgerService = HttpServer.create(new InetSocketAddress(0), 0);
        stubLedgerService.createContext("/transactions", exchange -> {
            capturedInternalCaller.set(exchange.getRequestHeaders().getFirst("X-Internal-Caller"));
            byte[] response = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        stubLedgerService.start();
    }

    private LedgerTransactionClient client() {
        return new LedgerTransactionClient("http://localhost:" + stubLedgerService.getAddress().getPort());
    }

    @Test
    void postTransactionParsesTheTransactionIdFromA201ResponseAndSendsTheInternalCallerHeader() throws Exception {
        UUID expectedTransactionId = UUID.randomUUID();
        AtomicReference<String> internalCaller = new AtomicReference<>();
        // Unknown fields (e.g. future additions) must be ignored.
        startStub(201, "{\"transactionId\":\"" + expectedTransactionId + "\",\"status\":\"POSTED\","
                + "\"debitAccountRef\":\"acct-debit\",\"creditAccountRef\":\"acct-credit\","
                + "\"amountMinor\":5000,\"currency\":\"USD\",\"replay\":false,\"somethingNew\":1}", internalCaller);

        UUID transactionId = client().postTransaction("acct-debit", "acct-credit", 5000, "USD",
                "deposit credit", "idem-key-1");

        assertThat(transactionId).isEqualTo(expectedTransactionId);
        assertThat(internalCaller.get()).isEqualTo("gateway-simulator");
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 403, 404, 409, 422})
    void definitiveLedgerRejectionsMapToLedgerRejectedException(int status) throws Exception {
        startStub(status, "{\"error\":\"nope\"}");

        assertThatThrownBy(() -> client().postTransaction("acct-debit", "acct-credit", 5000, "USD",
                "deposit credit", "idem-key-2"))
                .isInstanceOf(LedgerRejectedException.class)
                .satisfies(e -> assertThat(((LedgerRejectedException) e).getStatusCode()).isEqualTo(status));
    }

    @ParameterizedTest
    @ValueSource(ints = {500, 502, 503, 429})
    void transientLedgerFailuresMapToLedgerServiceUnavailableException(int status) throws Exception {
        startStub(status, "{\"error\":\"try later\"}");

        assertThatThrownBy(() -> client().postTransaction("acct-debit", "acct-credit", 5000, "USD",
                "deposit credit", "idem-key-3"))
                .isInstanceOf(LedgerServiceUnavailableException.class);
    }

    @Test
    void aSuccessResponseWithoutATransactionIdIsNotTreatedAsSuccess() throws Exception {
        startStub(201, "{\"status\":\"POSTED\"}");

        assertThatThrownBy(() -> client().postTransaction("acct-debit", "acct-credit", 5000, "USD",
                "deposit credit", "idem-key-4"))
                .isInstanceOf(LedgerServiceUnavailableException.class);
    }

    @Test
    void postTransactionThrowsLedgerServiceUnavailableWhenTheServerIsUnreachable() {
        // Nothing is listening on this port -- connection refused.
        LedgerTransactionClient client = new LedgerTransactionClient("http://localhost:1");

        assertThatThrownBy(() -> client.postTransaction("acct-debit", "acct-credit", 5000, "USD",
                "deposit credit", "idem-key-5"))
                .isInstanceOf(LedgerServiceUnavailableException.class);
    }

    @Test
    void aLedgerSlowerThanTheReadTimeoutFailsFastAsUnavailable() throws Exception {
        stubLedgerService = HttpServer.create(new InetSocketAddress(0), 0);
        stubLedgerService.createContext("/transactions", exchange -> {
            try {
                Thread.sleep(3_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.sendResponseHeaders(201, -1);
            exchange.close();
        });
        stubLedgerService.start();
        LedgerTransactionClient client = new LedgerTransactionClient(
                "http://localhost:" + stubLedgerService.getAddress().getPort(), 1_000, 300);

        long started = System.nanoTime();
        assertThatThrownBy(() -> client.postTransaction("acct-debit", "acct-credit", 5000, "USD",
                "deposit credit", "idem-key-6"))
                .isInstanceOf(LedgerServiceUnavailableException.class);
        assertThat((System.nanoTime() - started) / 1_000_000).isLessThan(2_500);
    }
}
