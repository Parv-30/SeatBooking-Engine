package dev.seatflow.booking.testsupport;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.seatflow.booking.saga.SagaRunner;
import dev.seatflow.booking.saga.SagaSweep;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The checkout tests' stack: Booking on a throwaway Postgres, a stub Payment (token and policy) and a {@link StubSeat}
 * serving the contract fixtures. The saga sweep and the inline reserve are off, so a test runs {@link #sweep} and
 * {@link #runner} itself and decides when "the process died".
 */
public final class CheckoutHarness implements AutoCloseable {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PRICING = """
            {"shows": {"show-1": {"showVersion": 1, "status": "ON_SALE", "startsInHours": 72, "venueTz": "Asia/Kolkata",
              "movieTitle": "The Long Night", "venueName": "Orion Cinemas", "screenName": "Screen 2",
              "currency": "INR", "tiers": {"GOLD": 25000, "SILVER": 15000},
              "seatTiers": {"A1": "GOLD", "A2": "GOLD", "B1": "SILVER", "B2": "SILVER", "B3": "SILVER"}}}}""";
    public static final String USER = "user-alice";

    public final StubPayment payment;
    public final StubSeat seat;
    public final ConfigurableApplicationContext app;
    public final JdbcTemplate jdbc;
    private final Path pricing;

    private CheckoutHarness(StubPayment payment, StubSeat seat, Path pricing, ConfigurableApplicationContext app) {
        this.payment = payment;
        this.seat = seat;
        this.pricing = pricing;
        this.app = app;
        this.jdbc = app.getBean(JdbcTemplate.class);
    }

    public static CheckoutHarness start(PostgreSQLContainer postgres, String... extra) throws Exception {
        return startWithPricing(postgres, PRICING, extra);
    }

    /** As {@link #start} with another pricing file (for example many seats). */
    public static CheckoutHarness startWithPricing(PostgreSQLContainer postgres, String pricingJson, String... extra) throws Exception {
        StubPayment payment = StubPayment.start();
        StubSeat seat = StubSeat.start();
        Path pricing = Files.createTempFile("pricing", ".json");
        Files.writeString(pricing, pricingJson);
        List<String> args = new ArrayList<>(List.of("--booking.pricing.fixture=" + pricing,
                "--payment.base-url=" + payment.url(), "--seat.base-url=" + seat.url(),
                "--seatflow.security.client.token-url=" + payment.tokenUrl(),
                "--seatflow.security.client.client-id=seatflow-booking",
                "--seatflow.security.client.client-secret=it-only-secret"));
        args.addAll(List.of(extra));
        return new CheckoutHarness(payment, seat, pricing, BookingStack.start(postgres, args.toArray(new String[0])));
    }

    public SagaRunner runner() {
        return app.getBean(SagaRunner.class);
    }

    public SagaSweep sweep() {
        return app.getBean(SagaSweep.class);
    }

    public dev.seatflow.booking.saga.DeadlineSweep deadlines() {
        return app.getBean(dev.seatflow.booking.saga.DeadlineSweep.class);
    }

    public dev.seatflow.booking.saga.MissingEventSweep missingEvents() {
        return app.getBean(dev.seatflow.booking.saga.MissingEventSweep.class);
    }

    /** Moves the booking's reservation deadline to {@code interval} from now (database clock; negative = past). */
    public void reservedUntilIn(UUID id, String interval) {
        jdbc.update("UPDATE booking SET reserved_until = now() + ?::interval WHERE booking_id = ?", interval, id);
    }

    /** The payment was requested {@code interval} ago. */
    public void requestedAgo(UUID id, String interval) {
        jdbc.update("UPDATE booking SET payment_requested_at = now() - ?::interval WHERE booking_id = ?", interval, id);
    }

    public long count(UUID id, String type) {
        return events(id).stream().filter(type::equals).count();
    }

    /** POST /v1/bookings as the user; the seats of the hold are what the stub Seat will answer with. */
    public UUID create(String holdId, String... seatIds) throws Exception {
        seat.seatsForHold(holdId, seatIds);
        List<String> quoted = new ArrayList<>();
        for (String id : seatIds) {
            quoted.add("\"" + id + "\"");
        }
        String body = "{\"showId\":\"show-1\",\"showVersion\":1,\"holdId\":\"" + holdId
                + "\",\"fencing\":{\"generation\":1,\"counter\":5},\"seatIds\":[" + String.join(",", quoted) + "]}";
        String token = BookingStack.token(USER, Map.of("name", "Alice Example", "email", "alice@example.test"), "customer");
        BookingStack.Reply reply = BookingStack.call(app, "POST", "/v1/bookings", token, UUID.randomUUID().toString(), body);
        assertThat(reply.status()).as(reply.body()).isEqualTo(201);
        JsonNode view = JSON.readTree(reply.body());
        return UUID.fromString(view.path("bookingId").asText());
    }

    /** A booking whose seats are reserved and which waits for payment (the real create and reserve step). */
    public UUID awaitingPayment(String holdId, String... seatIds) throws Exception {
        UUID id = create(holdId, seatIds);
        runner().runNow(id, shortWait());
        assertThat(status(id)).isEqualTo("AWAITING_PAYMENT");
        return id;
    }

    /** Waiting for payment, with the customer's pay accepted by Payment (the real B5 and START_PAYMENT step). */
    public UUID paying(String holdId, String... seatIds) throws Exception {
        UUID id = awaitingPayment(holdId, seatIds);
        assertThat(pay(USER, id, "tok_0123456789abcdef").status()).isEqualTo(202);
        runner().runNow(id, shortWait());
        assertThat(booking(id).get("payment_id")).isNotNull();
        return id;
    }

    /** Settled and waiting for Seat to confirm (the real B6 through the consumer); the confirm has not run. */
    public UUID confirming(String holdId, String... seatIds) throws Exception {
        UUID id = paying(holdId, seatIds);
        deliver(Events.settled(id, paymentId(id), amount(id), false));
        assertThat(status(id)).isEqualTo("CONFIRMING_SEATS");
        return id;
    }

    /** Paid, settled and confirmed by Seat: tickets issued (the real B14). */
    public UUID confirmed(String holdId, String... seatIds) throws Exception {
        UUID id = confirming(holdId, seatIds);
        runner().runNow(id, shortWait());
        assertThat(status(id)).isEqualTo("CONFIRMED");
        return id;
    }

    public dev.seatflow.booking.saga.RefundObligationSweep refunds() {
        return app.getBean(dev.seatflow.booking.saga.RefundObligationSweep.class);
    }

    /** POST /v1/bookings/{id}/cancel as {@code user}. */
    public BookingStack.Reply cancel(String user, UUID id, String key, long expectedRefundPaise) throws Exception {
        return BookingStack.call(app, "POST", "/v1/bookings/" + id + "/cancel", BookingStack.token(user, "customer"),
                key, "{\"expectedRefundPaise\":" + expectedRefundPaise + "}");
    }

    /** GET /v1/bookings/{id}/cancellation-quote as {@code user}. */
    public BookingStack.Reply quote(String user, UUID id) throws Exception {
        return BookingStack.call(app, "GET", "/v1/bookings/" + id + "/cancellation-quote",
                BookingStack.token(user, "customer"), null, null);
    }

    /** The show starts {@code interval} from now (database clock; negative = it has started). */
    public void showStartsIn(UUID id, String interval) {
        jdbc.update("UPDATE booking SET show_starts_at = now() + ?::interval WHERE booking_id = ?", interval, id);
    }

    /** Hands the record to the real consumer of its topic, as the listener container would. */
    public void deliver(org.apache.kafka.clients.consumer.ConsumerRecord<String, byte[]> record) {
        if (record.topic().equals("seat.events")) {
            app.getBean(dev.seatflow.booking.app.SeatEventConsumer.class).on(record);
        } else if (record.topic().equals("catalog.events")) {
            app.getBean(dev.seatflow.booking.app.CatalogEventConsumer.class).on(record);
        } else {
            app.getBean(dev.seatflow.booking.app.PaymentEventConsumer.class).on(record);
        }
    }

    public UUID paymentId(UUID id) {
        return jdbc.queryForObject("SELECT payment_id FROM booking WHERE booking_id = ?", UUID.class, id);
    }

    public long amount(UUID id) {
        return jdbc.queryForObject("SELECT amount_paise FROM booking WHERE booking_id = ?", Long.class, id);
    }

    public int tickets(UUID id) {
        return jdbc.queryForObject("SELECT count(*) FROM ticket WHERE booking_id = ?", Integer.class, id);
    }

    /** The tests share one show with five seats: earlier bookings' tickets must not block later ones. */
    public void voidAllTickets() {
        jdbc.update("UPDATE ticket SET status = 'VOID'");
    }

    /** The payload of the booking's one event of this type. */
    public JsonNode payload(UUID id, String type) {
        List<String> bodies = jdbc.queryForList("SELECT body::text FROM outbox WHERE aggregate_id = ? "
                + "AND body->>'type' = ?", String.class, id.toString(), type);
        assertThat(bodies).as(type).hasSize(1);
        try {
            return JSON.readTree(bodies.get(0)).path("payload");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public double alerts(String type) {
        return app.getBean(io.micrometer.core.instrument.MeterRegistry.class)
                .counter("booking_alerts_total", "type", type).count();
    }

    /** POST /v1/bookings/{id}/pay as {@code user} with a fresh idempotency key. */
    public BookingStack.Reply pay(String user, UUID id, String cardToken) throws Exception {
        return BookingStack.call(app, "POST", "/v1/bookings/" + id + "/pay", BookingStack.token(user, "customer"),
                UUID.randomUUID().toString(), "{\"cardToken\":\"" + cardToken + "\"}");
    }

    public Map<String, Object> booking(UUID id) {
        return jdbc.queryForMap("SELECT * FROM booking WHERE booking_id = ?", id);
    }

    public String status(UUID id) {
        return jdbc.queryForObject("SELECT status FROM booking WHERE booking_id = ?", String.class, id);
    }

    public Map<String, Object> saga(UUID id) {
        return jdbc.queryForMap("SELECT * FROM saga_state WHERE booking_id = ?", id);
    }

    public Map<String, Long> versions(UUID id) {
        Map<String, Long> out = new java.util.TreeMap<>();
        jdbc.query("SELECT seat_id, ownership_version FROM booking_seat WHERE booking_id = ? "
                + "AND ownership_version IS NOT NULL",
                (org.springframework.jdbc.core.RowCallbackHandler) rs -> out.put(rs.getString(1), rs.getLong(2)), id);
        return out;
    }

    public List<String> events(UUID id) {
        return jdbc.queryForList("SELECT body->>'type' FROM outbox WHERE aggregate_id = ? ORDER BY id",
                String.class, id.toString());
    }

    /** Makes the step due now (the retry time is in the future after a back-off). */
    public void makeDue(UUID id) {
        jdbc.update("UPDATE saga_state SET next_retry_at = clock_timestamp() - interval '1 second' WHERE booking_id = ?", id);
    }

    /** Runs the sweep until the booking's step is no longer due or {@code max} passes. */
    public void sweepUntilQuiet(int max) {
        for (int i = 0; i < max; i++) {
            if (sweep().tick() == 0) {
                return;
            }
        }
    }

    @Override
    public void close() throws Exception {
        app.close();
        payment.close();
        seat.close();
        Files.deleteIfExists(pricing);
    }

    public static Duration shortWait() {
        return Duration.ofSeconds(10);
    }
}
