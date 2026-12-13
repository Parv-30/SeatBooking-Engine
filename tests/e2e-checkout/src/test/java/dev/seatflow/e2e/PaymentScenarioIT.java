package dev.seatflow.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The card simulator's failure cards through the whole stack. */
class PaymentScenarioIT {

    private static final Stack STACK = Stack.get();

    @Test
    void decline() {
        failsAndFreesTheSeat("e2e-decline", Stack.CARD_DECLINE, "DECLINED");
    }

    @Test
    void insufficientFunds() {
        failsAndFreesTheSeat("e2e-insufficient", Stack.CARD_INSUFFICIENT, "INSUFFICIENT_FUNDS");
    }

    /** The capture happens, its answer is lost: the outcome is unknown until the provider finds it. */
    @Test
    void timeoutApplied() {
        String customer = STACK.customerToken("customer1");
        String bookingId = reserved(customer, "e2e-timeout-applied");
        STACK.pay(customer, bookingId, Stack.CARD_CAPTURE_TIMEOUT_APPLIED);
        STACK.await(customer, bookingId, "CONFIRMED", Duration.ofMinutes(4));
        // the lost answer did happen: without this a card that simply works would pass too
        assertThat(STACK.paymentEvents(bookingId)).contains("PaymentOutcomeUnknown", "PaymentSettled");
        assertThat(STACK.seatRows(bookingId)).singleElement().asString().contains(":CONFIRMED:");
        JsonNode charge = STACK.providerPayment(bookingId);
        assertThat(charge.path("status").asText()).isEqualTo("succeeded");
        assertThat(charge.path("amountRefundedMinor").asLong()).isZero();
    }

    /**
     * The capture never happens: unknown first, and nobody may call it failed while the charge can still land. Once
     * {@code payBy} has passed (brought forward here; it is about nine minutes) Payment has the provider decide.
     */
    @Test
    void timeoutNotApplied() {
        String customer = STACK.customerToken("customer1");
        String bookingId = reserved(customer, "e2e-timeout-not-applied");
        STACK.pay(customer, bookingId, Stack.CARD_CAPTURE_TIMEOUT_NOT_APPLIED);
        STACK.await(customer, bookingId, "PAYMENT_UNKNOWN", Duration.ofSeconds(90));
        assertThat(STACK.seatRows(bookingId)).singleElement().asString().contains(":PENDING_PAYMENT:");

        STACK.sql("UPDATE payment.payment SET pay_by = now() WHERE booking_id = ?::uuid", bookingId);
        assertFailedAndFree(customer, "e2e-timeout-not-applied", bookingId, Duration.ofSeconds(120));
    }

    private static String reserved(String customer, String show) {
        STACK.seedShow(show, 40);
        String bookingId = STACK.book(customer, STACK.hold(customer, show, List.of("A1")));
        STACK.await(customer, bookingId, "AWAITING_PAYMENT", Duration.ofSeconds(30));
        return bookingId;
    }

    private static void failsAndFreesTheSeat(String show, String card, String failureCode) {
        String customer = STACK.customerToken("customer1");
        String bookingId = reserved(customer, show);
        STACK.pay(customer, bookingId, card);
        assertFailedAndFree(customer, show, bookingId, Duration.ofSeconds(60));
        assertThat(STACK.providerPayment(bookingId).path("failureCode").asText()).isEqualTo(failureCode);
        assertThat(STACK.payment(bookingId).text("failureCode")).isEqualTo(failureCode);
    }

    private static void assertFailedAndFree(String customer, String show, String bookingId, Duration within) {
        STACK.await(customer, bookingId, "FAILED_PAYMENT", within);
        assertThat(STACK.providerPayment(bookingId).path("status").asText()).isEqualTo("failed");
        assertThat(STACK.payment(bookingId).text("status")).isEqualTo("FAILED");
        Stack.waitFor(Duration.ofSeconds(30), "the seat to be released", () -> STACK.seatRows(bookingId).isEmpty());
        // the same customer may try again at once: neither the seat nor their one hold on the show is still taken
        Stack.Hold again = STACK.hold(customer, show, List.of("A1"));
        assertThat(STACK.http("DELETE", STACK.seatUrl() + "/v1/shows/" + show + "/holds/" + again.holdId(), customer,
                null).status()).isLessThan(300);
        STACK.awaitMails(bookingId, 1);
    }
}
