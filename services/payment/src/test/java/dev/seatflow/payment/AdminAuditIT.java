package dev.seatflow.payment;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.payment.testsupport.PaymentStack;
import dev.seatflow.payment.testsupport.RefundRig;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Denied and failed admin attempts are audited through the outbox, with no card data or free text (project-rules.md 11). */
class AdminAuditIT {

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
    void clean() throws Exception {
        r.park();
    }

    private int events(String type, UUID target) {
        return r.jdbc.queryForObject("SELECT count(*) FROM outbox WHERE body->>'type' = ? "
                + "AND body->'payload'->>'targetId' = ?", Integer.class, type, target.toString());
    }

    @Test
    void aSupportTokenGets403AndOneDeniedEventAndNothingChanges() throws Exception {
        UUID b = r.booking(45000);
        UUID id = r.refund(b, 75);
        r.jdbc.update("UPDATE refund SET status = 'FAILED_ESCALATED', escalation_reason = 'X' WHERE booking_id = ?", b);

        var reply = PaymentStack.call(r.w.app, "POST", "/admin/v1/refunds/" + id + "/retry",
                PaymentStack.token("seatflow-support", "support"), "k-support-1", "{\"reasonCode\":\"TRY\"}");

        assertThat(reply.status()).isEqualTo(403);
        assertThat(events("AdminActionDenied", id)).isEqualTo(1);
        assertThat(r.jdbc.queryForObject("SELECT body->'actor'->>'role' FROM outbox WHERE body->>'type' = "
                + "'AdminActionDenied' AND body->'payload'->>'targetId' = ?", String.class, id.toString()))
                .isEqualTo("support");
        assertThat(r.status(b)).isEqualTo("FAILED_ESCALATED");
        assertThat(r.paymentEvents("RefundRetried", b)).isZero();
    }

    @Test
    void retryingASettledRefundIs409AndOneFailedEvent() throws Exception {
        UUID b = r.booking(45000);
        UUID id = r.refund(b, 75);
        r.jdbc.update("UPDATE refund SET status = 'SETTLED', next_retry_at = NULL WHERE booking_id = ?", b);

        var reply = PaymentStack.call(r.w.app, "POST", "/admin/v1/refunds/" + id + "/retry",
                PaymentStack.token("seatflow-admin", "admin"), "k-settled-1", "{\"reasonCode\":\"TRY\"}");

        assertThat(reply.status()).isEqualTo(409);
        assertThat(reply.body()).contains("NOT_ESCALATED");
        assertThat(events("AdminActionFailed", id)).isEqualTo(1);
        var payload = r.jdbc.queryForObject("SELECT body->'payload' FROM outbox WHERE body->>'type' = "
                + "'AdminActionFailed' AND body->'payload'->>'targetId' = ?", String.class, id.toString());
        assertThat(payload).contains("NOT_ESCALATED").contains("TRY").doesNotContain("tok_");
        assertThat(r.jdbc.queryForObject("SELECT body->'actor'->>'role' FROM outbox WHERE body->>'type' = "
                + "'AdminActionFailed' AND body->'payload'->>'targetId' = ?", String.class, id.toString()))
                .isEqualTo("admin");
        assertThat(r.paymentEvents("RefundRetried", b)).isZero();
        assertThat(r.jdbc.queryForObject("SELECT count(*) FROM admin_request WHERE idempotency_key = 'k-settled-1'",
                Integer.class)).isZero();
    }

    @Test
    void aMissingKeyOrAMalformedBodyOrAnUnknownRefundIsRefusedAndAudited() throws Exception {
        String admin = PaymentStack.token("seatflow-admin", "admin");
        UUID unknown = UUID.randomUUID();

        assertThat(PaymentStack.call(r.w.app, "POST", "/admin/v1/refunds/" + unknown + "/retry", admin, null,
                "{\"reasonCode\":\"TRY\"}").status()).isEqualTo(400);
        assertThat(PaymentStack.call(r.w.app, "POST", "/admin/v1/refunds/" + unknown + "/retry", admin, "k-bad-0001",
                "{not json").status()).isEqualTo(400);
        assertThat(PaymentStack.call(r.w.app, "POST", "/admin/v1/refunds/" + unknown + "/retry", admin, "k-bad-0002",
                "{\"reasonCode\":\"TRY\"}").status()).isEqualTo(404);

        assertThat(events("AdminActionFailed", unknown)).isEqualTo(3);
    }

    @Test
    void aRetryOnAnOldSignInIsRefusedAndAuditedAndNothingChanges() throws Exception {
        UUID b = r.booking(45000);
        UUID id = r.refund(b, 75);
        r.jdbc.update("UPDATE refund SET status = 'FAILED_ESCALATED', escalation_reason = 'X' WHERE booking_id = ?", b);

        var reply = PaymentStack.call(r.w.app, "POST", "/admin/v1/refunds/" + id + "/retry",
                PaymentStack.staleToken("seatflow-admin", "admin"), "k-stale-0001", "{\"reasonCode\":\"TRY\"}");

        assertThat(reply.status()).isEqualTo(403);
        assertThat(reply.body()).contains("REAUTH_REQUIRED");
        assertThat(events("AdminActionFailed", id)).isEqualTo(1);
        assertThat(r.status(b)).isEqualTo("FAILED_ESCALATED");
        assertThat(r.paymentEvents("RefundRetried", b)).isZero();
    }

    @Test
    void publishingOnAnOldSignInIsRefusedAndNoVersionIsAdded() throws Exception {
        int versions = r.jdbc.queryForObject("SELECT count(*) FROM refund_policy", Integer.class);

        var reply = PaymentStack.call(r.w.app, "POST", "/admin/v1/refund-policies",
                PaymentStack.staleToken("seatflow-admin", "admin"), "k-stale-0002",
                "{\"slabs\":[{\"minSeconds\":14400,\"inclusive\":true,\"percent\":50}]}");

        assertThat(reply.status()).isEqualTo(403);
        assertThat(reply.body()).contains("REAUTH_REQUIRED");
        assertThat(r.jdbc.queryForObject("SELECT count(*) FROM refund_policy", Integer.class)).isEqualTo(versions);
    }
}
