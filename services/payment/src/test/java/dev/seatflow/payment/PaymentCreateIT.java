package dev.seatflow.payment;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.payment.app.CreatePayment;
import dev.seatflow.payment.app.PaymentCreator;
import dev.seatflow.payment.testsupport.PaymentStack;
import dev.seatflow.payment.testsupport.PaymentStack.Reply;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

class PaymentCreateIT {

    private static ConfigurableApplicationContext app;
    private static JdbcTemplate jdbc;

    @BeforeAll
    static void start() {
        app = PaymentStack.start();
        jdbc = app.getBean(JdbcTemplate.class);
    }

    @AfterAll
    static void stop() {
        app.close();
    }

    private static String body(UUID booking, Instant payBy) {
        return "{\"bookingId\":\"" + booking + "\",\"userId\":\"u-1\",\"amountPaise\":50000,\"currency\":\"INR\","
                + "\"cardToken\":\"tok_test_1\",\"payBy\":\"" + payBy + "\"}";
    }

    private static Reply post(UUID booking, Instant payBy, String key) throws Exception {
        return PaymentStack.call(app, "POST", "/internal/v1/payments",
                PaymentStack.token("seatflow-booking", "service"), key, body(booking, payBy));
    }

    private static int events(String type, UUID booking) {
        return jdbc.queryForObject("SELECT count(*) FROM outbox WHERE body->>'type' = ? "
                + "AND body->'payload'->>'bookingId' = ?", Integer.class, type, booking.toString());
    }

    @Test
    void createReplayAndExpiry() throws Exception {
        UUID booking = UUID.randomUUID();
        String key = "booking:" + booking + ":charge";
        Instant payBy = Instant.now().plusSeconds(600);

        Reply first = post(booking, payBy, key);
        assertThat(first.status()).isEqualTo(202);
        assertThat(first.body()).contains("\"status\":\"INITIATED\"").contains(booking.toString());
        assertThat(events("PaymentInitiated", booking)).isEqualTo(1);

        Reply replay = post(booking, payBy, key);
        assertThat(replay.status()).isEqualTo(202);
        assertThat(replay.body()).isEqualTo(first.body());
        assertThat(events("PaymentInitiated", booking)).isEqualTo(1);

        // an accepted create replays even after pay_by, and with a changed body
        jdbc.update("UPDATE payment SET pay_by = now() - interval '1 second' WHERE booking_id = ?", booking);
        assertThat(post(booking, Instant.now().minusSeconds(5), key).body()).isEqualTo(first.body());

        // a new booking already past pay_by: no row
        UUID late = UUID.randomUUID();
        Reply expired = post(late, Instant.now().minusSeconds(1), "booking:" + late + ":charge");
        assertThat(expired.status()).isEqualTo(409);
        assertThat(expired.body()).contains("PAY_BY_EXPIRED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment WHERE booking_id = ?", Integer.class, late))
                .isZero();
        assertThat(events("PaymentInitiated", late)).isZero();
    }

    @Test
    void theIdempotencyKeyIsRequiredAndBoundToTheBooking() throws Exception {
        UUID booking = UUID.randomUUID();
        Instant payBy = Instant.now().plusSeconds(600);
        assertThat(post(booking, payBy, null).status()).isEqualTo(400);
        assertThat(post(booking, payBy, "booking:" + UUID.randomUUID() + ":charge").status()).isEqualTo(400);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment WHERE booking_id = ?", Integer.class, booking))
                .isZero();
    }

    @Test
    void theCardTokenIsNotInEventsAndBodiesAreValidated() throws Exception {
        UUID booking = UUID.randomUUID();
        assertThat(post(booking, Instant.now().plusSeconds(600), "booking:" + booking + ":charge").status())
                .isEqualTo(202);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE body::text LIKE '%tok_test_1%'",
                Integer.class)).isZero();
        UUID other = UUID.randomUUID();
        Reply bad = PaymentStack.call(app, "POST", "/internal/v1/payments",
                PaymentStack.token("seatflow-booking", "service"), "booking:" + other + ":charge",
                "{\"bookingId\":\"" + other + "\",\"userId\":\"u\",\"amountPaise\":0,\"currency\":\"INR\","
                        + "\"cardToken\":\"t\",\"payBy\":\"" + Instant.now().plusSeconds(60) + "\"}");
        assertThat(bad.status()).isEqualTo(400);
    }

    @Test
    void byBookingReportsThePaymentOr404() throws Exception {
        UUID booking = UUID.randomUUID();
        String token = PaymentStack.token("seatflow-booking", "service");
        Reply missing = PaymentStack.call(app, "GET", "/internal/v1/payments/by-booking/" + booking, token, null, null);
        assertThat(missing.status()).isEqualTo(404);
        assertThat(missing.body()).contains("PAYMENT_NOT_FOUND");

        post(booking, Instant.now().plusSeconds(600), "booking:" + booking + ":charge");
        Reply found = PaymentStack.call(app, "GET", "/internal/v1/payments/by-booking/" + booking, token, null, null);
        assertThat(found.status()).isEqualTo(200);
        assertThat(found.body()).contains("\"status\":\"INITIATED\"", "\"amountPaise\":50000", "\"currency\":\"INR\"",
                "\"ledgerTransactionId\":null", "\"refundForced\":false", "\"refund\":null")
                .doesNotContain("tok_test_1");
    }

    @Test
    void concurrentCreatesOfOneBookingMakeOnePayment() throws Exception {
        PaymentCreator creator = app.getBean(PaymentCreator.class);
        UUID booking = UUID.randomUUID();
        var request = new CreatePayment(booking, "u", 1000, "INR", "tok", Instant.now().plusSeconds(600));
        var pool = java.util.concurrent.Executors.newFixedThreadPool(8);
        try {
            var futures = new java.util.ArrayList<java.util.concurrent.Future<UUID>>();
            for (int i = 0; i < 8; i++) {
                futures.add(pool.submit(() -> creator.create(request).paymentId()));
            }
            var ids = new java.util.HashSet<UUID>();
            for (var f : futures) {
                ids.add(f.get());
            }
            assertThat(ids).hasSize(1);
        } finally {
            pool.shutdownNow();
        }
        assertThat(events("PaymentInitiated", booking)).isEqualTo(1);
    }

    @Test
    void inputBoundsAreEnforced() throws Exception {
        String token = PaymentStack.token("seatflow-booking", "service");
        String far = Instant.now().plusSeconds(7200).toString();
        String near = Instant.now().plusSeconds(600).toString();
        String[][] bad = {
            {"1000000001", "u", "t", near}, {"100", "u".repeat(129), "t", near}, {"100", "u", "t".repeat(257), near},
            {"100", "u", "t", far}};
        for (String[] b : bad) {
            UUID booking = UUID.randomUUID();
            Reply r = PaymentStack.call(app, "POST", "/internal/v1/payments", token, "booking:" + booking + ":charge",
                    "{\"bookingId\":\"" + booking + "\",\"userId\":\"" + b[1] + "\",\"amountPaise\":" + b[0]
                            + ",\"currency\":\"INR\",\"cardToken\":\"" + b[2] + "\",\"payBy\":\"" + b[3] + "\"}");
            assertThat(r.status()).isEqualTo(400);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM payment WHERE booking_id = ?", Integer.class,
                    booking)).isZero();
        }
    }
}
