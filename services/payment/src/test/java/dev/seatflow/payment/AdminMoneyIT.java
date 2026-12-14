package dev.seatflow.payment;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.payment.testsupport.PaymentStack;
import dev.seatflow.payment.testsupport.RefundRig;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** One booking's money as SeatFlow and the provider each record it, read by an admin. */
class AdminMoneyIT {

    private static RefundRig r;

    @BeforeAll
    static void start() throws Exception {
        r = new RefundRig();
    }

    @AfterAll
    static void stop() {
        r.close();
    }

    @BeforeEach
    void park() throws Exception {
        r.park();
    }

    private PaymentStack.Reply read(Object booking, String role) throws Exception {
        return PaymentStack.call(r.w.app, "GET", "/admin/v1/payments/by-booking/" + booking,
                PaymentStack.token("seatflow-admin", role), null, null);
    }

    private int viewed(UUID booking) {
        return r.jdbc.queryForObject("SELECT count(*) FROM outbox WHERE body->>'type' = 'AdminViewed' "
                + "AND body->'payload'->>'targetId' = ?", Integer.class, booking.toString());
    }

    private static String posting(String type, String reference, long amount, String txn) {
        return "{\"ledgerTransactionId\":\"" + txn + "\",\"type\":\"" + type + "\",\"reference\":\"" + reference
                + "\",\"amountMinor\":" + amount + ",\"currency\":\"INR\",\"createdAt\":\"2026-12-07T10:00:00Z\","
                + "\"objectId\":\"" + UUID.randomUUID() + "\",\"paymentId\":\"" + UUID.randomUUID() + "\"}";
    }

    private UUID settled() {
        UUID booking = r.booking(45000);
        r.stub.byReference("status-by-reference");
        r.stub.refundByReference("refund-by-reference-not-found");
        return booking;
    }

    @Test
    void anAdminSeesBothSidesAndTheReadIsRecorded() throws Exception {
        UUID b = settled();
        String other = posting("CHARGE", UUID.randomUUID().toString(), 999, "7e000000-0000-4000-8000-0000000000ff");
        // two pages, the booking's entry on the second: the cursor of the first is followed
        r.stub.reports("{\"items\":[" + other + "],\"next\":\"cursor-2\"}", "{\"items\":["
                + posting("CHARGE", b.toString(), 45000, "7e000000-0000-4000-8000-000000000001") + "]}");

        var reply = read(b, "admin");

        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.body()).contains("\"subject\":\"CHARGE\",\"result\":\"MATCH\"")
                .contains("\"subject\":\"CHARGE_ENTRY\",\"result\":\"MATCH\"").contains("\"state\":\"COMPLETE\"")
                .doesNotContain("tok_").doesNotContain("userId").doesNotContain("7e000000-0000-4000-8000-0000000000ff");
        assertThat(r.stub.calls("GET", "/v1/reports/transactions")).hasSize(2);
        assertThat(r.stub.calls("GET", "/v1/reports/transactions").get(1).path()).contains("after=cursor-2");
        assertThat(viewed(b)).isEqualTo(1);
    }

    @Test
    void aProviderThatIsDownIsSaidToBeUnavailable() throws Exception {
        UUID b = settled();
        r.stub.down();

        var reply = read(b, "admin");

        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.body()).contains("\"state\":\"UNAVAILABLE\"").contains("\"result\":\"UNKNOWN\"")
                .doesNotContain("\"result\":\"MATCH\"").doesNotContain("\"result\":\"MISMATCH\"");
        assertThat(viewed(b)).isEqualTo(1);
    }

    @Test
    void aRefusedReportIsUnavailableAndNotRetried() throws Exception {
        UUID b = settled();
        r.stub.raw("report", 429, "{\"code\":\"TOO_MANY_REQUESTS\",\"message\":\"slow down\"}");

        var reply = read(b, "admin");

        assertThat(reply.body()).contains("\"subject\":\"CHARGE\",\"result\":\"MATCH\"")
                .contains("\"subject\":\"CHARGE_ENTRY\",\"result\":\"UNKNOWN\"")
                .contains("\"entries\":{\"state\":\"UNAVAILABLE\"");
        assertThat(r.stub.calls("GET", "/v1/reports/transactions")).hasSize(1);
    }

    @Test
    void anyoneElseIsRefusedAndNothingIsReadOrRecorded() throws Exception {
        UUID b = settled();
        assertThat(read(b, "support").status()).isEqualTo(403);
        assertThat(viewed(b)).isZero();
        assertThat(r.stub.calls()).isEmpty();
    }

    @Test
    void anIdThatIsNotABookingIdIsRefused() throws Exception {
        var reply = read("not-a-uuid", "admin");
        assertThat(reply.status()).isEqualTo(400);
        assertThat(reply.body()).contains("BAD_BOOKING_ID");
    }
}
