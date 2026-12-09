package dev.seatflow.payment;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.payment.testsupport.PaymentStack;
import dev.seatflow.payment.testsupport.RefundRig;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** An admin's Idempotency-Key makes a resend a replay (project-rules.md invariant 6). */
class AdminIdempotencyIT {

    private static RefundRig r;
    private static final String ADMIN = PaymentStack.token("seatflow-admin", "admin");

    @BeforeAll
    static void start() throws Exception {
        r = new RefundRig();
    }

    @AfterAll
    static void stop() {
        // the seeded policy is what other tests read: put it back
        r.jdbc.update("DELETE FROM refund_policy WHERE created_by <> 'system'");
        r.jdbc.update("UPDATE refund_policy SET active = true WHERE version = 1");
        r.close();
    }

    @BeforeEach
    void clean() throws Exception {
        r.park();
    }

    private static PaymentStack.Reply post(String path, String key, String body) throws Exception {
        return PaymentStack.call(r.w.app, "POST", path, ADMIN, key, body);
    }

    @Test
    void theSameKeyTwiceRetriesOnceAndReplaysTheSameAnswerWithTheSameProviderKey() throws Exception {
        UUID b = r.booking(45000);
        UUID id = r.refund(b, 75);
        r.stub.refundCreate("refund-status-failed");
        r.worker.tick();
        r.stub.refundRetry("refund-retry");
        String path = "/admin/v1/refunds/" + id + "/retry";
        String body = "{\"reasonCode\":\"CARD_REISSUED\"}";

        var first = post(path, "idem-key-0001", body);
        var second = post(path, "idem-key-0001", body);

        assertThat(first.status()).isEqualTo(202);
        assertThat(second.status()).isEqualTo(202);
        assertThat(second.body()).isEqualTo(first.body());
        assertThat(r.paymentEvents("RefundRetried", b)).isEqualTo(1);
        assertThat(r.paymentColumn(b, "refund_reserved_paise")).isEqualTo(33750);
        assertThat(r.stub.calls("POST", "/v1/refunds/")).isNotEmpty()
                .allSatisfy(c -> assertThat(c.header("Idempotency-Key")).isEqualTo("admin-retry:idem-key-0001"));
        assertThat(r.jdbc.queryForObject("SELECT count(*) FROM admin_request WHERE idempotency_key = 'idem-key-0001'",
                Integer.class)).isEqualTo(1);

        var other = post(path, "idem-key-0001", "{\"reasonCode\":\"SOMETHING_ELSE\"}");
        assertThat(other.status()).isEqualTo(409);
        assertThat(other.body()).contains("IDEMPOTENCY_CONFLICT");
        assertThat(r.paymentEvents("RefundRetried", b)).isEqualTo(1);
    }

    @Test
    void publishingAPolicyTwiceWithTheSameKeyMakesOneVersionAndTheOldOneStopsBeingActive() throws Exception {
        String slabs = "{\"slabs\":[{\"minSeconds\":172800,\"inclusive\":false,\"percent\":80},"
                + "{\"minSeconds\":14400,\"inclusive\":true,\"percent\":40}]}";
        int before = r.jdbc.queryForObject("SELECT count(*) FROM refund_policy", Integer.class);

        var first = post("/admin/v1/refund-policies", "policy-key-0001", slabs);
        var second = post("/admin/v1/refund-policies", "policy-key-0001", slabs);

        assertThat(first.status()).isEqualTo(201);
        assertThat(second.body()).isEqualTo(first.body());
        assertThat(r.jdbc.queryForObject("SELECT count(*) FROM refund_policy", Integer.class)).isEqualTo(before + 1);
        assertThat(r.jdbc.queryForObject("SELECT count(*) FROM refund_policy WHERE active", Integer.class)).isEqualTo(1);
        assertThat(r.jdbc.queryForObject("SELECT slabs->0->>'percent' FROM refund_policy WHERE active", String.class))
                .isEqualTo("80");
        assertThat(r.jdbc.queryForObject("SELECT count(*) FROM outbox WHERE body->>'type' = 'RefundPolicyPublished'",
                Integer.class)).isGreaterThanOrEqualTo(1);
    }

