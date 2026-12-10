package dev.seatflow.booking.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.seatflow.platform.inbox.EventReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Booking's request DTOs are strict (spring.jackson.deserialization.fail-on-unknown-properties, tested in
 * CreateBookingIT), but what Booking READS from other services must be lenient, or a field added by a newer Payment
 * or Seat during a rolling update would break it. These tests pin that for the Payment client and for inbound event
 * payloads (the envelope itself is closed by its JSON Schema, by contract, and is not a Jackson matter).
 */
class PaymentClientTest {

    private static final String SLABS = "[{\"minSeconds\":172800,\"inclusive\":false,\"percent\":90,\"label\":\"new\"},"
            + "{\"minSeconds\":0,\"inclusive\":true,\"percent\":0}]";

    @Test
    void thePolicyAnswerToleratesFieldsAddedByANewerPayment() {
        var policy = PaymentClient.parsePolicy("{\"policyId\":\"11111111-1111-1111-1111-111111111111\",\"version\":3,"
                + "\"publishedBy\":\"admin1\",\"extra\":{\"a\":1},\"slabs\":" + SLABS + "}");
        assertThat(policy.version()).isEqualTo(3);
        assertThat(policy.slabs()).hasSize(2);
        assertThat(policy.slabs().get(0).percent()).isEqualTo(90);
    }

    @Test
    void aMalformedPolicyAnswerIsUnavailableNotACrash() {
        for (String bad : new String[] {"", "nope", "[]", "{}", "{\"policyId\":\"x\",\"version\":1,\"slabs\":[]}",
                "{\"policyId\":\"11111111-1111-1111-1111-111111111111\",\"version\":1,\"slabs\":[{\"minSeconds\":0,"
                        + "\"inclusive\":true,\"percent\":50}]}"}) {
            assertThatThrownBy(() -> PaymentClient.parsePolicy(bad)).as(bad)
                    .isInstanceOf(PaymentUnavailableException.class);
        }
    }

    @Test
    void theByBookingAnswerIsReadLenientlyButNeverGuessed() throws Exception {
        UUID booking = UUID.randomUUID();
        UUID payment = UUID.randomUUID();
        String body = "{\"paymentId\":\"" + payment + "\",\"bookingId\":\"" + booking + "\",\"status\":\"CAPTURED\","
                + "\"amountPaise\":50000,\"currency\":\"INR\",\"ledgerTransactionId\":null,\"failureCode\":null,"
                + "\"escalationReason\":\"MISMATCH\",\"postedPaise\":40000,\"postedCurrency\":\"INR\",\"refundForced\":true,"
                + "\"refund\":{\"refundId\":\"" + payment + "\",\"status\":\"PENDING\",\"amountPaise\":40000},"
                + "\"newer\":1}";
        var json = new ObjectMapper();
        PaymentState state = PaymentClient.parseState(booking, json.readTree(body));
        assertThat(state.paymentId()).isEqualTo(payment);
        assertThat(state.escalationReason()).isEqualTo("MISMATCH");
        assertThat(state.postedPaise()).isEqualTo(40000L);
        assertThat(state.ledgerTransactionId()).isNull();
        assertThat(state.refundForced()).isTrue();
        assertThat(state.refund().amountPaise()).isEqualTo(40000L);

        for (String bad : new String[] {"{}", "[]", body.replace(booking.toString(), UUID.randomUUID().toString()),
                body.replace("\"amountPaise\":50000", "\"amountPaise\":\"50000\""),
                body.replace("\"refundForced\":true,", ""), body.replace("\"status\":\"PENDING\",", "")}) {
            assertThatThrownBy(() -> PaymentClient.parseState(booking, json.readTree(bad))).as(bad)
                    .isInstanceOf(PaymentUnavailableException.class);
        }
    }

    @Test
    void theCardTokenIsNotInTheCommandsText() {
        var command = new PaymentCommand(UUID.randomUUID(), "user", 1, "INR", "tok_secret_value", Instant.now());
        assertThat(command.toString()).doesNotContain("tok_secret_value");
        assertThat(new dev.seatflow.booking.api.BookingController.PayRequest("tok_secret_value").toString())
                .doesNotContain("tok_secret_value");
    }

    @Test
    void anInboundEventWithUnknownFieldsIsStillRead() {
        String json = "{\"eventId\":\"3f0e8a52-6b1c-4c1e-9a1e-0b7a4f3c2d10\",\"type\":\"PaymentSettled\",\"version\":1,"
                + "\"producer\":\"payment-service\",\"occurredAt\":\"2026-12-07T10:00:00Z\",\"aggregateId\":\"p-1\","
                + "\"aggregateSeq\":1,\"actor\":{\"id\":\"system\",\"role\":\"system\"},\"correlationId\":\"c\","
                + "\"causationId\":\"c\",\"traceId\":\"4bf92f3577b34da6a3ce929d0e0e4736\","
                + "\"payload\":{\"paymentId\":\"p-1\",\"bookingId\":\"b-1\",\"amountPaise\":100,\"currency\":\"INR\","
                + "\"ledgerTransactionId\":\"t-1\",\"refundForced\":false,\"future\":1}}";
        var read = EventReader.read(json.getBytes(StandardCharsets.UTF_8), Set.of("PaymentSettled"));
        assertThat(read).isPresent();
    }
}
