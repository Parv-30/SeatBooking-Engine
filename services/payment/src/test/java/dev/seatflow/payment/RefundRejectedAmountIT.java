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

/** RFC 0002 5.3 step 4: a wrong requested amount is recorded, escalated, and never paid. */
class RefundRejectedAmountIT {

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
    void aRequestedAmountThatIsNotThePolicyAmountIsEscalatedWithPaymentsOwnAmount() {
        UUID b = fx.settled(45000);
        var cmd = new RefundCommand(b, Basis.POLICY, 40000L, 75, "CUSTOMER", new EventContext("evt-9"));
        assertThat(fx.create(b, cmd)).isEqualTo(RefundOutcome.REJECTED);
        var r = fx.refund(b);
        assertThat(r.get("status")).isEqualTo("FAILED_ESCALATED");
        assertThat(r.get("amount_paise")).isEqualTo(33750L);
        assertThat(r.get("requested_paise")).isEqualTo(40000L);
        assertThat(r.get("reserved_paise")).isEqualTo(33750L);
        assertThat(r.get("fee_paise")).isEqualTo(11250L);
        assertThat(r.get("escalation_reason")).isEqualTo("REJECTED_AMOUNT");
        assertThat(r.get("escalated_at")).isNotNull();
        assertThat(fx.reserved(b)).isEqualTo(33750L);
        assertThat(fx.events(b, "RefundRejected")).isEqualTo(1);
        assertThat(fx.events(b, "RefundCreated")).isZero();
        String payload = fx.jdbc.queryForObject("SELECT body->'payload' FROM outbox WHERE body->>'type' = "
                + "'RefundRejected' AND body->'payload'->>'bookingId' = ?", String.class, b.toString());
        assertThat(payload).contains("\"amountPaise\": 33750").contains("\"requestedPaise\": 40000")
                .contains("REJECTED_AMOUNT");
    }

    @Test
    void aRequestedAmountAboveThePaymentIsStillOnlyPaymentsOwnAmount() {
        UUID b = fx.settled(1000);
        var cmd = new RefundCommand(b, Basis.POLICY, 5000L, 90, "CUSTOMER", EventContext.NONE);
        assertThat(fx.create(b, cmd)).isEqualTo(RefundOutcome.REJECTED);
        assertThat(fx.refund(b).get("amount_paise")).isEqualTo(900L);
        assertThat(fx.reserved(b)).isEqualTo(900L);
    }

    @Test
    void aWrongAmountForAZeroPercentSlabIsRecordedWithNothingReserved() {
        UUID b = fx.settled(1000);
        var cmd = new RefundCommand(b, Basis.POLICY, 100L, 0, "CUSTOMER", EventContext.NONE);
        assertThat(fx.create(b, cmd)).isEqualTo(RefundOutcome.REJECTED);
        assertThat(fx.refund(b).get("amount_paise")).isEqualTo(0L);
        assertThat(fx.refund(b).get("reserved_paise")).isEqualTo(0L);
        assertThat(fx.reserved(b)).isZero();
    }
}
