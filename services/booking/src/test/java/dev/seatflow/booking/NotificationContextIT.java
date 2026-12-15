package dev.seatflow.booking;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.seatflow.booking.testsupport.BookingStack;
import dev.seatflow.booking.testsupport.BookingStack.Reply;
import dev.seatflow.booking.testsupport.CheckoutHarness;
import dev.seatflow.booking.testsupport.Events;
import dev.seatflow.booking.ticket.TicketSigner;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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

/** The notification context through the real HTTP stack: who may read it and what it holds in each state. */
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class NotificationContextIT {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Container
    static final PostgreSQLContainer POSTGRES = BookingStack.postgres();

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
        h.jdbc.update("DELETE FROM cancelled_show");
        h.voidAllTickets();
    }

    private static String serviceToken(String azp) {
        return BookingStack.token("service-account-" + azp, Map.of("azp", azp), "service");
    }

    private static Reply context(UUID id, String token) throws Exception {
        return BookingStack.call(h.app, "GET", "/internal/v1/bookings/" + id + "/notification-context", token, null,
                null);
    }

    private static JsonNode read(UUID id) throws Exception {
        Reply reply = context(id, serviceToken("seatflow-notification"));
        assertThat(reply.status()).as(reply.body()).isEqualTo(200);
        return JSON.readTree(reply.body());
    }

    @Test
    void onlyTheNotificationServiceMayReadIt() throws Exception {
        UUID id = h.awaitingPayment("hold-ctx-auth", "A1");
        for (String azp : List.of("seatflow-booking", "seatflow-payment", "seatflow-svc")) {
            Reply reply = context(id, serviceToken(azp));
            assertThat(reply.status()).as(azp).isEqualTo(403);
            assertThat(reply.body()).doesNotContain("alice");
        }
        assertThat(context(id, BookingStack.token("service-account-x", "service")).status()).as("no azp").isEqualTo(403);
        // the right client id without the service role (a user token of that client) is refused too
        assertThat(context(id, BookingStack.token(CheckoutHarness.USER, Map.of("azp", "seatflow-notification"),
                "customer")).status()).isEqualTo(403);
        assertThat(context(id, BookingStack.token(CheckoutHarness.USER, "customer")).status()).as("the owner").isEqualTo(403);
        assertThat(context(id, null).status()).isEqualTo(401);
        assertThat(context(UUID.randomUUID(), serviceToken("seatflow-notification")).status()).isEqualTo(404);
    }

    @Test
    void aConfirmedBookingHasItsContactSeatsAndOneSignedTokenPerSeat(CapturedOutput output) throws Exception {
        UUID id = h.confirmed("hold-ctx-confirmed", "A1", "B1");
        JsonNode context = read(id);
        assertThat(context.path("bookingId").asText()).isEqualTo(id.toString());
        assertThat(context.path("status").asText()).isEqualTo("CONFIRMED");
        assertThat(context.path("contactName").asText()).isEqualTo("Alice Example");
        assertThat(context.path("contactEmail").asText()).isEqualTo("alice@example.test");
        assertThat(context.path("showId").asText()).isEqualTo("show-1");
        assertThat(context.path("showStartsAt").asText()).matches("\\d{4}-\\d\\d-\\d\\dT.*Z");
        assertThat(context.path("venueTz").asText()).isEqualTo("Asia/Kolkata");
        assertThat(context.path("movieTitle").asText()).isEqualTo("The Long Night");
        assertThat(context.path("venueName").asText()).isEqualTo("Orion Cinemas");
        assertThat(context.path("screenName").asText()).isEqualTo("Screen 2");
        assertThat(context.path("amountPaise").asLong()).isEqualTo(40000);
        assertThat(context.path("refundPaise").isNull()).isTrue();
        assertThat(context.path("feePaise").isNull()).isTrue();
        assertThat(context.path("seats")).hasSize(2);
        assertThat(context.path("seats").get(0).path("seatId").asText()).isEqualTo("A1");
        assertThat(context.path("seats").get(0).path("tier").asText()).isEqualTo("GOLD");
        assertThat(context.path("tickets")).hasSize(2);
        TicketSigner signer = h.app.getBean(TicketSigner.class);
        for (JsonNode ticket : context.path("tickets")) {
            assertThat(signer.verify(ticket.path("token").asText()))
                    .contains(UUID.fromString(ticket.path("ticketId").asText()));
            assertThat(ticket.path("seatId").asText()).isIn("A1", "B1");
            assertThat(output.getAll()).doesNotContain(ticket.path("token").asText());
        }
        assertThat(output.getAll()).doesNotContain("alice@example.test").doesNotContain("Alice Example");
    }

    @Test
    void theContextAndTheOwnersViewSayThatTheShowWasCancelled() throws Exception {
        UUID id = h.confirmed("hold-ctx-off", "A1");
        String owner = BookingStack.token(CheckoutHarness.USER, "customer");
        assertThat(read(id).path("showCancelled").asBoolean(true)).isFalse();

        h.deliver(Events.showCancelled(UUID.randomUUID(), "show-1"));

        assertThat(read(id).path("showCancelled").asBoolean()).isTrue();
        Reply view = BookingStack.call(h.app, "GET", "/v1/bookings/" + id, owner, null, null);
        assertThat(view.status()).as(view.body()).isEqualTo(200);
        assertThat(JSON.readTree(view.body()).path("showCancelled").asBoolean()).isTrue();
        Reply list = BookingStack.call(h.app, "GET", "/v1/bookings", owner, null, null);
        assertThat(list.body()).contains("\"showCancelled\":true");
    }

    @Test
    void noTicketsBeforeConfirmationAndNoneAfterACancel() throws Exception {
        UUID id = h.awaitingPayment("hold-ctx-unpaid", "A2");
        assertThat(read(id).path("tickets")).isEmpty();

        h.voidAllTickets();
        UUID confirmed = h.confirmed("hold-ctx-cancel", "A1");
        assertThat(read(confirmed).path("tickets")).hasSize(1);
        assertThat(h.cancel(CheckoutHarness.USER, confirmed, UUID.randomUUID().toString(), 22500).status())
                .isEqualTo(202);
        JsonNode after = read(confirmed);
        assertThat(after.path("status").asText()).isIn("CANCELLATION_PENDING", "CANCELLED");
        assertThat(after.path("tickets")).isEmpty();
        assertThat(after.path("refundPaise").asLong()).isEqualTo(22500);
        assertThat(after.path("feePaise").asLong()).isEqualTo(2500);
    }
}
