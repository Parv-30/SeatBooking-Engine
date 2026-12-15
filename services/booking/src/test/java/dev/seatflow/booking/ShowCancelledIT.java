package dev.seatflow.booking;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.seatflow.booking.testsupport.BookingStack;
import dev.seatflow.booking.testsupport.CheckoutHarness;
import dev.seatflow.booking.testsupport.Events;
import dev.seatflow.booking.testsupport.Sweeps;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * A cancelled show: every live booking goes down an existing path with 100% back. A1 + A2 = 50000 paise. Every test
 * delivers Catalog's {@code ShowCancelled} to the real consumer and then runs the real deadline sweep.
 */
@Testcontainers
class ShowCancelledIT {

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

    /** The tests share one show: it is on sale again, and earlier bookings stay out of the way. */
    @BeforeEach
    void theShowIsOn() {
        h.jdbc.update("DELETE FROM cancelled_show");
        h.jdbc.update("DELETE FROM sweep_state");
        h.jdbc.update("UPDATE saga_state SET status = 'DONE'");
        h.jdbc.update("UPDATE booking SET show_id = 'earlier' WHERE show_id = 'show-1'");
        h.voidAllTickets();
    }

    private static UUID cancelShow() {
        UUID eventId = UUID.randomUUID();
        h.deliver(Events.showCancelled(eventId, "show-1"));
        return eventId;
    }

