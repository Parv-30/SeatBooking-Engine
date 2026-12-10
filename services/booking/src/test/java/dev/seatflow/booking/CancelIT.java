package dev.seatflow.booking;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.seatflow.booking.cancel.CancelService;
import dev.seatflow.booking.testsupport.BookingStack;
import dev.seatflow.booking.testsupport.CheckoutHarness;
import dev.seatflow.booking.testsupport.Events;
import dev.seatflow.booking.testsupport.Sweeps;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** RFC 0002 7.2: the customer's quote and cancel (B17, B19). A1 + A2 = 50000 paise, the show is 72 h away. */
@Testcontainers
class CancelIT {

    @Container
    static final PostgreSQLContainer POSTGRES = BookingStack.postgres();

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ALICE = CheckoutHarness.USER;
    private static CheckoutHarness h;

    @BeforeAll
    static void start() throws Exception {
        h = CheckoutHarness.start(POSTGRES);
    }

    @AfterAll
    static void stop() throws Exception {
        h.close();
    }

    @BeforeEach
    void freeTheSeats() {
        h.jdbc.update("UPDATE saga_state SET status = 'DONE'");
        h.voidAllTickets();
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private static JsonNode json(BookingStack.Reply reply) throws Exception {
        return JSON.readTree(reply.body());
    }

    private static List<String> ticketStatuses(UUID id) {
        return h.jdbc.queryForList("SELECT status FROM ticket WHERE booking_id = ?", String.class, id);
    }

    private static void assertUntouched(UUID id) {
        assertThat(h.status(id)).isEqualTo("CONFIRMED");
        assertThat(ticketStatuses(id)).containsOnly("UNUSED");
        assertThat(h.events(id)).doesNotContain("CancellationDecided", "RefundRequested", "BookingCancelled");
        assertThat(h.saga(id)).containsEntry("step", "CONFIRM_SEATS").containsEntry("status", "DONE");
        assertThat(h.booking(id)).containsEntry("cancellation", null).containsEntry("refund_status", null);
    }

    @Test
    void quoteThenCancelVoidsTicketsDecidesTheRefundAndFreesTheSeats() throws Exception {
        UUID id = h.confirmed("hold-c-happy", "A1", "A2");
        // whatever left a token behind, a cancelled booking has none
        h.jdbc.update("UPDATE booking SET card_token = 'tok_leftover00000' WHERE booking_id = ?", id);

        BookingStack.Reply quote = h.quote(ALICE, id);
        assertThat(quote.status()).as(quote.body()).isEqualTo(200);
        assertThat(json(quote).path("percent").asInt()).isEqualTo(90);
        assertThat(json(quote).path("refundPaise").asLong()).isEqualTo(45000);
        assertThat(json(quote).path("feePaise").asLong()).isEqualTo(5000);
        assertThat(json(quote).path("cancellable").asBoolean()).isTrue();
        assertThat(json(quote).path("reason").asText("null")).isEqualTo("null");

        String key = key();
        BookingStack.Reply reply = h.cancel(ALICE, id, key, 45000);

        assertThat(reply.status()).as(reply.body()).isEqualTo(202);
        assertThat(json(reply).path("status").asText()).isEqualTo("CANCELLATION_PENDING");
        assertThat(json(reply).path("refund").path("status").asText()).isEqualTo("REQUESTED");
        assertThat(json(reply).path("refund").path("amountPaise").asLong()).isEqualTo(45000);
        assertThat(json(reply).path("refund").path("feePaise").asLong()).isEqualTo(5000);
        assertThat(ticketStatuses(id)).hasSize(2).containsOnly("VOID");
        assertThat(h.booking(id)).containsEntry("card_token", null).containsEntry("refund_status", "REQUESTED");
        assertThat(h.saga(id)).containsEntry("saga", "CANCEL").containsEntry("step", "RELEASE_SEATS")
                .containsEntry("status", "ACTIVE").containsEntry("release_reason", "CANCELLED");

        JsonNode decision = JSON.readTree(h.booking(id).get("cancellation").toString());
        assertThat(decision.path("trigger").asText()).isEqualTo("CUSTOMER");
        assertThat(decision.path("idempotencyKey").asText()).isEqualTo(key);
        assertThat(decision.path("slabPercent").asInt()).isEqualTo(90);
        assertThat(decision.path("refundPaise").asLong()).isEqualTo(45000);
        assertThat(decision.path("feePaise").asLong()).isEqualTo(5000);
        assertThat(decision.path("policyId").asText()).isEqualTo("11111111-1111-1111-1111-111111111111");
        assertThat(decision.path("actorId").asText()).isEqualTo(ALICE);
        assertThat(OffsetDateTime.parse(decision.path("decidedAt").asText())).isNotNull();

        JsonNode decided = h.payload(id, "CancellationDecided");
        assertThat(decided.path("slabPercent").asInt()).isEqualTo(90);
        assertThat(decided.path("refundPaise").asLong()).isEqualTo(45000);
        assertThat(decided.path("feePaise").asLong()).isEqualTo(5000);
        assertThat(decided.path("trigger").asText()).isEqualTo("CUSTOMER");
        // the field names Payment's BookingEventConsumer reads
        JsonNode requested = h.payload(id, "RefundRequested");
        assertThat(requested.path("bookingId").asText()).isEqualTo(id.toString());
        assertThat(requested.path("amountPaise").asLong()).isEqualTo(45000);
        assertThat(requested.path("slabPercent").asInt()).isEqualTo(90);
        assertThat(requested.path("feePaise").asLong()).isEqualTo(5000);
        assertThat(requested.path("trigger").asText()).isEqualTo("CUSTOMER");
        assertThat(requested.path("policyId").asText()).isEqualTo("11111111-1111-1111-1111-111111111111");
        assertThat(requested.has("reissue")).isFalse();
        assertThat(h.jdbc.queryForObject("SELECT body->'actor'->>'role' FROM outbox WHERE aggregate_id = ? "
                + "AND body->>'type' = 'CancellationDecided'", String.class, id.toString())).isEqualTo("customer");

        BookingStack.Reply tickets = BookingStack.call(h.app, "GET", "/v1/bookings/" + id + "/tickets",
                BookingStack.token(ALICE, "customer"), null, null);
        assertThat(tickets.body()).doesNotContain("v1.");

        var versions = h.versions(id);
        h.runner().runNow(id, CheckoutHarness.shortWait());

        assertThat(h.status(id)).isEqualTo("CANCELLED");
        assertThat(h.count(id, "BookingCancelled")).isEqualTo(1);
        assertThat(h.booking(id)).containsEntry("card_token", null).containsEntry("refund_status", "REQUESTED");
        var release = h.seat.releaseCalls().stream().filter(c -> c.path().endsWith(id.toString())).toList();
        assertThat(release).hasSize(1);
        assertThat(release.get(0).body().path("reason").asText()).isEqualTo("CANCELLED");
        versions.forEach((seat, version) ->
                assertThat(release.get(0).body().path("ownershipVersions").path(seat).asLong()).isEqualTo(version));
        assertThat(h.seat.rows(id)).isEmpty();

        h.deliver(Events.refundSettled(id, h.paymentId(id), 45000));
        assertThat(h.status(id)).isEqualTo("CANCELLED");
        assertThat(h.booking(id)).containsEntry("refund_status", "SETTLED");
        assertThat(h.events(id)).doesNotContain("BookingRefunded", "BookingCompensating");
    }

    @Test
    void aQuoteThatChangedIsRefusedAndNothingHappens() throws Exception {
        UUID id = h.confirmed("hold-c-stale", "A1", "A2");
        h.showStartsIn(id, "47 hours");

        BookingStack.Reply reply = h.cancel(ALICE, id, key(), 45000);

        assertThat(reply.status()).isEqualTo(409);
        assertThat(json(reply).path("code").asText()).isEqualTo("QUOTE_CHANGED");
        assertUntouched(id);
        assertThat(json(h.cancel(ALICE, id, key(), 37501)).path("code").asText()).isEqualTo("QUOTE_CHANGED");
        assertThat(h.cancel(ALICE, id, key(), 37500).status()).isEqualTo(202);
    }

    @Test
    void theBookingsOwnPolicySnapshotIsUsed() throws Exception {
        UUID id = h.confirmed("hold-c-snapshot", "A1", "A2");
        h.jdbc.update("UPDATE booking SET refund_policy_snapshot = "
                + "'[{\"minSeconds\":3600,\"inclusive\":true,\"percent\":60}]'::jsonb WHERE booking_id = ?", id);

        assertThat(json(h.quote(ALICE, id)).path("refundPaise").asLong()).isEqualTo(30000);
        assertThat(h.cancel(ALICE, id, key(), 30000).status()).isEqualTo(202);
        assertThat(h.payload(id, "RefundRequested").path("slabPercent").asInt()).isEqualTo(60);
    }

    @Test
    void tooLateStartedOrNothingToRefundIsNotCancellable() throws Exception {
        UUID id = h.confirmed("hold-c-late", "A1", "A2");
        for (String beforeShow : new String[] {"3 hours 59 minutes", "0 seconds", "-1 hour"}) {
            h.showStartsIn(id, beforeShow);
            JsonNode quote = json(h.quote(ALICE, id));
            assertThat(quote.path("cancellable").asBoolean()).as(beforeShow).isFalse();
            assertThat(quote.path("reason").asText()).isEqualTo("TOO_LATE");
            BookingStack.Reply reply = h.cancel(ALICE, id, key(), 0);
            assertThat(reply.status()).isEqualTo(409);
            assertThat(json(reply).path("code").asText()).isEqualTo("NOT_CANCELLABLE");
        }
        // a share that rounds down to zero: refused, so nothing ever waits for a refund Payment would not make
        h.showStartsIn(id, "24 hours");
        h.jdbc.update("UPDATE booking SET amount_paise = 1 WHERE booking_id = ?", id);
        assertThat(json(h.quote(ALICE, id)).path("reason").asText()).isEqualTo("NOTHING_TO_REFUND");
        assertThat(json(h.cancel(ALICE, id, key(), 0)).path("code").asText()).isEqualTo("NOT_CANCELLABLE");
        assertUntouched(id);
    }

    /** The decision's time is the database clock; one transaction, so each boundary is exact. */
    @Test
    void theBoundariesHoldAgainstTheDatabaseClock() throws Exception {
        UUID id = h.confirmed("hold-c-bounds", "A1", "A2");
        CancelService service = h.app.getBean(CancelService.class);
        Sweeps.atOneInstant(h, () -> {
            for (String[] c : new String[][] {{"48 hours 0.001 seconds", "90"}, {"48 hours", "75"},
                    {"12 hours", "75"}, {"11 hours 59 minutes 59.999 seconds", "50"}, {"4 hours", "50"},
                    {"3 hours 59 minutes 59.999 seconds", "0"}}) {
                h.showStartsIn(id, c[0]);
                assertThat(service.quote(ALICE, id).percent()).as(c[0]).isEqualTo(Integer.parseInt(c[1]));
            }
        });
    }

    @Test
    void theSameKeyReplaysTheDecisionAndAnotherKeyIsRefused() throws Exception {
        UUID id = h.confirmed("hold-c-replay", "A1", "A2");
        String key = key();
        assertThat(h.cancel(ALICE, id, key, 45000).status()).isEqualTo(202);
        h.showStartsIn(id, "1 hour"); // a replay is the recorded decision, not a new quote

        BookingStack.Reply pending = h.cancel(ALICE, id, key, 45000);
        assertThat(pending.status()).as(pending.body()).isEqualTo(202);
        assertThat(json(pending).path("refund").path("amountPaise").asLong()).isEqualTo(45000);
        assertThat(json(h.cancel(ALICE, id, key(), 45000)).path("code").asText()).isEqualTo("NOT_CANCELLABLE");
        h.runner().runNow(id, CheckoutHarness.shortWait());
        BookingStack.Reply cancelled = h.cancel(ALICE, id, key, 45000);
        assertThat(json(cancelled).path("status").asText()).isEqualTo("CANCELLED");
        assertThat(h.cancel(ALICE, id, key(), 45000).status()).isEqualTo(409);

        assertThat(h.count(id, "CancellationDecided")).isEqualTo(1);
        assertThat(h.count(id, "RefundRequested")).isEqualTo(1);
        assertThat(h.count(id, "BookingCancelled")).isEqualTo(1);
    }

    @Test
    void onlyTheOwnerOfAConfirmedBookingAndOnlyAWellFormedRequest() throws Exception {
        UUID id = h.confirmed("hold-c-owner", "A1", "A2");
        assertThat(h.quote("user-mallory", id).status()).isEqualTo(404);
        assertThat(h.cancel("user-mallory", id, key(), 45000).status()).isEqualTo(404);
        assertThat(h.quote(ALICE, UUID.randomUUID()).status()).isEqualTo(404);
        String path = "/v1/bookings/" + id + "/cancel";
        String token = BookingStack.token(ALICE, "customer");
        String good = "{\"expectedRefundPaise\":45000}";
        assertThat(BookingStack.call(h.app, "POST", path, null, key(), good).status()).isEqualTo(401);
        assertThat(BookingStack.call(h.app, "POST", path, BookingStack.token(ALICE, "support"), key(), good).status())
                .isEqualTo(403);
        assertThat(BookingStack.call(h.app, "POST", path, token, null, good).body())
                .contains("IDEMPOTENCY_KEY_REQUIRED");
        assertThat(BookingStack.call(h.app, "POST", path, token, "not a key!", good).body())
                .contains("INVALID_IDEMPOTENCY_KEY");
        for (String body : new String[] {"{}", "{\"expectedRefundPaise\":-1}", "{\"expectedRefundPaise\":\"45000\"}",
                "{\"expectedRefundPaise\":45000.5}", "{\"expectedRefundPaise\":45000,\"refundPaise\":50000}"}) {
            assertThat(BookingStack.call(h.app, "POST", path, token, key(), body).status()).as(body).isEqualTo(400);
        }
        assertUntouched(id);

        UUID waiting = h.awaitingPayment("hold-c-unpaid", "B1", "B2");
        assertThat(json(h.quote(ALICE, waiting)).path("code").asText()).isEqualTo("NOT_CANCELLABLE");
        BookingStack.Reply reply = h.cancel(ALICE, waiting, key(), 0);
        assertThat(reply.status()).isEqualTo(409);
        assertThat(json(reply).path("code").asText()).isEqualTo("NOT_CANCELLABLE");
        assertThat(h.status(waiting)).isEqualTo("AWAITING_PAYMENT");
    }
}
