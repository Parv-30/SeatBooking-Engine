package com.ledger.gatewaysimulator.support;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * In-process stand-in for Ledger Service's {@code POST /transactions}. Replays the same
 * transactionId for a repeated Idempotency-Key (like the real ledger), records every request, and
 * can be switched to answer with an error status to simulate outages / rejections.
 */
public final class StubLedger {

    private final HttpServer server;
    private final AtomicInteger requestCount = new AtomicInteger();
    private final List<String> idempotencyKeys = new CopyOnWriteArrayList<>();
    private final List<String> internalCallerHeaders = new CopyOnWriteArrayList<>();
    private final List<String> requestBodies = new CopyOnWriteArrayList<>();
    private final Map<String, UUID> transactionIdsByKey = new ConcurrentHashMap<>();
    private volatile int responseStatus = 201;

    private StubLedger(HttpServer server) {
        this.server = server;
    }

    public static StubLedger start() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
            StubLedger stub = new StubLedger(server);
            server.createContext("/transactions", stub::handle);
            server.start();
            return stub;
        } catch (IOException e) {
            throw new IllegalStateException("Failed to start stub Ledger Service", e);
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        requestCount.incrementAndGet();
        String key = exchange.getRequestHeaders().getFirst("Idempotency-Key");
        idempotencyKeys.add(String.valueOf(key));
        internalCallerHeaders.add(String.valueOf(exchange.getRequestHeaders().getFirst("X-Internal-Caller")));
        requestBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));

        int status = responseStatus;
        String body;
        if (status == 201) {
            UUID transactionId = transactionIdsByKey.computeIfAbsent(String.valueOf(key), k -> UUID.randomUUID());
            body = "{\"transactionId\":\"" + transactionId + "\",\"status\":\"POSTED\",\"replay\":false}";
        } else {
            body = "{\"error\":\"stubbed failure " + status + "\"}";
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    public String baseUrl() {
        return "http://localhost:" + server.getAddress().getPort();
    }

    /** 201 = success (default); anything else is returned as an error with a JSON body. */
    public void respondWith(int status) {
        this.responseStatus = status;
    }

    public void reset() {
        responseStatus = 201;
        requestCount.set(0);
        idempotencyKeys.clear();
        internalCallerHeaders.clear();
        requestBodies.clear();
    }

    public int requestCount() { return requestCount.get(); }
    public List<String> idempotencyKeys() { return idempotencyKeys; }
    public List<String> internalCallerHeaders() { return internalCallerHeaders; }
    public List<String> requestBodies() { return requestBodies; }

    public UUID transactionIdFor(String idempotencyKey) {
        return transactionIdsByKey.get(idempotencyKey);
    }
}
