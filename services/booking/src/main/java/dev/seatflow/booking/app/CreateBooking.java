package dev.seatflow.booking.app;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.seatflow.booking.domain.BookingMachine;
import dev.seatflow.booking.domain.Saga;
import dev.seatflow.booking.domain.Step;
import dev.seatflow.booking.policy.PolicyCache;
import dev.seatflow.booking.policy.PolicySnapshot;
import dev.seatflow.booking.pricing.ShowPricing;
import dev.seatflow.booking.pricing.ShowPricingPort;
import dev.seatflow.booking.saga.SagaRunner;
import dev.seatflow.booking.store.BookingStore;
import dev.seatflow.booking.store.KeyedBooking;
import dev.seatflow.booking.store.NewBooking;
import dev.seatflow.booking.store.SagaStore;
import dev.seatflow.booking.store.SeatLine;
import dev.seatflow.events.Actor;
import dev.seatflow.platform.admin.ApiException;
import dev.seatflow.platform.outbox.EventDraft;
import dev.seatflow.platform.outbox.OutboxWriter;
import dev.seatflow.platform.web.CorrelationFilter;
import dev.seatflow.platform.web.Ids;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * CreateBooking (RFC 0002 6.2, B1). The user, name and email come from the caller's validated token and the prices
 * from the pricing port only; the client sends neither. Order: validate, replay by {@code (user, key)}, price and
 * policy (outside any transaction), refuse a changed show, then one transaction for the booking, its seats, the saga
 * step and {@code BookingCreated}. Idempotent: the same key and request replays the stored booking, the same key
 * with another request is {@code 409 IDEMPOTENCY_CONFLICT}, and concurrent identical creates make exactly one booking
 * because {@code (user_id, idempotency_key)} is unique and the loser answers as a replay.
 */
@Service
public class CreateBooking {

