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
