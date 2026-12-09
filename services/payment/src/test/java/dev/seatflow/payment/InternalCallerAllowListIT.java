package dev.seatflow.payment;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.payment.testsupport.PaymentStack;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

/** Invariant 12: the service validates the token and the calling client itself. */
class InternalCallerAllowListIT {

    private static ConfigurableApplicationContext app;

    @BeforeAll
    static void start() {
        app = PaymentStack.start();
    }

    @AfterAll
    static void stop() {
        app.close();
    }

    private static int create(String token, UUID booking) throws Exception {
        return PaymentStack.call(app, "POST", "/internal/v1/payments", token, "booking:" + booking + ":charge",
                "{\"bookingId\":\"" + booking + "\",\"userId\":\"u\",\"amountPaise\":100,\"currency\":\"INR\","
                        + "\"cardToken\":\"t\",\"payBy\":\"" + Instant.now().plusSeconds(600) + "\"}").status();
    }

    @Test
    void onlyTheBookingClientMayCall() throws Exception {
        UUID booking = UUID.randomUUID();
        assertThat(create(PaymentStack.token("seatflow-notification", "service"), booking)).isEqualTo(403);
        assertThat(create(PaymentStack.token("seatflow-payment", "service"), booking)).isEqualTo(403);
        assertThat(create(PaymentStack.token("seatflow-svc", "service"), booking)).isEqualTo(403);
        assertThat(create(PaymentStack.token("seatflow-web", "customer"), booking)).isEqualTo(403);
        // the right client without the service role
        assertThat(create(PaymentStack.token("seatflow-booking"), booking)).isEqualTo(403);
        assertThat(app.getBean(JdbcTemplate.class)
                .queryForObject("SELECT count(*) FROM payment WHERE booking_id = ?", Integer.class, booking)).isZero();

        assertThat(create(PaymentStack.token("seatflow-booking", "service"), booking)).isEqualTo(202);
    }

    @Test
    void theReadEndpointIsAllowListedToo() throws Exception {
        String path = "/internal/v1/payments/by-booking/" + UUID.randomUUID();
        assertThat(PaymentStack.call(app, "GET", path, PaymentStack.token("seatflow-notification", "service"),
                null, null).status()).isEqualTo(403);
        assertThat(PaymentStack.call(app, "GET", path, PaymentStack.token("seatflow-web", "customer"),
                null, null).status()).isEqualTo(403);
        assertThat(PaymentStack.call(app, "GET", path, "garbage", null, null).status()).isEqualTo(401);
        assertThat(PaymentStack.call(app, "GET", path, PaymentStack.token("seatflow-booking", "service"),
                null, null).status()).isEqualTo(404);
    }
}
