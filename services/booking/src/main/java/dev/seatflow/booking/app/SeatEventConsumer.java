package dev.seatflow.booking.app;

import com.fasterxml.jackson.databind.JsonNode;
import dev.seatflow.booking.domain.Trigger;
import dev.seatflow.booking.store.BookingStore;
import dev.seatflow.platform.inbox.EventReader;
import dev.seatflow.platform.inbox.ImpossibleEventException;
import dev.seatflow.platform.inbox.InboundEvent;
import dev.seatflow.platform.inbox.InboxGuard;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Consumer group {@code booking-service-seat}: what Seat did to a booking's rows ({@code SeatsConfirmed},
 * {@code SeatsExpired}, {@code SeatsReleased}); every other type on {@code seat.events} is ignored. A
 * {@code SeatsConfirmed} confirms a booking only when it names exactly the seats and ownership versions Booking holds.
 */
@Component
public class SeatEventConsumer {

    public static final String GROUP = "booking-service-seat";
    public static final String TOPIC = "seat.events";
    private static final String CONFIRMED = "SeatsConfirmed";
    private static final Set<String> TYPES = Set.of(CONFIRMED, "SeatsExpired", "SeatsReleased");

    private final InboxGuard inbox;
    private final BookingTransitions transitions;
    private final BookingStore bookings;

    public SeatEventConsumer(InboxGuard inbox, BookingTransitions transitions, BookingStore bookings) {
        this.inbox = inbox;
        this.transitions = transitions;
        this.bookings = bookings;
    }

    @KafkaListener(topics = TOPIC, groupId = GROUP)
    public void on(ConsumerRecord<String, byte[]> record) {
        InboundEvent event = EventReader.read(record.value(), TYPES).orElse(null);
        if (event == null) {
            return;
        }
        String type = event.envelope().type();
        JsonNode payload = event.envelope().payload();
        UUID bookingId = EventPayloads.uuid(payload, "bookingId");
        Trigger trigger = switch (type) {
            case CONFIRMED -> Trigger.CONFIRM_OK;
            case "SeatsExpired" -> Trigger.SEATS_EXPIRED;
            default -> Trigger.RELEASED;
        };
        inbox.once(GROUP, event.eventId(), () -> {
            if (CONFIRMED.equals(type)) {
                requireOwnSeats(bookingId, payload);
            }
            transitions.apply(bookingId, trigger, TriggerData.NONE.causedBy(event.eventId()));
        });
    }

    /** Ownership versions are written once and never change, so this needs no lock. */
    private void requireOwnSeats(UUID bookingId, JsonNode payload) {
        Map<String, Long> held = bookings.ownershipVersions(bookingId);
        if (held.isEmpty()) {
            return; // unknown or not reserved yet: the grid answers that
        }
        Map<String, Long> confirmed = new TreeMap<>();
        for (JsonNode seat : payload.path("seats")) {
            confirmed.put(seat.path("seatId").asText(), seat.path("ownershipVersion").asLong());
        }
        // every seat of the booking, each at the version Booking holds: never a confirm of part of it
        if (!confirmed.equals(held) || !confirmed.keySet().equals(new TreeSet<>(bookings.seatIds(bookingId)))) {
            throw new ImpossibleEventException("SeatsConfirmed names other seats or versions than booking " + bookingId);
        }
    }
}
