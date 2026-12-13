package dev.seatflow.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * What an admin sees afterwards: the booking timeline of the Audit service holds the whole flow, each chain in
 * sequence order, with no gap and without the customer's identity.
 */
class AuditTrailIT {

    private static final String SHOW = "e2e-audit";
    private static final Stack STACK = Stack.get();

    @BeforeAll
    static void seed() {
        STACK.seedShow(SHOW, 40);
    }

    @Test
    void timelineOfACheckout() {
        String customer = STACK.customerToken("customer1");
        String bookingId = STACK.confirmedBooking(customer, SHOW, List.of("A1", "B1"));

        Stack.Response timeline = awaitTimeline(bookingId, "BookingCreated", "SeatsReserved", "PaymentInitiated",
                "LedgerTransactionPosted", "PaymentSettled", "SeatsConfirmed", "BookingConfirmed");

        assertTrail(timeline, customer);
    }

    @Test
    void timelineOfACancellation() {
        String customer = STACK.customerToken("customer1");
        String bookingId = STACK.confirmedBooking(customer, SHOW, List.of("A5"));
        String url = STACK.bookingUrl() + "/v1/bookings/" + bookingId;
        Stack.Response cancel = STACK.http("POST", url + "/cancel", customer, Map.of("expectedRefundPaise", 22_500),
                Map.of("Idempotency-Key", UUID.randomUUID().toString()));
        assertThat(cancel.status()).as("%s", cancel).isEqualTo(202);
        STACK.await(customer, bookingId, "CANCELLED", Duration.ofSeconds(60));

        Stack.Response timeline = awaitTimeline(bookingId, "CancellationDecided", "SeatsReleased", "RefundSettled");

        assertThat(types(timeline)).containsAnyOf("BookingCancelled", "BookingRefunded");
        assertTrail(timeline, customer);
    }

    /** Polls the timeline as an admin until it holds every one of {@code expected}. */
    private static Stack.Response awaitTimeline(String bookingId, String... expected) {
        String admin = STACK.customerToken("admin1");
        Stack.Response[] last = new Stack.Response[1];
        Stack.waitFor(Duration.ofSeconds(90),
                () -> "the timeline of " + bookingId + " to hold " + List.of(expected) + ", it has "
                        + (last[0] == null ? "no answer" : types(last[0])),
                () -> {
                    last[0] = STACK.http("GET",
                            STACK.auditUrl() + "/admin/v1/audit/bookings/" + bookingId + "/timeline", admin, null);
                    assertThat(last[0].status()).as("%s", last[0]).isEqualTo(200);
                    return types(last[0]).containsAll(List.of(expected));
                });
        return last[0];
    }

    private static Set<String> types(Stack.Response timeline) {
        Set<String> types = new HashSet<>();
        timeline.body().path("items").forEach(item -> types.add(item.path("type").asText()));
        return types;
    }

    private static void assertTrail(Stack.Response timeline, String customerToken) {
        Map<String, List<JsonNode>> chains = new LinkedHashMap<>();
        for (JsonNode item : timeline.body().path("items")) {
            assertThat(item.path("kind").asText()).as("%s", item).isEqualTo("EVENT");
            assertThat(item.path("traceId").asText()).as("%s", item).matches("[0-9a-f]{32}");
            chains.computeIfAbsent(item.path("producer").asText() + "/" + item.path("aggregateId").asText(),
                    k -> new ArrayList<>()).add(item);
        }
        chains.forEach((chain, items) -> {
            items.sort(Comparator.comparingLong(i -> i.path("chainIndex").asLong()));
            assertThat(items.stream().map(i -> i.path("aggregateSeq").asLong()).toList()).as(chain)
                    .isSorted().doesNotHaveDuplicates();
        });
        assertThat(timeline.raw()).doesNotContain(Stack.subject(customerToken), "customer1@seatflow.local");
    }
}
