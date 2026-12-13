package dev.seatflow.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** The whole checkout with a good card: reserve, charge, webhook, confirm, tickets, one mail. */
class CheckoutE2EIT {

    private static final String SHOW = "e2e-card";
    private static final Stack STACK = Stack.get();

    @BeforeAll
    static void seed() {
        STACK.seedShow(SHOW, 40);
    }

    @Test
    void card() {
        String customer = STACK.customerToken("customer1");
        Stack.Hold hold = STACK.hold(customer, SHOW, List.of("A1", "B1"));
        String bookingId = STACK.book(customer, hold);

        JsonNode reserved = STACK.await(customer, bookingId, "AWAITING_PAYMENT", Duration.ofSeconds(30));
        assertThat(reserved.path("amountPaise").asLong()).isEqualTo(40_000); // server-side price of one of each tier
        assertThat(reserved.path("payBy").asText()).isNotBlank();
        assertThat(STACK.seatRows(bookingId)).as("durable before any charge").hasSize(2)
                .allMatch(r -> r.contains(":PENDING_PAYMENT:"));

        STACK.pay(customer, bookingId, Stack.CARD_OK);
        STACK.await(customer, bookingId, "CONFIRMED", Duration.ofSeconds(60));

        assertThat(STACK.seatRows(bookingId)).hasSize(2).allMatch(r -> r.contains(":CONFIRMED:"));
        Stack.Response tickets = STACK.http("GET", STACK.bookingUrl() + "/v1/bookings/" + bookingId + "/tickets",
                customer, null);
        assertThat(tickets.status()).as("%s", tickets).isEqualTo(200);
        assertThat(tickets.body()).hasSize(2);
        assertThat(tickets.body().path(0).path("token").asText()).isNotBlank();

        JsonNode charge = STACK.providerPayment(bookingId);
        assertThat(charge.path("status").asText()).isEqualTo("succeeded");
        assertThat(charge.path("amountMinor").asLong()).isEqualTo(40_000);
        assertThat(STACK.payment(bookingId).text("status")).isEqualTo("SETTLED");
        // the control for PaymentScenarioIT.timeoutApplied: a card that simply works is never an unknown outcome
        assertThat(STACK.paymentEvents(bookingId)).contains("PaymentSettled").doesNotContain("PaymentOutcomeUnknown");

        STACK.awaitMails(bookingId, 1);
        JsonNode mail = STACK.mails(bookingId).getFirst();
        assertThat(mail.path("Content").path("Headers").path("To").path(0).asText())
                .isEqualTo("customer1@seatflow.local");
        assertThat(mail.path("Content").path("Body").asText().split("Content-Type: image/png", -1).length - 1)
                .as("one QR image per ticket").isEqualTo(2);

        // somebody else sees neither the booking nor the seats as free
        String other = STACK.customerToken("customer2");
        assertThat(STACK.booking(other, bookingId).status()).isEqualTo(404);
        assertThat(STACK.holdResponse(other, SHOW, List.of("A1")).status()).isEqualTo(409);
    }

    @Test
    void payingIsIdempotentAndABookingIsCreatedOnce() {
        String customer = STACK.customerToken("customer2");
        Stack.Hold hold = STACK.hold(customer, SHOW, List.of("A5"));
        Map<String, String> key = Map.of("Idempotency-Key", "e2e-create-" + hold.holdId());
        Stack.Response first = STACK.http("POST", STACK.bookingUrl() + "/v1/bookings", customer,
                Stack.bookingBody(hold), key);
        Stack.Response again = STACK.http("POST", STACK.bookingUrl() + "/v1/bookings", customer,
                Stack.bookingBody(hold), key);
        assertThat(first.status()).as("%s", first).isEqualTo(201);
        assertThat(again.status()).as("%s", again).isEqualTo(200);
        assertThat(again.text("bookingId")).isEqualTo(first.text("bookingId"));
        String bookingId = first.text("bookingId");
        STACK.await(customer, bookingId, "AWAITING_PAYMENT", Duration.ofSeconds(30));

        String card = STACK.tokenize(Stack.CARD_OK);
        Map<String, String> payKey = Map.of("Idempotency-Key", "e2e-pay-" + bookingId);
        String url = STACK.bookingUrl() + "/v1/bookings/" + bookingId + "/pay";
        assertThat(STACK.http("POST", url, customer, Map.of("cardToken", card), payKey).status()).isEqualTo(202);
        assertThat(STACK.http("POST", url, customer, Map.of("cardToken", card), payKey).status()).isEqualTo(202);
        STACK.await(customer, bookingId, "CONFIRMED", Duration.ofSeconds(60));

        assertThat(STACK.providerPayment(bookingId).path("amountMinor").asLong()).isEqualTo(25_000);
        assertThat(STACK.column("SELECT count(*) FROM booking.ticket WHERE booking_id = ?::uuid", bookingId))
                .containsExactly("1");
    }
}
