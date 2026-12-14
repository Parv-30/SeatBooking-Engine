package dev.seatflow.booking;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.seatflow.booking.testsupport.BookingStack;
import dev.seatflow.booking.testsupport.CheckoutHarness;
import dev.seatflow.booking.testsupport.StubPayment;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Payment start (RFC 0002 6.4, B5, B7; X3, F5, F30): one payment per booking, only {@code 409 BOOKING_CLOSED} and
 * {@code 409 PAY_BY_EXPIRED} mean there is none, everything else is retried with the same idempotency key, and the
 * card token is gone as soon as Payment has it or the booking ends.
 */
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class PaymentStartIT {

    @Container
    static final PostgreSQLContainer POSTGRES = BookingStack.postgres();

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String CARD = "tok_5f2a9c0d17be4e8aa1";
    private static CheckoutHarness h;

    @BeforeAll
    static void start() throws Exception {
        h = CheckoutHarness.start(POSTGRES, "--payment.read-timeout=700ms");
    }

    @AfterAll
    static void stop() throws Exception {
        h.close();
    }

    /** The failures one test scripts must not open the breaker for the next one. */
    @BeforeEach
    void closedBreaker() {
        h.app.getBean(CircuitBreakerRegistry.class).circuitBreaker("payment").reset();
    }

    private double alerts(String type) {
        return h.app.getBean(MeterRegistry.class).counter("booking_alerts_total", "type", type).count();
    }

    private String sagaText(UUID id) {
        return h.jdbc.queryForObject("SELECT row_to_json(s)::text FROM saga_state s WHERE booking_id = ?", String.class, id);
    }

    private List<String> eventBodies(UUID id) {
        return h.jdbc.queryForList("SELECT body::text FROM outbox WHERE aggregate_id = ? ORDER BY id", String.class,
                id.toString());
    }

    private JsonNode payload(UUID id, String type) throws Exception {
        for (String body : eventBodies(id)) {
            JsonNode event = JSON.readTree(body);
            if (event.path("type").asText().equals(type)) {
                return event.path("payload");
            }
        }
        throw new AssertionError("no " + type + " event");
    }

    @Test
    void crashBeforeCall(CapturedOutput output) throws Exception {
        UUID id = h.awaitingPayment("hold-x3", "A1", "A2");

        BookingStack.Reply reply = h.pay(CheckoutHarness.USER, id, CARD);

        // B5 committed and the process dies here: nothing has called Payment yet
        assertThat(reply.status()).as(reply.body()).isEqualTo(202);
        assertThat(JSON.readTree(reply.body()).path("status").asText()).isEqualTo("AWAITING_PAYMENT");
        assertThat(h.booking(id)).containsEntry("card_token", CARD).containsEntry("payment_id", null);
        assertThat(h.booking(id).get("payment_requested_at")).isNotNull();
        assertThat(h.saga(id)).containsEntry("step", "START_PAYMENT").containsEntry("status", "ACTIVE");
        assertThat(h.events(id)).containsExactly("BookingCreated", "BookingAwaitingPayment", "PaymentRequested");
        assertThat(payload(id, "PaymentRequested").path("amountPaise").asLong()).isEqualTo(50000L);
        assertThat(h.payment.creates(id)).isEmpty();

        h.sweepUntilQuiet(3); // the restarted service

        assertThat(h.payment.creates(id)).hasSize(1);
        StubPayment.Create call = h.payment.creates(id).get(0);
        assertThat(call.idempotencyKey()).isEqualTo("booking:" + id + ":charge");
        assertThat(call.authorization()).isEqualTo("Bearer " + StubPayment.TOKEN);
        assertThat(call.correlationId()).isEqualTo(h.booking(id).get("correlation_id"));
        assertThat(call.traceparent()).startsWith("00-" + h.booking(id).get("trace_id") + "-");
        List<String> fields = new ArrayList<>();
        call.body().fieldNames().forEachRemaining(fields::add);
        assertThat(fields).containsExactlyInAnyOrder("bookingId", "userId", "amountPaise", "currency", "cardToken",
                "payBy");
        assertThat(call.body().path("userId").asText()).isEqualTo(CheckoutHarness.USER);
        assertThat(call.body().path("amountPaise").asLong()).isEqualTo(50000L);
        assertThat(call.body().path("currency").asText()).isEqualTo("INR");
        assertThat(call.body().path("cardToken").asText()).isEqualTo(CARD);
        assertThat(Instant.parse(call.body().path("payBy").asText()))
                .isEqualTo(((java.sql.Timestamp) h.booking(id).get("pay_by")).toInstant());

        assertThat(h.booking(id)).containsEntry("payment_id", h.payment.paymentOf(id)).containsEntry("card_token", null);
        assertThat(h.status(id)).isEqualTo("AWAITING_PAYMENT");
        assertThat(h.saga(id)).containsEntry("status", "DONE").containsEntry("last_ok_step", "START_PAYMENT");
        // the token is nowhere but in the call to Payment
        assertThat(sagaText(id)).doesNotContain(CARD);
        assertThat(eventBodies(id)).noneMatch(body -> body.contains(CARD));
        assertThat(output.getAll()).doesNotContain(CARD);
    }

    @Test
    void theViewSaysWhetherPaymentWasRequested() throws Exception {
        UUID id = h.awaitingPayment("hold-view", "A1");
        String token = BookingStack.token(CheckoutHarness.USER, "customer");

        BookingStack.Reply before = BookingStack.call(h.app, "GET", "/v1/bookings/" + id, token, null, null);
        assertThat(h.pay(CheckoutHarness.USER, id, CARD).status()).isEqualTo(202);
        BookingStack.Reply after = BookingStack.call(h.app, "GET", "/v1/bookings/" + id, token, null, null);
        BookingStack.Reply list = BookingStack.call(h.app, "GET", "/v1/bookings", token, null, null);

        assertThat(JSON.readTree(before.body()).path("paymentRequested").asBoolean(true)).isFalse();
        assertThat(JSON.readTree(after.body()).path("paymentRequested").asBoolean(false)).isTrue();
        assertThat(list.body()).contains("\"paymentRequested\":true").doesNotContain(CARD);
        assertThat(after.body()).doesNotContain(CARD);
        // finish the payment step: left due, a later test's sweep would give it that test's scripted answer
        h.sweepUntilQuiet(3);
    }

    @Test
    void definitiveRejection(CapturedOutput output) throws Exception {
        for (String code : List.of("BOOKING_CLOSED", "PAY_BY_EXPIRED")) {
            UUID id = h.awaitingPayment("hold-rej-" + code.toLowerCase(), "B1");
            assertThat(h.pay(CheckoutHarness.USER, id, CARD).status()).isEqualTo(202);
            h.payment.queueCreate("409:" + code);

            h.runner().sweepOnce(10);

            assertThat(h.status(id)).as(code).isEqualTo("FAILED_PAYMENT");
            assertThat(h.booking(id)).as(code).containsEntry("card_token", null).containsEntry("status_reason", code)
                    .containsEntry("payment_id", null);
            assertThat(h.saga(id)).as(code).containsEntry("step", "RELEASE_SEATS").containsEntry("status", "ACTIVE")
                    .containsEntry("release_reason", "PAYMENT_FAILED");
            assertThat(h.events(id)).as(code).containsExactly("BookingCreated", "BookingAwaitingPayment",
                    "PaymentRequested", "BookingFailed");
            assertThat(payload(id, "BookingFailed").path("reason").asText()).isEqualTo(code);
            assertThat(payload(id, "BookingFailed").path("status").asText()).isEqualTo("FAILED_PAYMENT");

            h.sweepUntilQuiet(3);

            assertThat(h.seat.rows(id)).as(code).isEmpty();
            assertThat(h.saga(id)).as(code).containsEntry("status", "DONE");
            assertThat(h.payment.creates(id)).as(code).hasSize(1);
        }
        assertThat(output.getAll()).doesNotContain(CARD);
    }

    @Test
    void aFlaggedBookingThatFailsClearsTheSeatFlag() throws Exception {
        UUID id = h.awaitingPayment("hold-rej-pu", "B2");
        assertThat(h.pay(CheckoutHarness.USER, id, CARD).status()).isEqualTo(202);
        // B8 (the flag-lead sweep arrives with a later task): flagged, outcome unknown
        h.jdbc.update("UPDATE booking SET status = 'PAYMENT_UNKNOWN', seat_flagged_at = now(), version = version + 1 "
                + "WHERE booking_id = ?", id);
        h.payment.queueCreate("409:PAY_BY_EXPIRED");

        h.runner().sweepOnce(10);

        assertThat(h.status(id)).isEqualTo("FAILED_PAYMENT");
        assertThat(h.booking(id)).containsEntry("card_token", null);
        assertThat(h.events(id)).containsSubsequence("PaymentRequested", "PaymentResolved", "BookingFailed");
        assertThat(payload(id, "PaymentResolved").path("resolution").asText()).isEqualTo("FAILED");
        h.sweepUntilQuiet(3);
        assertThat(h.seat.rows(id)).isEmpty();
    }

    @Test
    void otherErrorsRetry(CapturedOutput output) throws Exception {
        String bad = "{\"code\":\"OK\"}";
        List<String> answers = List.of("400:INVALID_REQUEST", "401:UNAUTHORIZED", "403:FORBIDDEN", "404:NOT_FOUND",
                "422:UNPROCESSABLE", "429:TOO_MANY_REQUESTS", "500:INTERNAL", "503", "409:SOMETHING_ELSE", "409",
                "400:BOOKING_CLOSED", "raw:200:" + bad, "raw:202:" + bad, "raw:202:not json",
                "raw:202:{\"paymentId\":\"" + UUID.randomUUID() + "\",\"bookingId\":\"" + UUID.randomUUID() + "\"}",
                // a peer that echoes the token as its code must not get it into the logs or saga_state
                "400:" + CARD, "slow", "drop");
        int n = 0;
        for (String answer : answers) {
            UUID id = h.awaitingPayment("hold-retry-" + n++, "B3");
            assertThat(h.pay(CheckoutHarness.USER, id, CARD).status()).isEqualTo(202);
            double before = alerts("payment_create_retry");
            h.app.getBean(CircuitBreakerRegistry.class).circuitBreaker("payment").reset();
            h.payment.queueCreate(answer);

            h.runner().sweepOnce(10);

            assertThat(h.status(id)).as(answer).isEqualTo("AWAITING_PAYMENT");
            assertThat(h.booking(id)).as(answer).containsEntry("card_token", CARD).containsEntry("payment_id", null);
            assertThat(h.saga(id)).as(answer).containsEntry("step", "START_PAYMENT").containsEntry("status", "ACTIVE")
                    .containsEntry("retry_count", 1);
            assertThat(h.events(id)).as(answer).containsExactly("BookingCreated", "BookingAwaitingPayment",
                    "PaymentRequested");
            assertThat(alerts("payment_create_retry")).as(answer).isEqualTo(before + 1);
            assertThat(sagaText(id)).as(answer).doesNotContain(CARD);

            h.makeDue(id);
            h.runner().sweepOnce(10); // the next attempt is accepted

            assertThat(h.booking(id)).as(answer).containsEntry("card_token", null)
                    .containsEntry("payment_id", h.payment.paymentOf(id));
            assertThat(h.payment.creates(id)).as(answer).hasSize(2);
            assertThat(h.payment.creates(id)).as(answer + ": same key")
                    .allMatch(c -> c.idempotencyKey().equals("booking:" + id + ":charge"));
        }
        assertThat(output.getAll()).doesNotContain(CARD);
    }

    @Test
    void anOutageOfPaymentChangesNothing() throws Exception {
        UUID id = h.awaitingPayment("hold-down", "A1");
        assertThat(h.pay(CheckoutHarness.USER, id, CARD).status()).isEqualTo(202);
        h.payment.stop();
        try {
            h.runner().sweepOnce(10);
        } finally {
            h.payment.restart();
        }
        assertThat(h.status(id)).isEqualTo("AWAITING_PAYMENT");
        assertThat(h.booking(id)).containsEntry("card_token", CARD);
        assertThat(h.saga(id)).containsEntry("status", "ACTIVE").containsEntry("retry_count", 1);
        h.makeDue(id);
        h.sweepUntilQuiet(3);
        assertThat(h.booking(id)).containsEntry("card_token", null).containsEntry("payment_id", h.payment.paymentOf(id));
    }

    @Test
    void replayAfterPayBy() throws Exception {
        UUID id = h.awaitingPayment("hold-f30", "A2");
        assertThat(h.pay(CheckoutHarness.USER, id, CARD).status()).isEqualTo(202);
        h.payment.queueCreate("drop"); // Payment accepted; the saga never heard

        h.runner().sweepOnce(10);

        UUID paymentId = h.payment.paymentOf(id);
        assertThat(paymentId).isNotNull();
        assertThat(h.booking(id)).containsEntry("payment_id", null).containsEntry("card_token", CARD);

        h.jdbc.update("UPDATE booking SET pay_by = now() - interval '1 minute' WHERE booking_id = ?", id);
        h.makeDue(id);
        h.runner().sweepOnce(10);

        assertThat(Instant.parse(h.payment.creates(id).get(1).body().path("payBy").asText())).isBefore(Instant.now());
        assertThat(h.booking(id)).containsEntry("payment_id", paymentId).containsEntry("card_token", null);
        assertThat(h.status(id)).isEqualTo("AWAITING_PAYMENT");
        assertThat(h.events(id)).doesNotContain("BookingFailed");
        assertThat(h.saga(id)).containsEntry("status", "DONE");
    }

    @Test
    void aSecondPayReturnsTheSameViewAndMakesOnePayment() throws Exception {
        UUID id = h.awaitingPayment("hold-twice", "B1", "B2");
        BookingStack.Reply first = h.pay(CheckoutHarness.USER, id, CARD);

        BookingStack.Reply again = h.pay(CheckoutHarness.USER, id, "tok_anothercard00");

        assertThat(again.status()).isEqualTo(202);
        assertThat(JSON.readTree(again.body())).isEqualTo(JSON.readTree(first.body()));
        assertThat(h.booking(id)).containsEntry("card_token", CARD);
        h.sweepUntilQuiet(3);
        BookingStack.Reply afterAccept = h.pay(CheckoutHarness.USER, id, "tok_anothercard00");
        assertThat(afterAccept.status()).isEqualTo(202);
        assertThat(h.booking(id)).containsEntry("card_token", null);
        h.sweepUntilQuiet(3);
        assertThat(h.payment.creates(id)).hasSize(1);
        assertThat(h.payment.creates(id).get(0).body().path("cardToken").asText()).isEqualTo(CARD);
        assertThat(h.events(id).stream().filter("PaymentRequested"::equals)).hasSize(1);
        assertThat(h.saga(id)).containsEntry("step", "START_PAYMENT").containsEntry("status", "DONE");
    }

    @Test
    void aDeclinedBookingAnswersASecondPayWithItsViewAndNeverChargesAgain() throws Exception {
        UUID id = h.awaitingPayment("hold-after-fail", "A1");
        h.pay(CheckoutHarness.USER, id, CARD);
        h.payment.queueCreate("409:BOOKING_CLOSED");
        h.sweepUntilQuiet(3);

        BookingStack.Reply again = h.pay(CheckoutHarness.USER, id, "tok_anothercard00");

        assertThat(again.status()).isEqualTo(202);
        assertThat(JSON.readTree(again.body()).path("status").asText()).isEqualTo("FAILED_PAYMENT");
        assertThat(h.booking(id)).containsEntry("card_token", null);
        h.sweepUntilQuiet(3);
        assertThat(h.payment.creates(id)).hasSize(1);
    }

    @Test
    void concurrentPaysRequestOnePayment() throws Exception {
        UUID id = h.awaitingPayment("hold-race", "A1", "A2");
        try (var pool = Executors.newFixedThreadPool(8)) {
            CountDownLatch go = new CountDownLatch(1);
            List<Future<BookingStack.Reply>> replies = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                String card = "tok_racecard0000" + i;
                replies.add(pool.submit(() -> {
                    go.await();
                    return h.pay(CheckoutHarness.USER, id, card);
                }));
            }
            go.countDown();
            for (Future<BookingStack.Reply> reply : replies) {
                assertThat(reply.get().status()).as(reply.get().body()).isEqualTo(202);
            }
        }
        assertThat(h.events(id).stream().filter("PaymentRequested"::equals)).hasSize(1);
        h.sweepUntilQuiet(3);
        assertThat(h.payment.creates(id)).hasSize(1);
    }

    @Test
    void payAfterPayByIsRefused() throws Exception {
        UUID id = h.awaitingPayment("hold-late", "A1");
        h.jdbc.update("UPDATE booking SET pay_by = now() - interval '1 second' WHERE booking_id = ?", id);

        BookingStack.Reply reply = h.pay(CheckoutHarness.USER, id, CARD);

        assertThat(reply.status()).isEqualTo(409);
        assertThat(JSON.readTree(reply.body()).path("code").asText()).isEqualTo("PAY_BY_EXPIRED");
        assertThat(reply.body()).doesNotContain(CARD);
        assertThat(h.booking(id)).containsEntry("card_token", null).containsEntry("payment_requested_at", null);
        assertThat(h.events(id)).doesNotContain("PaymentRequested");
        assertThat(h.saga(id)).containsEntry("step", "RESERVE_SEATS");
    }

    @Test
    void payNeedsABookingThatAwaitsPayment() throws Exception {
        UUID id = h.create("hold-pending", "A1"); // still PENDING: nothing is reserved

        BookingStack.Reply reply = h.pay(CheckoutHarness.USER, id, CARD);

        assertThat(reply.status()).isEqualTo(409);
        assertThat(JSON.readTree(reply.body()).path("code").asText()).isEqualTo("BOOKING_NOT_PAYABLE");
        assertThat(h.booking(id)).containsEntry("card_token", null).containsEntry("payment_requested_at", null);
        h.jdbc.update("UPDATE booking SET status = 'EXPIRED' WHERE booking_id = ?", id);
        assertThat(h.pay(CheckoutHarness.USER, id, CARD).status()).isEqualTo(409);
    }

    @Test
    void onlyTheOwnerPays() throws Exception {
        UUID id = h.awaitingPayment("hold-owner", "A1");
        String body = "{\"cardToken\":\"" + CARD + "\"}";
        String path = "/v1/bookings/" + id + "/pay";

        BookingStack.Reply stranger = h.pay("user-mallory", id, CARD);

        assertThat(stranger.status()).isEqualTo(404);
        assertThat(JSON.readTree(stranger.body()).path("code").asText()).isEqualTo("BOOKING_NOT_FOUND");
        assertThat(h.pay(CheckoutHarness.USER, UUID.randomUUID(), CARD).status()).isEqualTo(404);
        assertThat(BookingStack.call(h.app, "POST", path, null, "k1", body).status()).isEqualTo(401);
        assertThat(BookingStack.call(h.app, "POST", path, BookingStack.token(CheckoutHarness.USER, "support"), "k1",
                body).status()).isEqualTo(403);
        assertThat(h.booking(id)).containsEntry("card_token", null).containsEntry("payment_requested_at", null);
    }

    @Test
    void badRequestsStoreNothing(CapturedOutput output) throws Exception {
        UUID id = h.awaitingPayment("hold-bad", "A1");
        String path = "/v1/bookings/" + id + "/pay";
        String user = BookingStack.token(CheckoutHarness.USER, "customer");
        String ok = "{\"cardToken\":\"" + CARD + "\"}";

        assertThat(BookingStack.call(h.app, "POST", path, user, null, ok).body()).contains("IDEMPOTENCY_KEY_REQUIRED");
        assertThat(BookingStack.call(h.app, "POST", path, user, "bad key", ok).body())
                .contains("INVALID_IDEMPOTENCY_KEY");
        // a card number is not a token, and must never be stored
        for (String token : List.of("4111111111111111", "tok_", "tok_has space", "tok_<script>",
                "tok_" + "a".repeat(200), "",
                // the Ledger accepts tok_[A-Za-z0-9]{8,64} only: anything else must not use up the one payment
                "tok_abc", "tok_abc-defgh", "tok_abc_defgh", "tok_" + "a".repeat(65))) {
            BookingStack.Reply reply = h.pay(CheckoutHarness.USER, id, token);
            assertThat(reply.status()).as(token).isEqualTo(400);
            assertThat(reply.body()).as(token).contains("INVALID_CARD_TOKEN").doesNotContain("4111111111111111");
        }
        for (String body : List.of("{}", "{\"cardToken\":null}",
                "{\"cardToken\":\"" + CARD + "\",\"amountPaise\":1}", "{\"cardToken\":\"" + CARD + "\"")) {
            BookingStack.Reply reply = BookingStack.call(h.app, "POST", path, user, "k1", body);
            assertThat(reply.status()).as(body).isEqualTo(400);
            assertThat(reply.body()).as(body).doesNotContain(CARD);
        }
        assertThat(h.booking(id)).containsEntry("card_token", null).containsEntry("payment_requested_at", null);
        assertThat(output.getAll()).doesNotContain(CARD).doesNotContain("4111111111111111");
    }

    @Test
    void aBookingThatLeftCheckoutIsNotCharged() throws Exception {
        UUID id = h.awaitingPayment("hold-left", "A1");
        assertThat(h.pay(CheckoutHarness.USER, id, CARD).status()).isEqualTo(202);
        assertThat(h.booking(id)).containsEntry("card_token", CARD);
        h.jdbc.update("UPDATE booking SET status = 'COMPENSATING', version = version + 1 WHERE booking_id = ?", id);

        h.sweepUntilQuiet(3);

        assertThat(h.payment.creates(id)).isEmpty();
        assertThat(h.booking(id)).containsEntry("card_token", null);
        assertThat(h.saga(id)).containsEntry("status", "DONE");
    }

    @Test
    void aStepWithoutATokenAndWithoutAPaymentStopsForAPerson() throws Exception {
        UUID id = h.awaitingPayment("hold-notoken", "A1");
        h.pay(CheckoutHarness.USER, id, CARD);
        h.jdbc.update("UPDATE booking SET card_token = NULL WHERE booking_id = ?", id);

        h.sweepUntilQuiet(3);

        assertThat(h.payment.creates(id)).isEmpty();
        assertThat(h.status(id)).isEqualTo("AWAITING_PAYMENT");
        assertThat(h.saga(id)).containsEntry("status", "STUCK").containsEntry("last_error_code", "NO_CARD_TOKEN");
        h.jdbc.update("UPDATE saga_state SET status = 'DONE' WHERE booking_id = ?", id);
    }

    @Test
    void byBookingReadsThePaymentAndKnowsThereIsNone() throws Exception {
        var client = h.app.getBean(dev.seatflow.booking.payment.PaymentClient.class);
        UUID id = h.awaitingPayment("hold-read", "A1");
        assertThat(client.byBooking(id)).isEmpty();
        h.pay(CheckoutHarness.USER, id, CARD);
        h.sweepUntilQuiet(3);

        var state = client.byBooking(id).orElseThrow();

        assertThat(state.paymentId()).isEqualTo(h.payment.paymentOf(id));
        assertThat(state.bookingId()).isEqualTo(id);
        assertThat(state.status()).isEqualTo("INITIATED");
        assertThat(state.amountPaise()).isEqualTo(50000L);
        assertThat(state.refund()).isNull();
    }
}