    private static int tick() {
        return h.deadlines().tick();
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private static String code(BookingStack.Reply reply) throws Exception {
        return JSON.readTree(reply.body()).path("code").asText();
    }

    private static List<String> ticketStatuses(UUID id) {
        return h.jdbc.queryForList("SELECT status FROM ticket WHERE booking_id = ?", String.class, id);
    }

    private static String envelope(UUID id, String type, String path) {
        return h.jdbc.queryForObject("SELECT body" + path + " FROM outbox WHERE aggregate_id = ? "
                + "AND body->>'type' = ?", String.class, id.toString(), type);
    }

    private static void assertRefundedInFull(UUID id) throws Exception {
        assertThat(h.status(id)).isEqualTo("CANCELLATION_PENDING");
        assertThat(ticketStatuses(id)).isNotEmpty().containsOnly("VOID");
        assertThat(h.booking(id)).containsEntry("refund_status", "REQUESTED").containsEntry("card_token", null);
        JsonNode decision = JSON.readTree(h.booking(id).get("cancellation").toString());
        assertThat(decision.path("trigger").asText()).isEqualTo("SHOW_CANCELLED");
        assertThat(decision.path("slabPercent").asInt()).isEqualTo(100);
        assertThat(decision.path("refundPaise").asLong()).isEqualTo(h.amount(id));
        assertThat(decision.path("feePaise").asLong()).isZero();
        JsonNode requested = h.payload(id, "RefundRequested");
        assertThat(requested.path("amountPaise").asLong()).isEqualTo(h.amount(id));
        assertThat(requested.path("slabPercent").asInt()).isEqualTo(100);
        assertThat(requested.path("feePaise").asLong()).isZero();
        assertThat(requested.path("trigger").asText()).isEqualTo("SHOW_CANCELLED");
        assertThat(h.count(id, "CancellationDecided")).isEqualTo(1);
    }

    @Test
    void aConfirmedBookingIsRefundedInFullEvenWhenTheCustomerCouldNoLongerCancel() throws Exception {
        UUID id = h.confirmed("hold-s-confirmed", "A1", "A2");
        h.showStartsIn(id, "1 hour");
        assertThat(code(h.cancel(ALICE, id, key(), 0))).isEqualTo("NOT_CANCELLABLE");

        UUID event = cancelShow();
        tick();

        assertRefundedInFull(id);
        JsonNode decision = JSON.readTree(h.booking(id).get("cancellation").toString());
        assertThat(decision.path("policyId").asText()).isEqualTo("11111111-1111-1111-1111-111111111111");
        assertThat(decision.path("actorId").asText()).isEqualTo("booking");
        for (String type : new String[] {"CancellationDecided", "RefundRequested"}) {
            assertThat(envelope(id, type, "->'actor'->>'role'")).isEqualTo("system");
            assertThat(envelope(id, type, "->>'causationId'")).isEqualTo(event.toString());
        }
        assertThat(h.saga(id)).containsEntry("saga", "CANCEL").containsEntry("step", "RELEASE_SEATS")
                .containsEntry("status", "ACTIVE").containsEntry("release_reason", "CANCELLED");

        h.runner().runNow(id, CheckoutHarness.shortWait());

        assertThat(h.status(id)).isEqualTo("CANCELLED");
        var release = h.seat.releaseCalls().stream().filter(c -> c.path().endsWith(id.toString())).toList();
        assertThat(release).hasSize(1);
        assertThat(release.get(0).body().path("reason").asText()).isEqualTo("CANCELLED");
        assertThat(h.seat.rows(id)).isEmpty();
        h.deliver(Events.refundSettled(id, h.paymentId(id), 50000));
        assertThat(h.booking(id)).containsEntry("refund_status", "SETTLED");
        tick();
        assertThat(h.count(id, "RefundRequested")).isEqualTo(1);
    }

    @Test
    void anUnpaidBookingExpires() throws Exception {
        UUID id = h.awaitingPayment("hold-s-unpaid", "A1", "A2");

        cancelShow();
        tick();

        assertThat(h.status(id)).isEqualTo("EXPIRED");
        assertThat(h.booking(id)).containsEntry("status_reason", "SHOW_CANCELLED");
        assertThat(h.payload(id, "BookingExpired").path("reason").asText()).isEqualTo("SHOW_CANCELLED");
        assertThat(h.events(id)).doesNotContain("RefundRequested", "BookingCompensating");
        h.runner().runNow(id, CheckoutHarness.shortWait());
        assertThat(h.seat.rows(id)).isEmpty();
    }

    /** Pay was accepted but Payment has not been asked yet: after the cancel it never is. */
    @Test
    void aPaymentNotYetStartedIsNeverStarted() throws Exception {
        UUID id = h.awaitingPayment("hold-s-unstarted", "A1", "A2");
        assertThat(h.pay(ALICE, id, "tok_0123456789abcdef").status()).isEqualTo(202);

        cancelShow();
        tick();
        h.runner().runNow(id, CheckoutHarness.shortWait());

        assertThat(h.status(id)).isEqualTo("COMPENSATING");
        assertThat(h.booking(id)).containsEntry("card_token", null);
        assertThat(h.payment.creates(id)).isEmpty();
    }

    @Test
    void aPaymentInFlightIsCompensatedAndItsLateSettlementChangesNothingElse() throws Exception {
        UUID id = h.paying("hold-s-paid", "A1", "A2");

        cancelShow();
        tick();

        assertThat(h.status(id)).isEqualTo("COMPENSATING");
        assertThat(h.booking(id)).containsEntry("status_reason", "SHOW_CANCELLED");
        assertThat(h.payload(id, "BookingCompensating").path("reason").asText()).isEqualTo("SHOW_CANCELLED");
        assertThat(h.payload(id, "BookingCompensating").path("amountPaise").asLong()).isEqualTo(50000);
        assertThat(h.saga(id)).containsEntry("step", "RELEASE_SEATS").containsEntry("release_reason", "SHOW_CANCELLED");
        h.runner().runNow(id, CheckoutHarness.shortWait());
        assertThat(h.seat.rows(id)).isEmpty();

        h.deliver(Events.settled(id, h.paymentId(id), 50000, false));
        assertThat(h.status(id)).isEqualTo("COMPENSATING");
        assertThat(h.booking(id).get("payment_settled_at")).isNotNull();
        assertThat(h.count(id, "BookingCompensating")).isEqualTo(1);
        assertThat(h.tickets(id)).isZero();
        h.deliver(Events.refundSettled(id, h.paymentId(id), 50000));
        assertThat(h.status(id)).isEqualTo("REFUNDED");
    }

    @Test
    void anUnknownPaymentIsCompensatedAndItsFlagResolved() throws Exception {
        UUID id = h.paying("hold-s-unknown", "A1", "A2");
        h.deliver(Events.outcomeUnknown(id, h.paymentId(id)));
        assertThat(h.status(id)).isEqualTo("PAYMENT_UNKNOWN");

        cancelShow();
        tick();

        assertThat(h.status(id)).isEqualTo("COMPENSATING");
        assertThat(h.payload(id, "BookingCompensating").path("reason").asText()).isEqualTo("SHOW_CANCELLED");
        assertThat(h.payload(id, "PaymentResolved").path("resolution").asText()).isEqualTo("ABANDONED");
    }

    @Test
    void aConfirmInFlightFinishesAndIsThenRefunded() throws Exception {
        UUID id = h.confirming("hold-s-confirming", "A1", "A2");

        cancelShow();
        tick();
        assertThat(h.status(id)).isEqualTo("CONFIRMING_SEATS");

        h.runner().runNow(id, CheckoutHarness.shortWait());
        assertThat(h.status(id)).isEqualTo("CONFIRMED");
        tick();

        assertRefundedInFull(id);
    }

    /** The cancel overtakes the reserve; Seat had already taken the seats. */
    @Test
    void aBookingStillReservingIsTakenOnceItReachesPayment() throws Exception {
        UUID id = h.create("hold-s-reserving", "A1", "A2");

        cancelShow();
        tick();
        assertThat(h.status(id)).isEqualTo("PENDING");

        h.runner().runNow(id, CheckoutHarness.shortWait());
        assertThat(h.status(id)).isEqualTo("AWAITING_PAYMENT");
        tick();
        assertThat(h.status(id)).isEqualTo("EXPIRED");
        assertThat(h.booking(id)).containsEntry("status_reason", "SHOW_CANCELLED");
    }

    @Test
    void theCustomersOwnCancelAndOtherShowsAreLeftAlone() throws Exception {
        UUID own = h.confirmed("hold-s-own", "A1", "A2");
        String key = key();
        assertThat(h.cancel(ALICE, own, key, 45000).status()).isEqualTo(202);
        UUID other = h.confirmed("hold-s-other", "B1", "B2");
        h.jdbc.update("UPDATE booking SET show_id = 'show-2' WHERE booking_id = ?", other);

        cancelShow();
        tick();

        assertThat(h.status(own)).isEqualTo("CANCELLATION_PENDING");
        assertThat(h.payload(own, "RefundRequested").path("amountPaise").asLong()).isEqualTo(45000);
        assertThat(h.status(other)).isEqualTo("CONFIRMED");
        assertThat(ticketStatuses(other)).containsOnly("UNUSED");
        // the recorded decision still replays; nothing new can be asked for
        assertThat(h.cancel(ALICE, own, key, 45000).status()).isEqualTo(202);
        assertThat(code(h.cancel(ALICE, own, key(), 45000))).isEqualTo("SHOW_CANCELLED");
    }

    @Test
    void duplicatesAndTwoReplicasMakeOneRefund() throws Exception {
        UUID first = h.confirmed("hold-s-dup-1", "A1", "A2");
        UUID second = h.confirmed("hold-s-dup-2", "B1", "B2");
        UUID event = cancelShow();
        h.deliver(Events.showCancelled(event, "show-1"));
        Object cancelledAt = h.jdbc.queryForObject("SELECT cancelled_at FROM cancelled_show", Object.class);
        cancelShow(); // the admin's repeat: another event id

        Sweeps.together(List.<Callable<Object>>of(ShowCancelledIT::tick, ShowCancelledIT::tick));
        tick();
        cancelShow();
        tick();

        assertRefundedInFull(first);
        assertRefundedInFull(second);
        assertThat(h.count(first, "RefundRequested")).isEqualTo(1);
        assertThat(h.jdbc.queryForObject("SELECT cancelled_at FROM cancelled_show", Object.class))
                .isEqualTo(cancelledAt);
        assertThat(h.jdbc.queryForObject("SELECT event_id FROM cancelled_show", UUID.class)).isEqualTo(event);
    }

    /** A process that dies before the commit leaves nothing half done; the next tick finds the booking again. */
    @Test
    void aSweepLostBeforeItsCommitIsDoneAgain() throws Exception {
        UUID id = h.confirmed("hold-s-crash", "A1", "A2");
        cancelShow();

        Sweeps.atOneInstant(h, () -> {
            tick();
            assertThat(h.status(id)).isEqualTo("CANCELLATION_PENDING");
        });
        assertThat(h.status(id)).isEqualTo("CONFIRMED");
        assertThat(ticketStatuses(id)).containsOnly("UNUSED");
        assertThat(h.events(id)).doesNotContain("CancellationDecided", "RefundRequested");

        tick();
        assertRefundedInFull(id);
    }

    @Test
    void aLostRefundRequestIsWrittenAgainWithTheFullAmount() throws Exception {
        UUID id = h.confirmed("hold-s-lost", "A1", "A2");
        cancelShow();
        tick();
        h.runner().runNow(id, CheckoutHarness.shortWait());
        assertThat(h.status(id)).isEqualTo("CANCELLED");
        h.jdbc.update("UPDATE booking SET updated_at = now() - interval '61 seconds' WHERE booking_id = ?", id);
        h.payment.report(id, "SETTLED", 50000); // Payment has the money and no refund of it

        h.refunds().tick();

        assertThat(h.jdbc.queryForList("SELECT body->'payload'->>'trigger' || ' ' || (body->'payload'->>'amountPaise') "
                + "|| ' ' || (body->'payload'->>'slabPercent') || ' ' || coalesce(body->'payload'->>'reissue', 'first') "
                + "FROM outbox WHERE aggregate_id = ? AND body->>'type' = 'RefundRequested' ORDER BY id",
                String.class, id.toString()))
                .containsExactly("SHOW_CANCELLED 50000 100 first", "SHOW_CANCELLED 50000 100 true");
    }

    @Test
    void nothingNewCanBeAskedForACancelledShow() throws Exception {
        UUID waiting = h.awaitingPayment("hold-s-guard-1", "A1", "A2");
        UUID confirmed = h.confirmed("hold-s-guard-2", "B1", "B2");
        UUID paid = h.paying("hold-s-guard-3", "B3");

        cancelShow(); // the sweep has not run yet

        for (BookingStack.Reply reply : List.of(h.pay(ALICE, waiting, "tok_0123456789abcdef"), h.quote(ALICE, confirmed),
                h.cancel(ALICE, confirmed, key(), 22500), h.quote(ALICE, waiting))) {
            assertThat(reply.status()).as(reply.body()).isEqualTo(409);
            assertThat(code(reply)).isEqualTo("SHOW_CANCELLED");
        }
        assertThat(h.status(confirmed)).isEqualTo("CONFIRMED");
        assertThat(h.booking(waiting)).containsEntry("payment_requested_at", null);
        // a repeat of a pay already accepted is still just the booking as it is; a stranger learns nothing
        assertThat(h.pay(ALICE, paid, "tok_0123456789abcdef").status()).isEqualTo(202);
        assertThat(h.quote("user-mallory", confirmed).status()).isEqualTo(404);
    }
}
