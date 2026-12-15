package dev.seatflow.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * An admin cancels a show that is on sale: a paid booking is refunded in full (no fee) and its seats freed, an unpaid
 * one expires, nothing can be held any more, and the audit trail names the admin. The show is made through Catalog's
 * admin API under a fixed id that pricing-e2e.json prices for Booking; screen blr-orbit-1 has rows A and B Premium,
 * C and D Gold, E and F Silver.
 */
class CancelShowE2EIT {

    private static final String SHOW = "0e2e0ca5-0000-4000-8000-00000000c5ca";
    private static final Stack STACK = Stack.get();

    @BeforeAll
    static void createTheShow() {
        String admin = STACK.adminToken();
        String[] movie = new String[1];
        Stack.waitFor(Duration.ofSeconds(90), "Catalog to have films", () -> {
            Stack.Response films = STACK.http("GET", STACK.catalogUrl() + "/v1/movies?size=1", null, null);
            movie[0] = films.body().path("items").path(0).path("movieId").asText(null);
            return movie[0] != null;
        });
        Instant starts = Instant.now().plus(30, ChronoUnit.DAYS).truncatedTo(ChronoUnit.HOURS);
        Stack.Response created = STACK.http("POST", STACK.catalogUrl() + "/admin/v1/catalog/shows", admin,
                Map.of("movieId", movie[0], "screenId", "blr-orbit-1", "hot", false, "startsAt", starts.toString(),
                        "prices", Map.of("PREMIUM", 35_000, "GOLD", 25_000, "SILVER", 15_000)),
                Map.of("Idempotency-Key", SHOW));
        assertThat(created.status()).as("%s", created).isEqualTo(201);
        // Seat learns the show from Catalog's event
        String customer = STACK.customerToken("customer1");
        Stack.waitFor(Duration.ofSeconds(60), "Seat to know the show", () ->
                STACK.http("GET", STACK.seatUrl() + "/v1/shows/" + SHOW + "/seats", customer, null).status() == 200);
    }

    @Test
    void cancellingAShowRefundsEveryBuyerInFull() {
        String paying = STACK.customerToken("customer1");
        String unpaying = STACK.customerToken("customer2");
        String confirmed = STACK.confirmedBooking(paying, SHOW, List.of("A1", "A2"));
        // the ticket mail goes out first: cancelled before the send, it would be dropped on purpose
        STACK.awaitMails(confirmed, 1);
        String unpaid = STACK.book(unpaying, STACK.hold(unpaying, SHOW, List.of("A3")));
        STACK.await(unpaying, unpaid, "AWAITING_PAYMENT", Duration.ofSeconds(30));

        Stack.Response cancel = STACK.http("POST", STACK.catalogUrl() + "/admin/v1/catalog/shows/" + SHOW + "/cancel",
                STACK.adminToken(), Map.of("reasonCode", "VENUE_CANCELLED"),
                Map.of("Idempotency-Key", UUID.randomUUID().toString()));
        assertThat(cancel.status()).as("%s", cancel).isEqualTo(200);

        STACK.await(paying, confirmed, "CANCELLED", Duration.ofSeconds(60));
        Stack.waitFor(Duration.ofSeconds(90), () -> "the refund to settle: " + STACK.booking(paying, confirmed),
                () -> "SETTLED".equals(STACK.booking(paying, confirmed).body().path("refund").path("status").asText()));
        JsonNode view = STACK.booking(paying, confirmed).body();
        assertThat(view.path("refund").path("amountPaise").asLong()).isEqualTo(70_000);
        assertThat(view.path("refund").path("feePaise").asLong()).isZero();
        assertThat(view.path("showCancelled").asBoolean()).isTrue();
        assertThat(STACK.providerPayment(confirmed).path("amountRefundedMinor").asLong()).as("back to the card")
                .isEqualTo(70_000);
        // confirmation, cancellation, refund settled
        STACK.awaitMails(confirmed, 3);

        JsonNode expired = STACK.await(unpaying, unpaid, "EXPIRED", Duration.ofSeconds(60));
        assertThat(expired.path("statusReason").asText()).isEqualTo("SHOW_CANCELLED");

        assertThat(STACK.column("SELECT count(*) FROM seat.seat_booking WHERE show_id = ?", SHOW)).containsExactly("0");
        Stack.Response hold = STACK.holdResponse(paying, SHOW, List.of("A5"));
        assertThat(hold.status()).as("%s", hold).isEqualTo(409);
        assertThat(hold.text("code")).isEqualTo("SHOW_NOT_BOOKABLE");

        Stack.Response shows = STACK.http("GET", STACK.catalogUrl() + "/v1/shows/" + SHOW, null, null);
        assertThat(shows.body().path("cancelled").asBoolean()).isTrue();

        Stack.Response events = awaitAudit();
        assertThat(events.raw()).contains("CancellationDecided");
        boolean byAdmin = false;
        for (JsonNode item : events.body().path("items")) {
            byAdmin |= "ShowCancelled".equals(item.path("type").asText()) && "admin".equals(item.path("actor").path("role").asText());
        }
        assertThat(byAdmin).as("ShowCancelled by an admin in %s", events.raw()).isTrue();
    }

    private static Stack.Response awaitAudit() {
        String admin = STACK.customerToken("admin1");
        Stack.Response[] last = new Stack.Response[1];
        Stack.waitFor(Duration.ofSeconds(90), () -> "audit rows of the show, last: " + last[0], () -> {
            last[0] = STACK.http("GET", STACK.auditUrl() + "/admin/v1/audit/events?showId=" + SHOW + "&limit=200",
                    admin, null);
            return last[0].status() == 200 && last[0].raw().contains("ShowCancelled")
                    && last[0].raw().contains("CancellationDecided");
        });
        return last[0];
    }
}
