package dev.seatflow.payment;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.payment.app.RefundTransitions;
import dev.seatflow.payment.provider.ProviderClient;
import dev.seatflow.payment.testsupport.RefundRig;
import dev.seatflow.events.Actor;
import java.util.UUID;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** A crash around the provider call is found again by the lease and recovered by key: one provider refund (X-refund). */
class RefundCrashIT {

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

    @Test
    void duringProviderCallTheRestartQueriesAndNeverSendsASecondRefund() {
        UUID b = r.booking(45000);
        UUID id = r.refund(b, 75);
        r.stub.statefulRefunds(false);
        // the worker commits R2, the provider performs the refund, and the process dies before it writes the answer
        var send = r.w.app.getBean(RefundTransitions.class).startSend(id).orElseThrow();
        r.w.app.getBean(ProviderClient.class).createRefund(send.reference(), send.providerPaymentId(),
                send.amountPaise(), send.metadata());
        r.deadWorker(b);
        assertThat(r.status(b)).isEqualTo("PENDING");
        assertThat(r.stub.providerRefundCount()).isEqualTo(1);

        r.worker.tick();                       // the lease ran out: the refund is found and queried by reference

        assertThat(r.status(b)).isEqualTo("PENDING");
        assertThat(r.stub.refundCreates()).hasSize(1);
        assertThat(r.stub.providerRefundCount()).isEqualTo(1);
        r.stub.statefulRefunds(true);
        r.due(b);
        r.worker.tick();
        assertThat(r.status(b)).isEqualTo("SETTLED");
        assertThat(r.stub.refundCreates()).hasSize(1);
        assertThat(r.stub.providerRefundCount()).isEqualTo(1);
    }

    @Test
    void afterAnAdminRetryCommitsAndBeforeItsDispatchTheWorkerSendsTheRetryNotAReEscalation() {
        UUID b = r.booking(45000);
        UUID id = r.refund(b, 75);
        r.stub.refundCreate("refund-status-failed");
        r.worker.tick();                                           // the provider failed it: FAILED_ESCALATED
        assertThat(r.status(b)).isEqualTo("FAILED_ESCALATED");
        // the admin's R7 commits (with its key), then the process dies before the provider call
        new TransactionTemplate(r.w.app.getBean(PlatformTransactionManager.class)).executeWithoutResult(s ->
                r.w.app.getBean(RefundTransitions.class).adminRetry(id, new Actor("admin-1", "admin"), "CARD_REISSUED",
                        "admin-retry:crash-key-0001"));
        assertThat(r.status(b)).isEqualTo("PENDING");
        assertThat(r.stub.calls("POST", "/v1/refunds/")).isEmpty();
        r.stub.refundByReference("refund-status-failed");           // the provider still shows the old failed refund
        r.stub.refundRetry("refund-retry");
        r.deadWorker(b);

        r.worker.tick();

        assertThat(r.status(b)).isEqualTo("PENDING");               // not re-escalated
        var retries = r.stub.calls("POST", "/v1/refunds/");
        assertThat(retries).hasSize(1);
        assertThat(retries.get(0).header("Idempotency-Key")).isEqualTo("admin-retry:crash-key-0001");
        assertThat(r.jdbc.queryForObject("SELECT retry_provider_key FROM refund WHERE booking_id = ?", String.class, b))
                .isNull();                                          // answered: nothing left to finish
    }

    @Test
    void beforeTheProviderCallTheSameReferenceIsSentOnceAfterTheQuery() {
        UUID b = r.booking(45000);
        UUID id = r.refund(b, 75);
        r.stub.statefulRefunds(false);
        r.w.app.getBean(RefundTransitions.class).startSend(id).orElseThrow();   // R2 committed, nothing sent
        r.deadWorker(b);

        r.worker.tick();                       // query: the provider has none, so it is as good as unknown (R4)
        assertThat(r.status(b)).isEqualTo("UNKNOWN");
        assertThat(r.stub.refundCreates()).isEmpty();
        r.due(b);
        r.worker.tick();                       // query: none again, so R2 and resend with the same key

        assertThat(r.status(b)).isEqualTo("PENDING");
        assertThat(r.stub.refundCreates()).hasSize(1);
        assertThat(r.stub.refundCreates().get(0).header("Idempotency-Key")).isEqualTo("refund:" + b);
        assertThat(r.stub.providerRefundCount()).isEqualTo(1);
    }
}
