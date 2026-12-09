package dev.seatflow.payment;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.payment.app.EventContext;
import dev.seatflow.payment.app.RefundCommand;
import dev.seatflow.payment.testsupport.PaymentStack;
import dev.seatflow.payment.testsupport.RefundRig;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** A refund the provider failed is escalated with its reservation kept, and an admin retry pays it once (R6, R7). */
class RefundEscalationIT {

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

    private static PaymentStack.Reply retry(UUID refund, String key, String reason) throws Exception {
        return PaymentStack.call(r.w.app, "POST", "/admin/v1/refunds/" + refund + "/retry",
                PaymentStack.token("seatflow-admin", "admin"), key, "{\"reasonCode\":\"" + reason + "\"}");
    }

    @Test
    void aFailedProviderRefundIsEscalatedAndAnAdminRetryReopensItWithoutReservingTwice() throws Exception {
        UUID b = r.booking(45000);
        UUID id = r.refund(b, 75);
        r.stub.refundCreate("refund-status-failed");

        r.worker.tick();

        assertThat(r.status(b)).isEqualTo("FAILED_ESCALATED");
        assertThat(r.fx.refund(b).get("escalation_reason")).isEqualTo("PROVIDER_FAILED");
        assertThat(r.paymentColumn(b, "refund_reserved_paise")).isEqualTo(33750);
        assertThat(r.jdbc.queryForObject("SELECT count(*) FROM refund WHERE status = 'FAILED_ESCALATED' "
                + "AND booking_id = ?", Integer.class, b)).isEqualTo(1);
        assertThat(r.w.app.getBean(dev.seatflow.payment.store.RefundStore.class).escalated(100))
                .anyMatch(e -> e.refundId().equals(id));

        r.stub.refundRetry("refund-retry");
        var reply = retry(id, "retry-key-0001", "CARD_REISSUED");

        assertThat(reply.status()).isEqualTo(202);
        assertThat(r.status(b)).isEqualTo("PENDING");
        assertThat(r.paymentEvents("RefundRetried", b)).isEqualTo(1);
        assertThat(r.paymentColumn(b, "refund_reserved_paise")).isEqualTo(33750);        // nothing counted twice
        var calls = r.stub.calls("POST", "/v1/refunds/");
        assertThat(calls).hasSize(1);
        assertThat(calls.get(0).path()).isEqualTo("/v1/refunds/5c000000-0000-4000-8000-000000000001/retry");
        assertThat(calls.get(0).header("Idempotency-Key")).isEqualTo("admin-retry:retry-key-0001");
        assertThat(r.jdbc.queryForObject("SELECT body->>'actorRole' IS NULL AND body->'actor'->>'role' = 'admin' "
                + "FROM outbox WHERE body->>'type' = 'RefundRetried' AND body->'payload'->>'bookingId' = ?",
                Boolean.class, b.toString())).isTrue();

        r.stub.refundByReference("refund-status-by-reference");
        r.due(b);
        r.worker.tick();

        assertThat(r.status(b)).isEqualTo("SETTLED");
        assertThat(r.paymentColumn(b, "refunded_paise")).isEqualTo(33750);
        assertThat(r.paymentColumn(b, "refund_reserved_paise")).isZero();
    }

    @Test
    void aRetryOfARowRejectedAtCreationPaysThePaymentsOwnAmountNotTheRequestedOne() throws Exception {
        UUID b = r.booking(45000);
        r.fx.create(b, new RefundCommand(b, RefundCommand.Basis.POLICY, 40000L, 75, "CUSTOMER", EventContext.NONE));
        UUID id = r.refundId(b);
        assertThat(r.status(b)).isEqualTo("FAILED_ESCALATED");
        assertThat(r.paymentColumn(b, "refund_reserved_paise")).isEqualTo(33750);
        r.stub.refundCreate("refund-create");

        var reply = retry(id, "retry-key-0002", "AMOUNT_FIXED");

        assertThat(reply.status()).isEqualTo(202);
        var sent = r.stub.refundCreates();
        assertThat(sent).hasSize(1);
        assertThat(sent.get(0).body()).contains("\"amountMinor\":33750").doesNotContain("40000");
        assertThat(sent.get(0).header("Idempotency-Key")).isEqualTo("refund:" + b);
        assertThat(r.paymentColumn(b, "refund_reserved_paise")).isEqualTo(33750);
        assertThat(r.fx.refund(b).get("reserved_paise")).isEqualTo(33750L);
    }

    @Test
    void aRetryThatDoesNotFitUnderTheCapIsRefusedAndChangesNothing() throws Exception {
        UUID b = r.booking(45000);
        r.fx.create(b, new RefundCommand(b, RefundCommand.Basis.POLICY, 40000L, 75, "CUSTOMER", EventContext.NONE));
        UUID id = r.refundId(b);
        // another obligation took the room: the refund's reservation shrinks to what is left
        r.jdbc.update("UPDATE refund SET reserved_paise = 0 WHERE booking_id = ?", b);
        r.jdbc.update("UPDATE payment SET refund_reserved_paise = 0, refunded_paise = 40000 WHERE booking_id = ?", b);

        var reply = retry(id, "retry-key-0003", "TRY");

        assertThat(reply.status()).isEqualTo(409);
        assertThat(reply.body()).contains("REFUND_EXCEEDS_PAYMENT");
        assertThat(r.status(b)).isEqualTo("FAILED_ESCALATED");
        assertThat(r.paymentColumn(b, "refund_reserved_paise")).isZero();
    }

    @Test
    void aPendingRefundTheProviderNeverShowsIsEscalatedAfterABoundedNumberOfQueries() {
        UUID b = r.booking(45000);
        UUID id = r.refund(b, 75);
        r.stub.refundCreate("refund-create");                       // the create is answered ...
        r.stub.refundByReference("refund-by-reference-not-found");  // ... but the refund is never visible
        r.w.app.getBean(dev.seatflow.payment.app.RefundTransitions.class).startSend(id).orElseThrow();
        for (int i = 0; i < 40 && !r.status(b).equals("FAILED_ESCALATED"); i++) {
            r.due(b);
            r.worker.tick();
        }

        assertThat(r.status(b)).isEqualTo("FAILED_ESCALATED");
        assertThat(r.fx.refund(b).get("escalation_reason")).isEqualTo("PENDING_NOT_VISIBLE");
        assertThat(r.paymentColumn(b, "refund_reserved_paise")).isEqualTo(33750);     // the cap stays reserved
        assertThat(r.stub.refundCreates().size()).isLessThanOrEqualTo(5);
        assertThat(r.paymentEvents("RefundFailedEscalated", b)).isEqualTo(1);
    }
}
