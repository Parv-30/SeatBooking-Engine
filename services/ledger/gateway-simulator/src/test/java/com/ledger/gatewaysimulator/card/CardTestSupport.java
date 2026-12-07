package com.ledger.gatewaysimulator.card;

import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;

/** One database for all card tests (stopped by Ryuk) and a plain HTTP client. */
@ActiveProfiles("test")
abstract class CardTestSupport {

    static final String KEY = "pk_test_unit_only";
    static final String SERVICE_KEY = "test-service-key";
    static final String ORIGIN = "http://localhost:5173";

    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16.4")
            .withDatabaseName("gateway_sim_db").withUsername("gatewaysim").withPassword("gatewaysim");

    static {
        postgres.start();
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    private final HttpClient http = HttpClient.newHttpClient();

    static String card(String number, int month, int year, String cvc) {
        return "{\"number\":\"" + number + "\",\"expiryMonth\":" + month + ",\"expiryYear\":" + year
                + ",\"cvc\":\"" + cvc + "\"}";
    }

    HttpResponse<String> send(int port, String method, String path, String body, String... headers) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .method(method, body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body));
        if (headers.length > 0) {
            request.headers(headers);
        }
        try {
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (Exception e) {
            throw new IllegalStateException("request failed: " + method + " port " + port, e);
        }
    }

    /** Sends the request line exactly as written, which an HTTP client would not, and returns the status. */
    int rawStatus(int port, String method, String target, String body, String... headerLines) {
        StringBuilder request = new StringBuilder(method + " " + target + " HTTP/1.1\r\n"
                + "Host: x\r\nConnection: close\r\nContent-Length: " + body.length() + "\r\n");
        for (String line : headerLines) {
            request.append(line).append("\r\n");
        }
        request.append("\r\n").append(body);
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(5000);
            socket.getOutputStream().write(request.toString().getBytes(StandardCharsets.ISO_8859_1));
            String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
            return Integer.parseInt(response.split(" ", 3)[1]);
        } catch (IOException e) {
            throw new IllegalStateException("request failed: " + method + " " + target, e);
        }
    }

    HttpResponse<String> tokenize(int port, String body) {
        return send(port, "POST", "/v1/card-tokens", body,
                "Content-Type", "application/json", "Authorization", "Bearer " + KEY);
    }
}
