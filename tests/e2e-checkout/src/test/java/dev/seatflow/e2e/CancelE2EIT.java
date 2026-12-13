package dev.seatflow.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Customer cancel 72 h before the show: 90% back to the card, the seat free for somebody else. */
class CancelE2EIT {

    private static final String SHOW = "e2e-cancel";
    private static final Stack STACK = Stack.get();

    @BeforeAll
    static void seed() {
        STACK.seedShow(SHOW, 40);
    }

    @Test
    void cancelAt72HoursRefunds90PercentAndFreesTheSeat() {
        String customer = STACK.customerToken("customer1");
        String bookingId = STACK.confirmedBooking(customer, SHOW, List.of("A1"));
        String url = STACK.bookingUrl() + "/v1/bookings/" + bookingId;
        // the ticket mail goes out first: cancelled before the send, it would be dropped on purpose
        STACK.awaitMails(bookingId, 1);

        Stack.Response quote = STACK.http("GET", url + "/cancellation-quote", customer, null);
        assertThat(quote.status()).as("%s", quote).isEqualTo(200);
        assertThat(quote.body().path("percent").asInt()).isEqualTo(90);
        assertThat(quote.body().path("refundPaise").asLong()).isEqualTo(22_500);
        assertThat(quote.body().path("feePaise").asLong()).isEqualTo(2_500);
        assertThat(quote.body().path("cancellable").asBoolean()).isTrue();

        Stack.Response cancel = STACK.http("POST", url + "/cancel", customer, Map.of("expectedRefundPaise", 22_500),
                Map.of("Idempotency-Key", UUID.randomUUID().toString()));
        assertThat(cancel.status()).as("%s", cancel).isEqualTo(202);
        STACK.await(customer, bookingId, "CANCELLED", Duration.ofSeconds(60));
        Stack.waitFor(Duration.ofSeconds(90), () -> "the refund to settle: " + STACK.booking(customer, bookingId),
                () -> "SETTLED".equals(STACK.booking(customer, bookingId).body().path("refund").path("status")
                        .asText()));

        assertThat(STACK.seatRows(bookingId)).isEmpty();
        assertThat(STACK.column("SELECT DISTINCT status FROM booking.ticket WHERE booking_id = ?::uuid", bookingId))
                .containsExactly("VOID");
        JsonNode charge = STACK.providerPayment(bookingId);
        assertThat(charge.path("amountRefundedMinor").asLong()).as("back to the card").isEqualTo(22_500);
        // confirmation, cancellation, refund settled
        STACK.awaitMails(bookingId, 3);

        String other = STACK.customerToken("customer2");
        String theirs = STACK.confirmedBooking(other, SHOW, List.of("A1"));
        assertThat(STACK.seatRows(theirs)).singleElement().asString().startsWith("A1:CONFIRMED:");
    }
}
