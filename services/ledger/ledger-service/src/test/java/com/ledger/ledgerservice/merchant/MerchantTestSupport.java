package com.ledger.ledgerservice.merchant;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;

/** Test key values and a raw HTTP call that sends the path exactly as written. */
final class MerchantTestSupport {

    static final String KEY_1 = "sk_test_k1_" + "a1".repeat(32);
    static final String KEY_2 = "sk_test_k2_" + "b2".repeat(32);
    static final String WEBHOOK_VALUE = "whsec_test_only";
    static final String WEBHOOK_URL = "http://127.0.0.1:1/webhooks";

    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private MerchantTestSupport() {
    }

    static HttpResponse<String> send(int port, String method, String rawPath, Map<String, String> headers, String body) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + rawPath))
                .method(method, body == null
                        ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        headers.forEach(request::header);
        try {
            return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    static HttpResponse<String> probe(int port, String key) {
        return send(port, "GET", "/v1/test-probe",
                key == null ? Map.of() : Map.of("Authorization", "Bearer " + key), null);
    }
}
