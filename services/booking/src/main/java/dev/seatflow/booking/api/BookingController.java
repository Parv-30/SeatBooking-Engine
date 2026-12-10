package dev.seatflow.booking.api;

import dev.seatflow.booking.app.CreateBooking;
import dev.seatflow.booking.cancel.CancelService;
import dev.seatflow.booking.cancel.Quote;
import dev.seatflow.booking.app.RequestPayment;
import dev.seatflow.booking.store.BookingDetail;
import dev.seatflow.booking.store.BookingStore;
import dev.seatflow.platform.admin.ApiException;
import dev.seatflow.platform.security.AccessRule;
import java.util.List;
import java.util.UUID;
import org.springframework.context.annotation.Bean;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The customer's booking API. The user is always the token's subject (the service validates the JWT itself); a
 * booking that is not the caller's is {@code 404}, never {@code 403}, so ids reveal nothing.
 */
@RestController
@RequestMapping("/v1/bookings")
public class BookingController {

    static final int DEFAULT_LIMIT = 50;
    static final int MAX_LIMIT = 100;

    /** An unknown field (a price, an amount, a user id) is a 400 (spring.jackson.deserialization.fail-on-unknown-properties). */
    public record CreateRequest(String showId, Long showVersion, String holdId, Fencing fencing, List<String> seatIds) {
    }

    public record Fencing(Long generation, Long counter) {
    }

    /** The token is opaque and never part of {@code toString}. */
    public record PayRequest(String cardToken) {
        @Override
        public String toString() {
            return "PayRequest[]";
        }
    }

    /** Untyped on purpose: only a JSON integer is accepted, never a string or a fraction coerced to one. */
    public record CancelRequest(Object expectedRefundPaise) {
    }

    private final CreateBooking createBooking;
    private final CancelService cancelService;
    private final RequestPayment requestPayment;
    private final BookingStore bookings;

    public BookingController(CreateBooking createBooking, RequestPayment requestPayment, CancelService cancelService,
            BookingStore bookings) {
        this.createBooking = createBooking;
        this.cancelService = cancelService;
        this.requestPayment = requestPayment;
        this.bookings = bookings;
    }

    @Bean
    static AccessRule customersOnly() {
        return AccessRule.roles(null, "/v1/bookings/**", "customer");
    }

    @PostMapping
    public ResponseEntity<BookingView> create(@RequestHeader(value = "Idempotency-Key", required = false) String key,
            @AuthenticationPrincipal Jwt jwt, @RequestBody CreateRequest body) {
        if (key == null) {
            throw new ApiException(400, "IDEMPOTENCY_KEY_REQUIRED");
        }
        if (body.fencing() == null) {
            throw new ApiException(400, "INVALID_REQUEST");
        }
        CreateBooking.Result result = createBooking.create(new CreateBooking.Command(jwt.getSubject(),
                jwt.getClaimAsString("name"), jwt.getClaimAsString("email"), key, body.showId(), body.showVersion(),
                body.holdId(), body.fencing().generation(), body.fencing().counter(), body.seatIds()));
        BookingDetail detail = bookings.detail(result.bookingId())
                .orElseThrow(() -> new IllegalStateException("booking vanished after create"));
        BookingView view = BookingView.of(detail);
        return result.created() ? ResponseEntity.status(201).body(view) : ResponseEntity.ok(view);
    }

    @PostMapping("/{bookingId}/pay")
    public ResponseEntity<BookingView> pay(@RequestHeader(value = "Idempotency-Key", required = false) String key,
            @AuthenticationPrincipal Jwt jwt, @PathVariable UUID bookingId, @RequestBody PayRequest body) {
        if (key == null) {
            throw new ApiException(400, "IDEMPOTENCY_KEY_REQUIRED");
        }
        requestPayment.request(jwt.getSubject(), bookingId, key, body.cardToken());
        return ResponseEntity.status(202).body(get(jwt, bookingId));
    }

    @GetMapping("/{bookingId}/cancellation-quote")
    public Quote cancellationQuote(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID bookingId) {
        return cancelService.quote(jwt.getSubject(), bookingId);
    }

    @PostMapping("/{bookingId}/cancel")
    public ResponseEntity<BookingView> cancel(@RequestHeader(value = "Idempotency-Key", required = false) String key,
            @AuthenticationPrincipal Jwt jwt, @PathVariable UUID bookingId, @RequestBody CancelRequest body) {
        if (key == null) {
            throw new ApiException(400, "IDEMPOTENCY_KEY_REQUIRED");
        }
        Object expected = body.expectedRefundPaise();
        if (!(expected instanceof Integer || expected instanceof Long) || ((Number) expected).longValue() < 0) {
            throw new ApiException(400, "INVALID_REQUEST");
        }
        cancelService.cancel(jwt.getSubject(), bookingId, key, ((Number) expected).longValue());
        return ResponseEntity.status(202).body(get(jwt, bookingId));
    }

    @GetMapping
    public List<BookingView> list(@AuthenticationPrincipal Jwt jwt,
            @RequestParam(value = "limit", defaultValue = "" + DEFAULT_LIMIT) int limit) {
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new ApiException(400, "INVALID_LIMIT");
        }
        return bookings.listByUser(jwt.getSubject(), limit).stream().map(BookingView::of).toList();
    }

    @GetMapping("/{bookingId}")
    public BookingView get(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID bookingId) {
        return bookings.detail(bookingId).filter(d -> d.userId().equals(jwt.getSubject())).map(BookingView::of)
                .orElseThrow(() -> new ApiException(404, "BOOKING_NOT_FOUND"));
    }
}