    @Test
    void slabsThatAreNotStrictlyDecreasingInTimeAndNonIncreasingInPercentAreRefused() throws Exception {
        String[] bad = {
            "{\"slabs\":[{\"minSeconds\":100,\"inclusive\":true,\"percent\":50},{\"minSeconds\":100,\"inclusive\":true,\"percent\":40}]}",
            "{\"slabs\":[{\"minSeconds\":100,\"inclusive\":true,\"percent\":50},{\"minSeconds\":200,\"inclusive\":true,\"percent\":40}]}",
            "{\"slabs\":[{\"minSeconds\":200,\"inclusive\":true,\"percent\":40},{\"minSeconds\":100,\"inclusive\":true,\"percent\":50}]}",
            "{\"slabs\":[{\"minSeconds\":200,\"inclusive\":true,\"percent\":101}]}",
            "{\"slabs\":[{\"minSeconds\":200,\"inclusive\":true,\"percent\":-1}]}",
            "{\"slabs\":[]}", "{}", "not json"};
        int before = r.jdbc.queryForObject("SELECT count(*) FROM refund_policy", Integer.class);
        for (int i = 0; i < bad.length; i++) {
            var reply = post("/admin/v1/refund-policies", "bad-slab-key-" + i, bad[i]);
            assertThat(reply.status()).as(bad[i]).isEqualTo(400);
        }
        assertThat(r.jdbc.queryForObject("SELECT count(*) FROM refund_policy", Integer.class)).isEqualTo(before);
    }

