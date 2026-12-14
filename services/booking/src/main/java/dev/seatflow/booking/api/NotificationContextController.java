package dev.seatflow.booking.api;

import dev.seatflow.booking.domain.BookingStatus;
import dev.seatflow.booking.store.BookingDetail;
import dev.seatflow.booking.store.BookingStore;
import dev.seatflow.booking.store.Contact;
import dev.seatflow.booking.ticket.TicketSigner;
import dev.seatflow.booking.ticket.TicketStore;
import dev.seatflow.platform.admin.ApiException;
import dev.seatflow.platform.security.AccessRule;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.context.annotation.Bean;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * What Notification needs to write a mail (RFC 0002 sections 8 and 11): a service token of
 * {@code seatflow-notification} only, because the answer carries the customer's name and address and, for a
 * {@code CONFIRMED} booking, the signed ticket tokens. Nothing here is logged and no cache may keep it.
 */
@RestController
public class NotificationContextController {

    static final String PATH = "/internal/v1/bookings/{bookingId}/notification-context";

    public record Seat(String seatId, String tier) {
    }

    public record Ticket(UUID ticketId, String seatId, String token) {
        @Override
        public String toString() {
            return "Ticket[ticketId=" + ticketId + ", seatId=" + seatId + "]";
        }
    }

    /**
     * {@code refundPaise} and {@code feePaise} are those of a recorded cancel decision, otherwise null. The movie,
     * venue and screen names are those of the booking's creation, null for an older booking.
     * {@code showCancelled}: the show was cancelled.
     */
    public record Context(UUID bookingId, String status, String contactName, String contactEmail, String showId,
            Instant showStartsAt, String venueTz, String movieTitle, String venueName, String screenName,
            List<Seat> seats, long amountPaise, Long refundPaise, Long feePaise,
            boolean showCancelled, List<Ticket> tickets) {
        @Override
        public String toString() {
            return "Context[bookingId=" + bookingId + ", status=" + status + "]";
        }
    }

    private final BookingStore bookings;
    private final TicketStore tickets;
    private final TicketSigner signer;

    public NotificationContextController(BookingStore bookings, TicketStore tickets, TicketSigner signer) {
        this.bookings = bookings;
        this.tickets = tickets;
        this.signer = signer;
    }

    /** On top of the platform's "service role for /internal/**": no other service may read contact data. */
    @Bean
    static AccessRule notificationContextForNotificationOnly() {
        return AccessRule.callers(null, "/internal/v1/bookings/*/notification-context", "seatflow-notification");
    }

    @GetMapping(PATH)
    public ResponseEntity<Context> context(@PathVariable UUID bookingId) {
        BookingDetail booking = bookings.detail(bookingId)
                .orElseThrow(() -> new ApiException(404, "BOOKING_NOT_FOUND"));
        Contact contact = bookings.contact(bookingId)
                .orElseThrow(() -> new ApiException(404, "BOOKING_NOT_FOUND"));
        // a cancel between the two reads leaves no UNUSED ticket, so a voided ticket's token is never handed out
        List<Ticket> signed = BookingStatus.CONFIRMED.name().equals(booking.status())
                ? tickets.unused(bookingId).stream()
                        .map(t -> new Ticket(t.ticketId(), t.seatId(), signer.sign(t.ticketId()))).toList()
                : List.of();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Context(booking.bookingId(),
                booking.status(), contact.contactName(), contact.contactEmail(), booking.showId(),
                booking.showStartsAt(), contact.venueTz(), contact.movieTitle(), contact.venueName(),
                contact.screenName(),
                booking.seats().stream().map(s -> new Seat(s.seatId(), s.tier())).toList(), booking.amountPaise(),
                booking.refundPaise(), booking.feePaise(), booking.showCancelled(), signed));
    }
}
