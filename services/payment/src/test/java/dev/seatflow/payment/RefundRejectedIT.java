package dev.seatflow.payment;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.payment.app.EventContext;
import dev.seatflow.payment.app.RefundCommand;
import dev.seatflow.payment.app.RefundCommand.Basis;
import dev.seatflow.payment.app.RefundOutcome;
import dev.seatflow.payment.testsupport.PaymentStack;
import dev.seatflow.payment.testsupport.RefundFixture;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;

/** RFC 0002 5.3 step 3 and 4: a refund that does not fit under the cap is recorded, escalated, partly reserved. */
class RefundRejectedIT {

    private static ConfigurableApplicationContext app;
    private static RefundFixture fx;

    @BeforeAll
    static void start() {
        app = PaymentStack.start();
        fx = new RefundFixture(app);
    }

    @AfterAll
    static void stop() {
        app.close();
    }

    @Test
    void aPolicyRefundOverTheRemainingCapIsRejectedAndReservesOnlyWhatFits() {
        UUID b = fx.settled(45000);
        fx.jdbc.update("UPDATE payment SET refund_reserved_paise = 20000 WHERE booking_id = ?", b);
        var cmd = new RefundCommand(b, Basis.POLICY, 40500L, 90, "CUSTOMER", EventContext.NONE);
        assertThat(fx.create(b, cmd)).isEqualTo(RefundOutcome.REJECTED);
        var r = fx.refund(b);
        assertThat(r.get("status")).isEqualTo("FAILED_ESCALATED");
        assertThat(r.get("amount_paise")).isEqualTo(40500L);
        assertThat(r.get("requested_paise")).isEqualTo(40500L);
        assertThat(r.get("reserved_paise")).isEqualTo(25000L);
        assertThat(r.get("fee_paise")).isEqualTo(4500L);
        assertThat(r.get("escalation_reason")).isEqualTo("REJECTED_CAP");
        assertThat(fx.reserved(b)).isEqualTo(45000L);              // never above the payment
        assertThat(fx.events(b, "RefundRejected")).isEqualTo(1);
    }

    @Test
    void aFullyReservedPaymentRecordsTheObligationWithNothingReserved() {
        UUID b = fx.settled(1000);
        fx.jdbc.update("UPDATE payment SET refund_reserved_paise = 1000 WHERE booking_id = ?", b);
        var cmd = new RefundCommand(b, Basis.POLICY, 750L, 75, "CUSTOMER", EventContext.NONE);
        assertThat(fx.create(b, cmd)).isEqualTo(RefundOutcome.REJECTED);
        assertThat(fx.refund(b).get("reserved_paise")).isEqualTo(0L);
        assertThat(fx.refund(b).get("escalation_reason")).isEqualTo("REJECTED_CAP");
        assertThat(fx.reserved(b)).isEqualTo(1000L);
    }

    @Test
    void aCompensationWithNothingLeftCreatesNothing() {
        UUID b = fx.settled(1000);
        fx.jdbc.update("UPDATE payment SET refund_reserved_paise = 600, refunded_paise = 400 WHERE booking_id = ?", b);
        assertThat(fx.create(b, RefundCommand.full(b, "COMPENSATION", EventContext.NONE)))
                .isEqualTo(RefundOutcome.NOTHING);
    }
}
