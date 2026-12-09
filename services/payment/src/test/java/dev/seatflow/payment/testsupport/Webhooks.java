package dev.seatflow.payment.testsupport;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.context.ConfigurableApplicationContext;

/** Provider webhooks for the receiver tests: bodies as the provider sends them, signed by an independent HMAC. */
public final class Webhooks {

    public static final String SECRET = "whsec_it_only_secret_one";
    public static final String SECOND = "whsec_it_only_secret_two";
    /** What the contract fixtures call the provider payment and the ledger transaction. */
    public static final UUID PROVIDER_PAYMENT = UUID.fromString("9a000000-0000-4000-8000-000000000001");
    public static final UUID LEDGER_TXN = UUID.fromString("7e000000-0000-4000-8000-000000000001");

    public record Reply(int status, String body) {
    }

    private Webhooks() {
    }

    /** {@code payment.succeeded} for the booking's own amount, provider payment and ledger transaction. */
    public static String succeeded(UUID eventId, UUID booking, long amount) {
        return body(eventId, "payment.succeeded", booking, "succeeded", amount, "INR", PROVIDER_PAYMENT, LEDGER_TXN, null,
                false);
    }

    public static String body(UUID eventId, String type, UUID booking, String status, long amount, String currency,
                              UUID paymentId, UUID ledgerTxn, String failureCode, boolean attention) {
        StringBuilder data = new StringBuilder("{\"objectId\":\"" + paymentId + "\",\"paymentId\":\"" + paymentId
                + "\",\"reference\":\"" + booking + "\",\"status\":\"" + status + "\",\"attention\":" + attention
                + ",\"amountMinor\":" + amount + ",\"currency\":\"" + currency + "\",\"method\":\"CARD\"");
        if (ledgerTxn != null) {
            data.append(",\"ledgerTransactionId\":\"").append(ledgerTxn).append('"');
        }
        if (failureCode != null) {
            data.append(",\"failureCode\":\"").append(failureCode).append('"');
        }
        data.append(",\"metadata\":{\"bookingId\":\"").append(booking).append("\"}}");
        return "{\"id\":\"" + eventId + "\",\"type\":\"" + type + "\",\"createdAt\":\"2026-12-07T10:00:00Z\",\"data\":"
                + data + "}";
    }

    /** The provider's scheme, written out here on purpose (not shared with the code under test). */
    public static String sign(String secret, long t, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(UTF_8), "HmacSHA256"));
            mac.update((t + ".").getBytes(UTF_8));
            return "t=" + t + ",v1=" + HexFormat.of().formatHex(mac.doFinal(body));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** A correctly signed, fresh delivery. */
    public static Reply deliver(ConfigurableApplicationContext app, String body) throws Exception {
        byte[] raw = body.getBytes(UTF_8);
        return post(app, raw, sign(SECRET, Instant.now().getEpochSecond(), raw));
    }

    public static Reply post(ConfigurableApplicationContext app, byte[] body, String signature) throws Exception {
        String port = app.getEnvironment().getProperty("local.server.port");
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                + "/v1/provider/webhooks")).timeout(Duration.ofSeconds(20)).header("Content-Type", "application/json");
        if (signature != null) {
            request.header("X-Ledger-Signature", signature);
        }
        request.POST(HttpRequest.BodyPublishers.ofByteArray(body));
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpResponse<String> response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
            return new Reply(response.statusCode(), response.body());
        }
    }

    public static final UUID PROVIDER_REFUND = UUID.fromString("5c000000-0000-4000-8000-000000000001");
    public static final UUID REFUND_TXN = UUID.fromString("7e000000-0000-4000-8000-000000000002");

    /** A refund notification as the provider sends it: the object is the refund, {@code paymentId} the charge. */
    public static String refund(UUID eventId, String type, UUID booking, String status, long amount, String currency,
                                UUID providerPayment, UUID ledgerTxn, boolean attention) {
        StringBuilder data = new StringBuilder("{\"objectId\":\"" + PROVIDER_REFUND + "\",\"paymentId\":\""
                + providerPayment + "\",\"reference\":\"refund:" + booking + "\",\"status\":\"" + status
                + "\",\"attention\":" + attention + ",\"amountMinor\":" + amount + ",\"currency\":\"" + currency
                + "\",\"method\":\"CARD\"");
        if (ledgerTxn != null) {
            data.append(",\"ledgerTransactionId\":\"").append(ledgerTxn).append('"');
        }
        data.append(",\"metadata\":{\"bookingId\":\"").append(booking).append("\"}}");
        return "{\"id\":\"" + eventId + "\",\"type\":\"" + type + "\",\"createdAt\":\"2026-12-07T10:00:00Z\",\"data\":"
                + data + "}";
    }

    public static String refundSucceeded(UUID eventId, UUID booking, long amount) {
        return refund(eventId, "refund.succeeded", booking, "succeeded", amount, "INR", PROVIDER_PAYMENT, REFUND_TXN, false);
    }
}
