package com.ledger.ledgerservice.webhook;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

/** Against the shared vector SeatFlow's receiver verifies too. */
class WebhookSignerTest {

    private static final JsonNode VECTOR = JsonMapper.builder().build()
            .readTree(Path.of("../../../tests/contracts/provider/webhook-signature.json").toFile());

    private static byte[] bytes(String field) {
        return VECTOR.get(field).asString().getBytes(UTF_8);
    }

    @Test
    void signsTheTimestampAndTheRawBody() {
        assertThat(WebhookSigner.header(List.of(bytes("secret")), VECTOR.get("t").asLong(), bytes("body")))
                .isEqualTo("t=1765000000,v1=" + VECTOR.get("v1").asString());
    }

    @Test
    void duringRotationBothSecretsSignInTheListedOrder() {
        assertThat(WebhookSigner.header(List.of(bytes("secret"), bytes("secondSecret")),
                VECTOR.get("t").asLong(), bytes("body")))
                .isEqualTo("t=1765000000,v1=" + VECTOR.get("v1").asString()
                        + ",v1=" + VECTOR.get("secondV1").asString());
    }

    @Test
    void theBodyIsWrittenExactlyAsInTheContract() {
        UUID payment = UUID.fromString("9a000000-0000-4000-8000-000000000001");
        String reference = "b0000000-0000-4000-8000-000000000001";
        WebhookData data = new WebhookData(payment, payment, reference, "succeeded", false, 45000, "INR", "CARD",
                UUID.fromString("7e000000-0000-4000-8000-000000000001"), null, Map.of("bookingId", reference));

        String body = WebhookBody.json(UUID.fromString("6f1c2f3a-0000-4000-8000-000000000001"),
                "payment.succeeded", Instant.parse("2026-12-07T10:00:00Z"), data);

        assertThat(body).isEqualTo(VECTOR.get("body").asString());
    }

    @Test
    void absentValuesAreOmittedAndMetadataIsAlwaysAnObject() {
        WebhookData data = new WebhookData(UUID.randomUUID(), null, "r", "failed", false, 1, "INR", "CARD",
                null, null, null);

        String body = WebhookBody.json(UUID.randomUUID(), "payment.failed", Instant.EPOCH, data);

        assertThat(body).doesNotContain("null", "paymentId", "ledgerTransactionId", "failureCode")
                .contains("\"metadata\":{}");
    }
}