    public static final String TOPIC = "booking.events";
    public static final int MAX_SEATS = 6;
    public static final Duration RESERVE_WINDOW = Duration.ofMinutes(10);
    public static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9_.:-]{1,64}");
    public static final Pattern SEAT_ID = Pattern.compile("[A-Za-z0-9_.:-]{1,32}");
    public static final Pattern KEY = Pattern.compile("[A-Za-z0-9_.:-]{1,128}");
    static final int MAX_NAME = 200;
    static final int MAX_EMAIL = 320;
    private static final Logger LOG = LoggerFactory.getLogger(CreateBooking.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    /** A request as the controller read it; {@code contactName} and {@code contactEmail} are PII (never logged). */
    public record Command(String userId, String contactName, String contactEmail, String idempotencyKey,
            String showId, Long showVersion, String holdId, Long generation, Long counter, List<String> seatIds) {
        @Override
        public String toString() {
            return "Command[userId=" + userId + "]";
        }
    }

    public record Result(UUID bookingId, boolean created) {
    }

    private final BookingStore bookings;
    private final SagaStore sagas;
    private final OutboxWriter outbox;
    private final ShowPricingPort pricing;
    private final PolicyCache policies;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final SagaRunner runner;
    private final Duration inlineBudget;

    public CreateBooking(BookingStore bookings, SagaStore sagas, OutboxWriter outbox, ShowPricingPort pricing,
            PolicyCache policies, PlatformTransactionManager transactions, Clock clock, SagaRunner runner,
            @Value("${booking.saga.inline-budget:3s}") Duration inlineBudget) {
        this.bookings = bookings;
        this.sagas = sagas;
        this.outbox = outbox;
        this.pricing = pricing;
        this.policies = policies;
        this.tx = new TransactionTemplate(transactions);
        this.clock = clock;
        this.runner = runner;
        this.inlineBudget = inlineBudget;
    }

    public Result create(Command cmd) {
        List<String> seats = validate(cmd);
        String hash = requestHash(cmd.showId(), cmd.showVersion(), cmd.holdId(), cmd.generation(), cmd.counter(), seats);

        KeyedBooking existing = bookings.findByKey(cmd.userId(), cmd.idempotencyKey()).orElse(null);
        if (existing != null) {
            return replay(existing, hash);
        }

        ShowPricing show = pricing.get(cmd.showId());
        Instant now = clock.instant();
        if (show.showVersion() != cmd.showVersion() || !show.onSale() || !show.startsAtUtc().isAfter(now)) {
            throw new ApiException(409, "SHOW_CHANGED");
        }
        List<SeatLine> lines = new ArrayList<>();
        long amount = 0;
        for (String seat : seats) {
            String tier = show.seatTiers().get(seat);
            Long price = tier == null ? null : show.tiers().get(tier);
            if (price == null) {
                throw new ApiException(400, "UNKNOWN_SEAT");
            }
            lines.add(new SeatLine(seat, tier, price));
            amount = Math.addExact(amount, price);
        }
        if (!"INR".equals(show.currency()) || amount <= 0) {
            throw new ApiException(409, "SHOW_CHANGED");
        }
        PolicySnapshot policy = policies.current();

        UUID bookingId = UUID.randomUUID();
        String correlationId = orElse(MDC.get(CorrelationFilter.CORRELATION_ID), Ids.correlationId());
        String traceId = orElse(MDC.get(CorrelationFilter.TRACE_ID), Ids.traceId());
        NewBooking booking = new NewBooking(bookingId, cmd.userId(), bounded(cmd.contactName(), MAX_NAME),
                bounded(cmd.contactEmail(), MAX_EMAIL), cmd.showId(), cmd.showVersion(), show.startsAtUtc(),
                show.venueTz(), amount, show.currency(), cmd.holdId(), cmd.generation(), cmd.counter(),
                slabsJson(policy), policy.policyId(), policy.version(), cmd.idempotencyKey(), hash, correlationId,
                traceId, lines, show.movieTitle(), show.venueName(), show.screenName());
        try {
            tx.executeWithoutResult(status -> {
                Instant deadline = bookings.create(booking, BookingMachine.created(), RESERVE_WINDOW);
                sagas.schedule(bookingId, Saga.CHECKOUT, Step.RESERVE_SEATS, null, deadline);
                outbox.add(new EventDraft("BookingCreated", bookingId.toString(),
                        new Actor(cmd.userId(), "customer"), null, createdPayload(booking)), TOPIC, bookingId.toString());
            });
        } catch (DuplicateKeyException raced) {
            // another request with the same key committed first: answer as a replay (outside the failed transaction)
            KeyedBooking winner = bookings.findByKey(cmd.userId(), cmd.idempotencyKey()).orElseThrow(() -> raced);
            return replay(winner, hash);
        }
        LOG.atInfo().addKeyValue("bookingId", bookingId).addKeyValue("seatCount", seats.size())
                .addKeyValue("amountPaise", amount).log("booking created");
        // RFC 0002 6.2: one inline reserve attempt (3 s budget), then the client polls; the sweep covers any failure
        if (!inlineBudget.isZero()) {
            runner.runNow(bookingId, inlineBudget);
        }
        return new Result(bookingId, true);
    }

    private static Result replay(KeyedBooking existing, String hash) {
        if (!existing.requestHash().equals(hash)) {
            throw new ApiException(409, "IDEMPOTENCY_CONFLICT");
        }
        return new Result(existing.bookingId(), false);
    }

    /** Sorted, distinct, well-formed seat ids; every other field checked for presence, shape and bounds. */
    static List<String> validate(Command cmd) {
        if (cmd.idempotencyKey() == null || !KEY.matcher(cmd.idempotencyKey()).matches()) {
            throw new ApiException(400, "INVALID_IDEMPOTENCY_KEY");
        }
        if (cmd.userId() == null || cmd.userId().isBlank() || cmd.userId().length() > 128) {
            throw new ApiException(400, "INVALID_REQUEST");
        }
        if (cmd.showId() == null || !SAFE_ID.matcher(cmd.showId()).matches() || cmd.holdId() == null
                || !SAFE_ID.matcher(cmd.holdId()).matches() || cmd.showVersion() == null || cmd.showVersion() < 0
                || cmd.generation() == null || cmd.generation() < 0 || cmd.counter() == null || cmd.counter() < 0) {
            throw new ApiException(400, "INVALID_REQUEST");
        }
        List<String> ids = cmd.seatIds();
        if (ids == null || ids.isEmpty() || ids.size() > MAX_SEATS) {
            throw new ApiException(400, "INVALID_SEATS");
        }
        TreeSet<String> sorted = new TreeSet<>();
        for (String id : ids) {
            if (id == null || !SEAT_ID.matcher(id).matches() || !sorted.add(id)) {
                throw new ApiException(400, "INVALID_SEATS");
            }
        }
        return List.copyOf(sorted);
    }

    /**
     * {@code sha256(showId|showVersion|holdId|generation|counter|sorted,seatIds)} in hex. The text fields are limited
     * to a set without {@code |} and {@code ,}, so two different requests cannot produce the same text.
     */
    public static String requestHash(String showId, long showVersion, String holdId, long generation, long counter,
            List<String> sortedSeatIds) {
        String text = showId + "|" + showVersion + "|" + holdId + "|" + generation + "|" + counter + "|"
                + String.join(",", sortedSeatIds);
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String slabsJson(PolicySnapshot policy) {
        try {
            return JSON.writeValueAsString(policy.slabs());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("slabs cannot be written", e);
        }
    }

    /** No contact details and no card data: ids, seats and money only. */
    private static String createdPayload(NewBooking b) {
        var payload = JSON.createObjectNode().put("bookingId", b.bookingId().toString()).put("showId", b.showId())
                .put("showVersion", b.showVersion());
        var seatIds = payload.putArray("seatIds");
        b.seats().forEach(seat -> seatIds.add(seat.seatId()));
        payload.put("amountPaise", b.amountPaise()).put("currency", b.currency());
        return payload.toString();
    }

    private static String bounded(String value, int max) {
        return value == null || value.isBlank() || value.length() > max ? null : value;
    }

    private static String orElse(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }
}
