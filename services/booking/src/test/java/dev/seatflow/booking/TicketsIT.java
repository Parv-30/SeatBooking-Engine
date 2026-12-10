package dev.seatflow.booking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.seatflow.booking.store.Booking;
import dev.seatflow.booking.store.BookingStore;
import dev.seatflow.booking.testsupport.BookingStack;
import dev.seatflow.booking.testsupport.BookingStack.Reply;
import dev.seatflow.booking.ticket.TicketIssuer;
import dev.seatflow.booking.ticket.TicketSigner;
import dev.seatflow.booking.ticket.TicketStore;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Ticket issue, the owner's read and voiding against a real Postgres and the real HTTP stack. */
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class TicketsIT {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SNAPSHOT = "[{\"minSeconds\":172800,\"inclusive\":false,\"percent\":90}]";

    @Container
    static final PostgreSQLContainer POSTGRES = BookingStack.postgres();

    private static ConfigurableApplicationContext app;
    private static JdbcTemplate jdbc;
    private static TransactionTemplate tx;
    private static BookingStore bookings;
    private static TicketIssuer issuer;
    private static TicketStore tickets;

    @BeforeAll
    static void start() {
        app = BookingStack.start(POSTGRES);
        jdbc = app.getBean(JdbcTemplate.class);
        tx = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
        bookings = app.getBean(BookingStore.class);
        issuer = app.getBean(TicketIssuer.class);
        tickets = app.getBean(TicketStore.class);
    }

    @AfterAll
    static void stop() {
        app.close();
    }

    private static UUID booking(String user, String status, String... seats) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO booking (booking_id, user_id, show_id, show_version, show_starts_at, venue_tz, "
                + "amount_paise, currency, hold_id, fencing_generation, fencing_counter, status, reserve_deadline, "
                + "refund_policy_snapshot, idempotency_key, request_hash, correlation_id, trace_id, payment_settled_at, cancellation) "
                + "VALUES (?, ?, ?, 1, now() + interval '3 days', 'Asia/Kolkata', 50000, 'INR', 'hold-1', 1, 7, "
                + "?, now() + interval '10 minutes', ?::jsonb, ?, repeat('a', 64), 'corr', 'trace', "
                + "CASE WHEN ? IN ('CONFIRMED', 'CONFIRMING_SEATS') THEN now() END, "
                + "CASE WHEN ? IN ('CANCELLATION_PENDING', 'CANCELLED') THEN '{\"slab\":90}'::jsonb END)",
                id, user, "show-" + id, status, SNAPSHOT, UUID.randomUUID().toString(), status, status);
        for (String seat : seats) {
            jdbc.update("INSERT INTO booking_seat (booking_id, seat_id, price_paise, tier) VALUES (?, ?, 1000, 'GOLD')",
                    id, seat);
        }
        return id;
    }

    private static List<UUID> issue(UUID bookingId) {
        return tx.execute(s -> issuer.issue(bookings.lock(bookingId).orElseThrow()));
    }

    private static int voidAll(UUID bookingId) {
        Integer changed = tx.execute(s -> tickets.voidAll(bookingId));
        return changed == null ? -1 : changed;
    }

    private static Reply get(UUID bookingId, String token) throws Exception {
        return BookingStack.call(app, "GET", "/v1/bookings/" + bookingId + "/tickets", token, null, null);
    }

    @Test
    void issuesOneUnusedTicketPerSeatAndIsIdempotent() {
        UUID id = booking("u1", "CONFIRMED", "A1", "A2", "A3");
        List<UUID> issued = issue(id);
        assertThat(issued).hasSize(3).doesNotHaveDuplicates();
        assertThat(jdbc.queryForList("SELECT status FROM ticket WHERE booking_id = ?", String.class, id))
                .containsExactly("UNUSED", "UNUSED", "UNUSED");
        assertThat(jdbc.queryForList("SELECT seat_id FROM ticket WHERE booking_id = ? ORDER BY seat_id", String.class, id))
                .containsExactly("A1", "A2", "A3");
        // a retried confirm issues the same tickets again, not new ones
        assertThat(issue(id)).containsExactlyInAnyOrderElementsOf(issued);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket WHERE booking_id = ?", Integer.class, id))
                .isEqualTo(3);
    }

    @Test
    void issueJoinsTheCallersTransactionAndRefusesToRunWithoutOne() {
        UUID id = booking("u1", "CONFIRMED", "A1");
        Booking booking = tx.execute(s -> bookings.lock(id).orElseThrow());
        assertThatThrownBy(() -> issuer.issue(booking)).isInstanceOf(IllegalTransactionStateException.class);
        // and a rollback of the confirming transaction takes the tickets with it
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
            issuer.issue(booking);
            throw new IllegalStateException("confirm failed");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket WHERE booking_id = ?", Integer.class, id)).isZero();
    }

    @Test
    void theOwnerReadsSignedTokensThatVerifyAndNobodyElseCan() throws Exception {
        UUID id = booking("u1", "CONFIRMED", "B1", "B2");
        List<UUID> issued = issue(id);
        Reply reply = get(id, BookingStack.token("u1", "customer"));
        assertThat(reply.status()).isEqualTo(200);
        JsonNode body = JSON.readTree(reply.body());
        assertThat(body).hasSize(2);
        TicketSigner signer = app.getBean(TicketSigner.class);
        HashSet<UUID> seen = new HashSet<>();
        for (JsonNode ticket : body) {
            UUID ticketId = UUID.fromString(ticket.get("ticketId").asText());
            assertThat(signer.verify(ticket.get("token").asText())).contains(ticketId);
            assertThat(ticket.get("seatId").asText()).isIn("B1", "B2");
            seen.add(ticketId);
        }
        assertThat(seen).containsExactlyInAnyOrderElementsOf(issued);

        Reply other = get(id, BookingStack.token("u2", "customer"));
        Reply unknown = get(UUID.randomUUID(), BookingStack.token("u1", "customer"));
        assertThat(other.status()).isEqualTo(404);
        assertThat(unknown.status()).isEqualTo(404);
        assertThat(other.body()).isEqualTo(unknown.body());
        assertThat(get(id, null).status()).isEqualTo(401);
        assertThat(get(id, BookingStack.token("u1")).status()).isEqualTo(403);
    }

    @Test
    void aBookingThatIsNotConfirmedHasNoTickets() throws Exception {
        for (String status : List.of("PENDING", "AWAITING_PAYMENT", "CONFIRMING_SEATS", "CANCELLATION_PENDING",
                "CANCELLED", "REFUNDED", "EXPIRED")) {
            UUID id = booking("u1", status, "C1");
            Reply reply = get(id, BookingStack.token("u1", "customer"));
            assertThat(reply.status()).as(status).isEqualTo(409);
            assertThat(reply.body()).contains("BOOKING_NOT_CONFIRMED");
        }
    }

    @Test
    void voidAllVoidsEveryTicketAndTheOwnerThenSeesNone() throws Exception {
        UUID id = booking("u1", "CONFIRMED", "D1", "D2");
        issue(id);
        UUID other = booking("u1", "CONFIRMED", "D1");
        issue(other);
        assertThatThrownBy(() -> tickets.voidAll(id)).isInstanceOf(IllegalTransactionStateException.class);
        assertThat(voidAll(id)).isEqualTo(2);
        assertThat(jdbc.queryForList("SELECT status FROM ticket WHERE booking_id = ?", String.class, id))
                .containsExactly("VOID", "VOID");
        assertThat(voidAll(id)).isZero();
        // another booking's tickets are untouched
        assertThat(jdbc.queryForList("SELECT status FROM ticket WHERE booking_id = ?", String.class, other))
                .containsExactly("UNUSED");
        // a confirmed booking whose tickets are void shows no token
        Reply reply = get(id, BookingStack.token("u1", "customer"));
        assertThat(reply.status()).isEqualTo(200);
        assertThat(JSON.readTree(reply.body())).isEmpty();
    }

    @Test
    void theServiceStopsAtStartupWithAClearMessageWhenTheKeyRingIsMissingOrBroken() {
        for (String bad : List.of("", "bm90IGpzb24=")) {
            assertThatThrownBy(() -> BookingStack.start(POSTGRES, "--TICKET_KEYS_JSON_B64=" + bad).close())
                    .hasStackTraceContaining("TICKET_KEYS_JSON_B64 is");
        }
    }

    @Test
    void theTokenNeverReachesAnOutboxRowOrTheLog(CapturedOutput output) throws Exception {
        UUID id = booking("u1", "CONFIRMED", "E1");
        issue(id);
        Reply reply = get(id, BookingStack.token("u1", "customer"));
        String token = JSON.readTree(reply.body()).get(0).get("token").asText();
        assertThat(token).startsWith("v1.");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE outbox::text LIKE ? OR outbox::text LIKE ?",
                Integer.class, "%" + token + "%", "%" + token.split("\\.")[3] + "%")).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket WHERE ticket_id::text = ? ", Integer.class,
                token.split("\\.")[1])).isEqualTo(1);
        assertThat(output.getAll()).doesNotContain(token).doesNotContain(token.split("\\.")[3]);
        // and the table has no column that could keep it
        assertThat(jdbc.queryForList("SELECT column_name FROM information_schema.columns WHERE table_schema = 'booking' "
                + "AND table_name = 'ticket'", String.class)).containsExactlyInAnyOrder("ticket_id", "booking_id",
                        "show_id", "seat_id", "status");
    }
}
