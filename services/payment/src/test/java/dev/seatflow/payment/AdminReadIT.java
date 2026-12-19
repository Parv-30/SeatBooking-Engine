package dev.seatflow.payment;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.payment.testsupport.PaymentStack;
import dev.seatflow.payment.testsupport.RefundRig;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** An admin read is answered only to an admin, and each one is recorded as {@code AdminViewed}. */
class AdminReadIT {

    private static final String PATH = "/admin/v1/refunds/escalated";
    private static RefundRig r;

    @BeforeAll
    static void start() throws Exception {
        r = new RefundRig();
    }

    @AfterAll
    static void stop() {
        r.close();
    }

    private int viewed() {
        return r.jdbc.queryForObject("SELECT count(*) FROM outbox WHERE body->>'type' = 'AdminViewed'", Integer.class);
    }

    @Test
    void anAdminSeesEscalatedRefundsAndTheReadIsRecorded() throws Exception {
        r.park();
        UUID b = r.booking(45000);
        UUID id = r.refund(b, 75);
        r.jdbc.update("UPDATE refund SET status = 'FAILED_ESCALATED', escalation_reason = 'X', "
                + "escalated_at = now() WHERE booking_id = ?", b);
        int before = viewed();

        var reply = PaymentStack.call(r.w.app, "GET", PATH, PaymentStack.token("seatflow-admin", "admin"), null, null);

        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.body()).contains(id.toString()).contains("\"reason\":\"X\"").doesNotContain("tok_");
        assertThat(viewed()).isEqualTo(before + 1);
    }

    @Test
    void anAdminPagesThroughEveryRefundStuckOnesFirstThenNewest() throws Exception {
        r.park();
        r.jdbc.update("UPDATE refund SET status = 'SETTLED', created_at = now() - interval '1 day'");
        UUID stuck = refundAged("FAILED_ESCALATED", 30);
        UUID older = refundAged("SETTLED", 20);
        UUID newer = refundAged("REQUESTED", 10);
        int before = viewed();

        var first = list("?limit=2");

        assertThat(first.status()).isEqualTo(200);
        assertThat(first.body()).contains("\"hasMore\":true").contains("\"status\":\"FAILED_ESCALATED\"")
                .contains("\"reason\":\"X\"").contains("\"createdAt\"").doesNotContain(older.toString())
                .doesNotContain("tok_").doesNotContain("userId");
        assertThat(first.body().indexOf(stuck.toString())).isPositive()
                .isLessThan(first.body().indexOf(newer.toString()));
        assertThat(list("?limit=2&page=1").body()).contains(older.toString()).doesNotContain(stuck.toString());
        assertThat(list("?limit=3").body()).contains(stuck.toString(), older.toString(), newer.toString());
        // other test classes leave refunds in the shared database, so the last page is found, not assumed
        int total = r.jdbc.queryForObject("SELECT count(*) FROM refund", Integer.class);
        assertThat(list("?limit=100&page=" + (total - 1) / 100).body()).contains("\"hasMore\":false");
        assertThat(viewed()).isEqualTo(before + 4);
    }

    @Test
    void aBadPageIsRefusedAndACustomerSeesNoRefunds() throws Exception {
        for (String query : new String[] {"?page=-1", "?page=x", "?limit=0", "?limit=101"}) {
            var reply = list(query);
            assertThat(reply.status()).as(query).isEqualTo(400);
            assertThat(reply.body()).contains("BAD_PAGE");
        }
        assertThat(PaymentStack.call(r.w.app, "GET", "/admin/v1/refunds",
                PaymentStack.token("seatflow-web", "customer"), null, null).status()).isEqualTo(403);
    }

    private static PaymentStack.Reply list(String query) throws Exception {
        return PaymentStack.call(r.w.app, "GET", "/admin/v1/refunds" + query,
                PaymentStack.token("seatflow-admin", "admin"), null, null);
    }

    /** A refund made {@code minutes} ago in {@code status}; answers its refund id. */
    private static UUID refundAged(String status, int minutes) {
        UUID booking = r.booking(45000);
        UUID id = r.refund(booking, 75);
        r.jdbc.update("UPDATE refund SET status = ?, escalation_reason = ?, "
                + "created_at = now() - make_interval(mins => ?) WHERE booking_id = ?", status,
                status.equals("FAILED_ESCALATED") ? "X" : null, minutes, booking);
        return id;
    }

    @Test
    void anyoneElseIsRefusedAndNothingIsRecordedAsViewed() throws Exception {
        int before = viewed();
        assertThat(PaymentStack.call(r.w.app, "GET", PATH, PaymentStack.token("seatflow-support", "support"), null,
                null).status()).isEqualTo(403);
        assertThat(viewed()).isEqualTo(before);
    }

    @Test
    void anAdminReadsTheActivePolicyAndTheReadIsRecorded() throws Exception {
        int before = viewed();
        var reply = PaymentStack.call(r.w.app, "GET", "/admin/v1/refund-policies/active",
                PaymentStack.token("seatflow-admin", "admin"), null, null);
        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.body()).contains("\"version\"").contains("172800");
        assertThat(viewed()).isEqualTo(before + 1);
    }
}