    @Test
    void retryVoidThatTheProviderAnswersNotEscalatedIsQueriedAndNeverAFailure() throws Exception {
        UUID b = r.booking(45000);
        UUID payment = r.jdbc.queryForObject("SELECT payment_id FROM payment WHERE booking_id = ?", UUID.class, b);
        r.stub.retryVoid("retry-void-not-escalated");
        r.stub.byReference("status-by-reference");

        var reply = post("/admin/v1/payments/" + payment + "/retry-void", "void-key-0001",
                "{\"mode\":\"VOID\",\"reasonCode\":\"CHECKED\"}");

        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.body()).contains("\"status\":\"ALREADY_DONE\"");     // nothing was retried: say so, no 202
        var void_ = r.stub.calls("POST", "/v1/payments/");
        assertThat(void_).hasSize(1);
        assertThat(void_.get(0).header("Idempotency-Key")).isEqualTo("admin-retry:void-key-0001");
        assertThat(void_.get(0).body()).contains("\"mode\":\"VOID\"");
        assertThat(r.stub.calls("GET", "/v1/payments/by-reference/")).hasSize(1);
        assertThat(r.jdbc.queryForObject("SELECT count(*) FROM outbox WHERE body->>'type' = 'AdminActionFailed' "
                + "AND body->'payload'->>'targetId' = ?", Integer.class, payment.toString())).isZero();
        assertThat(r.paymentEvents("PaymentVoidRetried", b)).isEqualTo(1);
        var again = post("/admin/v1/payments/" + payment + "/retry-void", "void-key-0001",
                "{\"mode\":\"VOID\",\"reasonCode\":\"CHECKED\"}");
        assertThat(again.status()).isEqualTo(200);
        assertThat(r.paymentEvents("PaymentVoidRetried", b)).isEqualTo(1);       // a replay writes no second event
    }

    @Test
    void retryVoidTheProviderAcceptsIsAppliedAndAuditedOncePerKey() throws Exception {
        UUID b = r.booking(45000);
        UUID payment = r.jdbc.queryForObject("SELECT payment_id FROM payment WHERE booking_id = ?", UUID.class, b);
        r.stub.retryVoid("retry-void-accepted");
        r.stub.byReference("status-by-reference");
        String path = "/admin/v1/payments/" + payment + "/retry-void";
        String body = "{\"mode\":\"REFUND\",\"reasonCode\":\"CHECKED\"}";

        var first = post(path, "void-key-0002", body);
        var second = post(path, "void-key-0002", body);

        assertThat(first.status()).isEqualTo(200);
        assertThat(first.body()).contains("\"status\":\"APPLIED\"").contains("\"paymentStatus\"");
        assertThat(second.status()).isEqualTo(200);
        assertThat(r.paymentEvents("PaymentVoidRetried", b)).isEqualTo(1);
        assertThat(r.jdbc.queryForObject("SELECT body->'actor'->>'role' || ':' || (body->'payload'->>'mode') "
                + "FROM outbox WHERE body->>'type' = 'PaymentVoidRetried' AND body->'payload'->>'bookingId' = ?",
                String.class, b.toString())).isEqualTo("admin:REFUND");
    }

    @Test
    void retryVoidWhileTheProviderIsUnavailableIs502AndTheSameKeyTriesAgain() throws Exception {
        UUID b = r.booking(45000);
        UUID payment = r.jdbc.queryForObject("SELECT payment_id FROM payment WHERE booking_id = ?", UUID.class, b);
        r.stub.raw("retry-void", 503, "{\"code\":\"UNAVAILABLE\",\"message\":\"down\"}");
        String path = "/admin/v1/payments/" + payment + "/retry-void";
        String body = "{\"mode\":\"VOID\",\"reasonCode\":\"CHECKED\"}";

        var down = post(path, "void-key-0003", body);
        assertThat(down.status()).isEqualTo(502);
        assertThat(down.body()).contains("PROVIDER_UNAVAILABLE");

        r.stub.retryVoid("retry-void-accepted");
        r.stub.byReference("status-by-reference");
        var up = post(path, "void-key-0003", body);

        assertThat(up.status()).isEqualTo(200);
        assertThat(up.body()).contains("\"status\":\"APPLIED\"");
        assertThat(r.stub.calls("POST", "/v1/payments/")).hasSize(2)
                .allSatisfy(c -> assertThat(c.header("Idempotency-Key")).isEqualTo("admin-retry:void-key-0003"));
        assertThat(r.paymentEvents("PaymentVoidRetried", b)).isEqualTo(1);
    }

    @Test
    void aPathIdThatIsNotAUuidIsAuditedAsAConstantNeverAsTheTypedText() throws Exception {
        String typed = "x".repeat(300);
        var reply = post("/admin/v1/refunds/" + typed + "/retry", "bad-id-key-01", "{\"reasonCode\":\"CHECKED\"}");

        assertThat(reply.status()).isEqualTo(404);
        assertThat(r.jdbc.queryForObject("SELECT count(*) FROM outbox WHERE body->>'type' = 'AdminActionFailed' "
                + "AND body->'payload'->>'targetId' = 'invalid-id'", Integer.class)).isGreaterThanOrEqualTo(1);
        assertThat(r.jdbc.queryForObject("SELECT count(*) FROM outbox WHERE body->'payload'->>'targetId' LIKE 'xxx%'",
                Integer.class)).isZero();
    }

    @Test
    void aPolicyWhoseLastSlabStillPaysWhenTheShowStartsIsRefusedAndTheDefaultShapeIsAccepted() throws Exception {
        var bad = post("/admin/v1/refund-policies", "tail-slab-key-1",
                "{\"slabs\":[{\"minSeconds\":172800,\"inclusive\":false,\"percent\":90},"
                        + "{\"minSeconds\":0,\"inclusive\":true,\"percent\":10}]}");
        assertThat(bad.status()).isEqualTo(400);
        var zeroTail = post("/admin/v1/refund-policies", "tail-slab-key-2",
                "{\"slabs\":[{\"minSeconds\":172800,\"inclusive\":false,\"percent\":90},"
                        + "{\"minSeconds\":0,\"inclusive\":true,\"percent\":0}]}");
        assertThat(zeroTail.status()).isEqualTo(201);
    }
}
