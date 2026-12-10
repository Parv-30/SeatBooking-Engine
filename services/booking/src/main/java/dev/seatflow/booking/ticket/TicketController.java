package dev.seatflow.booking.ticket;

import dev.seatflow.booking.domain.BookingStatus;
import dev.seatflow.booking.store.BookingDetail;
import dev.seatflow.booking.store.BookingStore;
import dev.seatflow.platform.admin.ApiException;
import java.util.List;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * The owner's tickets. A booking that is not the caller's (or does not exist) is the same {@code 404} as anywhere
 * else; a booking that is not {@code CONFIRMED} has no tickets to show ({@code 409}). The token is computed here
 * and goes only into this response, which no cache may keep.
 */
@RestController
public class TicketController {

    public record TicketView(UUID ticketId, String seatId, String token) {
        /** The token is a credential: it is never part of a log line or an error message. */
        @Override
        public String toString() {
            return "TicketView[ticketId=" + ticketId + ", seatId=" + seatId + "]";
        }
    }

    private final BookingStore bookings;
    private final TicketStore tickets;
    private final TicketSigner signer;

    public TicketController(BookingStore bookings, TicketStore tickets, TicketSigner signer) {
        this.bookings = bookings;
        this.tickets = tickets;
        this.signer = signer;
    }

    @GetMapping("/v1/bookings/{bookingId}/tickets")
    public ResponseEntity<List<TicketView>> list(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID bookingId) {
        BookingDetail booking = bookings.detail(bookingId).filter(d -> d.userId().equals(jwt.getSubject()))
                .orElseThrow(() -> new ApiException(404, "BOOKING_NOT_FOUND"));
        if (!BookingStatus.CONFIRMED.name().equals(booking.status())) {
            throw new ApiException(409, "BOOKING_NOT_CONFIRMED");
        }
        List<TicketView> views = tickets.unused(bookingId).stream()
                .map(t -> new TicketView(t.ticketId(), t.seatId(), signer.sign(t.ticketId()))).toList();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(views);
    }
}
