package com.ledger.ledgerservice.webhook;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

import static java.nio.charset.StandardCharsets.UTF_8;

/** Test only: the merchant's webhook receiver. */
final class WebhookSink {

    record Delivery(String signature, String contentType, String body) {

        String eventId() {
            return body.substring("{\"id\":\"".length(), "{\"id\":\"".length() + 36);
        }
    }

    final List<Delivery> received = new CopyOnWriteArrayList<>();
    volatile int status = 200;
    volatile long delayMillis;
    private final HttpServer server;

    WebhookSink() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 256);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/webhooks", exchange -> {
            received.add(new Delivery(exchange.getRequestHeaders().getFirst("X-Ledger-Signature"),
                    exchange.getRequestHeaders().getFirst("Content-Type"),
                    new String(exchange.getRequestBody().readAllBytes(), UTF_8)));
            try {
                Thread.sleep(delayMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        server.start();
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/webhooks";
    }

    void reset() {
        received.clear();
        status = 200;
        delayMillis = 0;
    }
}
