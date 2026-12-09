package dev.seatflow.booking;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.seatflow.booking.testsupport.BookingStack;
import dev.seatflow.booking.testsupport.BookingStack.Reply;
import dev.seatflow.booking.testsupport.StubPayment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** CreateBooking and the owner's reads through the real HTTP stack, security and Postgres, with a stub Payment. */
@Testcontainers
class CreateBookingIT {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String FIXTURE = """
            {"shows": {
              "show-1": {"showVersion": 1, "status": "ON_SALE", "startsInHours": 72, "venueTz": "Asia/Kolkata",
                "currency": "INR", "tiers": {"GOLD": 25000, "SILVER": 15000},
                "seatTiers": {"A1": "GOLD", "B1": "SILVER", "B2": "SILVER", "B3": "SILVER", "B4": "SILVER",
                              "B5": "SILVER", "B6": "SILVER", "B7": "SILVER"}},
              "show-closed": {"showVersion": 1, "status": "CLOSED", "startsInHours": 72, "venueTz": "Asia/Kolkata",
                "currency": "INR", "tiers": {"GOLD": 25000}, "seatTiers": {"A1": "GOLD"}},
              "show-past": {"showVersion": 1, "status": "ON_SALE", "startsAtUtc": "2020-01-01T10:00:00Z",
                "venueTz": "Asia/Kolkata", "currency": "INR", "tiers": {"GOLD": 25000}, "seatTiers": {"A1": "GOLD"}}
            }}""";

    @Container
    static final PostgreSQLContainer POSTGRES = BookingStack.postgres();

    private static StubPayment payment;
    private static StubPayment shortLived;
    private static Path fixture;
    private static ConfigurableApplicationContext app;
    private static ConfigurableApplicationContext shortApp;
    private static JdbcTemplate jdbc;

    private static final String ALICE = "user-alice";
    private static final String BOB = "user-bob";

    @BeforeAll
    static void start() throws Exception {
        payment = StubPayment.start();
        shortLived = StubPayment.start();
        fixture = Files.createTempFile("pricing", ".json");
        Files.writeString(fixture, FIXTURE);
        app = BookingStack.start(POSTGRES, client(payment, null));
        shortApp = BookingStack.start(POSTGRES, client(shortLived, "--booking.policy.fresh-for=1s"));
        jdbc = app.getBean(JdbcTemplate.class);
    }

    private static String[] client(StubPayment stub, String extra) {
        List<String> args = new ArrayList<>(List.of("--booking.pricing.fixture=" + fixture, "--payment.base-url=" + stub.url(),
                "--seatflow.security.client.token-url=" + stub.tokenUrl(),
                "--seatflow.security.client.client-id=seatflow-booking",
                "--seatflow.security.client.client-secret=it-only-secret"));
        if (extra != null) {
            args.add(extra);
        }
        return args.toArray(new String[0]);
    }

    @AfterAll
    static void stop() throws Exception {
        shortApp.close();
        app.close();
        payment.close();
        shortLived.close();
        Files.deleteIfExists(fixture);
    }

    private static String alice() {
        return BookingStack.token(ALICE, Map.of("name", "Alice Example", "email", "alice@example.test"), "customer");
    }

    private static String bob() {
        return BookingStack.token(BOB, "customer");
    }

    private static String body(String showId, long version, String hold, long generation, long counter, String... seats) {
        List<String> quoted = new ArrayList<>();
        for (String seat : seats) {
            quoted.add("\"" + seat + "\"");
        }
        return "{\"showId\":\"" + showId + "\",\"showVersion\":" + version + ",\"holdId\":\"" + hold
                + "\",\"fencing\":{\"generation\":" + generation + ",\"counter\":" + counter + "},\"seatIds\":["
                + String.join(",", quoted) + "]}";
    }

    private static Reply post(ConfigurableApplicationContext context, String token, String key, String body)
            throws Exception {
        return BookingStack.call(context, "POST", "/v1/bookings", token, key, body);
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private static long count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class);
    }

    private static String code(Reply reply) throws Exception {
        return JSON.readTree(reply.body()).path("code").asText();
    }

    // ---- happy path ------------------------------------------------------------------------------------------------

    @Test
    void createsAPendingBookingWithServerSidePricingPolicySnapshotSagaAndEvent() throws Exception {
        String key = key();
        Reply reply = post(app, alice(), key, body("show-1", 1, "hold-aaaa", 3, 41, "B1", "A1"));

        assertThat(reply.status()).isEqualTo(201);
        JsonNode view = JSON.readTree(reply.body());
        UUID id = UUID.fromString(view.path("bookingId").asText());
        assertThat(view.path("status").asText()).isEqualTo("PENDING");
        assertThat(view.path("amountPaise").asLong()).isEqualTo(40000);   // GOLD 25000 + SILVER 15000
        assertThat(view.path("currency").asText()).isEqualTo("INR");
        assertThat(view.path("showId").asText()).isEqualTo("show-1");
        assertThat(view.path("seats")).hasSize(2);
        assertThat(view.path("seats").get(0).path("seatId").asText()).isEqualTo("A1");
        assertThat(view.path("seats").get(0).path("tier").asText()).isEqualTo("GOLD");
        assertThat(view.path("seats").get(0).path("pricePaise").asLong()).isEqualTo(25000);
        assertThat(view.path("seats").get(1).path("pricePaise").asLong()).isEqualTo(15000);
        assertThat(view.path("refund").isNull()).isTrue();
        assertThat(reply.body()).doesNotContain("alice@example.test").doesNotContain("Alice Example");

        Map<String, Object> row = jdbc.queryForMap("SELECT * FROM booking WHERE booking_id = ?", id);
        assertThat(row.get("user_id")).isEqualTo(ALICE);
        assertThat(row.get("status")).isEqualTo("PENDING");
        assertThat(row.get("hold_id")).isEqualTo("hold-aaaa");
        assertThat(row.get("fencing_generation")).isEqualTo(3L);
        assertThat(row.get("fencing_counter")).isEqualTo(41L);
        assertThat(row.get("contact_email")).isEqualTo("alice@example.test");
        assertThat(row.get("contact_name")).isEqualTo("Alice Example");
        assertThat(row.get("card_token")).isNull();
        assertThat(row.get("reserved_until")).isNull();
        assertThat(row.get("pay_by")).isNull();
        assertThat(row.get("refund_policy_id").toString()).isEqualTo(StubPayment.DEFAULT_POLICY_ID);
        assertThat(row.get("refund_policy_version")).isEqualTo(3);
        long secondsToDeadline = jdbc.queryForObject(
                "SELECT extract(epoch FROM reserve_deadline - now())::bigint FROM booking WHERE booking_id = ?",
                Long.class, id);
        assertThat(secondsToDeadline).isBetween(590L, 600L);

        // the FULL slab policy, not only a version number
        JsonNode snapshot = JSON.readTree(jdbc.queryForObject(
                "SELECT refund_policy_snapshot::text FROM booking WHERE booking_id = ?", String.class, id));
        assertThat(snapshot).hasSize(4);
        assertThat(snapshot.get(0).path("minSeconds").asLong()).isEqualTo(172800);
        assertThat(snapshot.get(0).path("inclusive").asBoolean()).isFalse();
        assertThat(snapshot.get(0).path("percent").asInt()).isEqualTo(90);
        assertThat(snapshot.get(3).path("percent").asInt()).isEqualTo(0);

        assertThat(jdbc.queryForObject("SELECT sum(price_paise) FROM booking_seat WHERE booking_id = ?", Long.class, id))
                .isEqualTo(40000L);
        Map<String, Object> saga = jdbc.queryForMap("SELECT * FROM saga_state WHERE booking_id = ?", id);
        assertThat(saga.get("saga")).isEqualTo("CHECKOUT");
        assertThat(saga.get("step")).isEqualTo("RESERVE_SEATS");
        assertThat(saga.get("status")).isEqualTo("ACTIVE");
        assertThat(saga.get("deadline_at")).isNotNull();

        String event = jdbc.queryForObject("SELECT body::text FROM outbox WHERE aggregate_id = ?", String.class,
                id.toString());
        JsonNode envelope = JSON.readTree(event);
        assertThat(envelope.path("type").asText()).isEqualTo("BookingCreated");
        assertThat(envelope.path("aggregateSeq").asInt()).isEqualTo(1);
        assertThat(envelope.path("actor").path("id").asText()).isEqualTo(ALICE);
        assertThat(envelope.path("payload").path("amountPaise").asLong()).isEqualTo(40000);
        assertThat(envelope.path("payload").path("seatIds")).hasSize(2);
        assertThat(event).doesNotContain("alice@example.test").doesNotContain("Alice").doesNotContain("hold-aaaa");

        // Payment saw a service token
        assertThat(payment.authorizations()).contains("Bearer " + StubPayment.TOKEN);
    }

    // ---- idempotency -----------------------------------------------------------------------------------------------

    @Test
    void theSameKeyAndRequestReplaysTheStoredBookingEvenWithSeatsInAnotherOrder() throws Exception {
        String key = key();
        Reply first = post(app, alice(), key, body("show-1", 1, "hold-bbbb", 1, 1, "A1", "B1"));
        long bookings = count("booking");
        long outbox = count("outbox");
        Reply again = post(app, alice(), key, body("show-1", 1, "hold-bbbb", 1, 1, "B1", "A1"));

        assertThat(first.status()).isEqualTo(201);
        assertThat(again.status()).isEqualTo(200);
        assertThat(JSON.readTree(again.body()).path("bookingId").asText())
                .isEqualTo(JSON.readTree(first.body()).path("bookingId").asText());
        assertThat(count("booking")).isEqualTo(bookings);
        assertThat(count("outbox")).isEqualTo(outbox);
    }

    @Test
    void theSameKeyWithAnotherRequestIs409AndChangesNothing() throws Exception {
        String key = key();
        assertThat(post(app, alice(), key, body("show-1", 1, "hold-dddd", 1, 3, "A1")).status()).isEqualTo(201);
        long bookings = count("booking");
        long seats = count("booking_seat");

        for (String changed : List.of(body("show-1", 1, "hold-dddd", 1, 3, "A1", "B1"),
                body("show-1", 1, "hold-eeee", 1, 3, "A1"), body("show-1", 1, "hold-dddd", 2, 3, "A1"),
                body("show-1", 1, "hold-dddd", 1, 4, "A1"))) {
            Reply conflict = post(app, alice(), key, changed);
            assertThat(conflict.status()).isEqualTo(409);
            assertThat(code(conflict)).isEqualTo("IDEMPOTENCY_CONFLICT");
        }
        assertThat(count("booking")).isEqualTo(bookings);
        assertThat(count("booking_seat")).isEqualTo(seats);
    }

    @Test
    void theKeyIsPerUser() throws Exception {
        String key = key();
        String request = body("show-1", 1, "hold-ffff", 1, 5, "A1");
        Reply a = post(app, alice(), key, request);
        Reply b = post(app, bob(), key, request);
        assertThat(a.status()).isEqualTo(201);
        assertThat(b.status()).isEqualTo(201);
        assertThat(JSON.readTree(a.body()).path("bookingId").asText())
                .isNotEqualTo(JSON.readTree(b.body()).path("bookingId").asText());
    }

    @Test
    void twentyConcurrentIdenticalCreatesMakeExactlyOneBooking() throws Exception {
        String key = key();
        String request = body("show-1", 1, "hold-race", 1, 6, "A1", "B1");
        long bookings = count("booking");
        long outbox = count("outbox");
        long sagas = count("saga_state");
        String token = alice();
        ExecutorService pool = Executors.newFixedThreadPool(20);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Reply>> replies = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            Callable<Reply> call = () -> {
                go.await();
                return post(app, token, key, request);
            };
            replies.add(pool.submit(call));
        }
        go.countDown();
        int created = 0;
        int replayed = 0;
        java.util.Set<String> ids = new java.util.HashSet<>();
        for (Future<Reply> future : replies) {
            Reply reply = future.get();
            if (reply.status() == 201) {
                created++;
            } else if (reply.status() == 200) {
                replayed++;
            }
            ids.add(JSON.readTree(reply.body()).path("bookingId").asText());
        }
        pool.shutdown();

        assertThat(created).isEqualTo(1);
        assertThat(replayed).isEqualTo(19);
        assertThat(ids).hasSize(1);
        assertThat(count("booking")).isEqualTo(bookings + 1);
        assertThat(count("outbox")).isEqualTo(outbox + 1);
        assertThat(count("saga_state")).isEqualTo(sagas + 1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM booking_seat WHERE booking_id = ?::uuid", Long.class,
                ids.iterator().next())).isEqualTo(2L);
    }

    // ---- refusals write nothing -------------------------------------------------------------------------------------

    private void assertRefused(Reply reply, int status, String code, long bookings, long outbox) throws Exception {
        assertThat(reply.status()).as(reply.body()).isEqualTo(status);
        assertThat(code(reply)).isEqualTo(code);
        assertThat(count("booking")).isEqualTo(bookings);
        assertThat(count("outbox")).isEqualTo(outbox);
    }

    @Test
    void aStaleShowVersionIs409ShowChangedAndWritesNothing() throws Exception {
        long bookings = count("booking");
        long outbox = count("outbox");
        long seats = count("booking_seat");
        long sagas = count("saga_state");
        assertRefused(post(app, alice(), key(), body("show-1", 7, "hold-stale", 1, 1, "A1")), 409, "SHOW_CHANGED",
                bookings, outbox);
        assertThat(count("booking_seat")).isEqualTo(seats);
        assertThat(count("saga_state")).isEqualTo(sagas);
    }

    @Test
    void aShowThatIsNotBookableIsShowChanged() throws Exception {
        long bookings = count("booking");
        long outbox = count("outbox");
        assertRefused(post(app, alice(), key(), body("show-closed", 1, "hold-x", 1, 1, "A1")), 409, "SHOW_CHANGED",
                bookings, outbox);
        assertRefused(post(app, alice(), key(), body("show-past", 1, "hold-x", 1, 1, "A1")), 409, "SHOW_CHANGED",
                bookings, outbox);
    }

    @Test
    void anUnknownShowIs404() throws Exception {
        long bookings = count("booking");
        long outbox = count("outbox");
        assertRefused(post(app, alice(), key(), body("no-such-show", 1, "hold-x", 1, 1, "A1")), 404,
                "SHOW_NOT_FOUND", bookings, outbox);
    }

    @Test
    void anUnknownSeatIs400() throws Exception {
        long bookings = count("booking");
        long outbox = count("outbox");
        assertRefused(post(app, alice(), key(), body("show-1", 1, "hold-x", 1, 1, "Z99")), 400, "UNKNOWN_SEAT",
                bookings, outbox);
    }

    @Test
    void sevenSeatsIs400AndWritesNothing() throws Exception {
        long bookings = count("booking");
        long outbox = count("outbox");
        assertRefused(post(app, alice(), key(), body("show-1", 1, "hold-x", 1, 1, "B1", "B2", "B3", "B4", "B5", "B6", "B7")),
                400, "INVALID_SEATS", bookings, outbox);
        // six is the cap and fine
        assertThat(post(app, alice(), key(), body("show-1", 1, "hold-six", 1, 1, "B1", "B2", "B3", "B4", "B5", "B6"))
                .status()).isEqualTo(201);
    }

    @Test
    void malformedSeatListsAre400() throws Exception {
        long bookings = count("booking");
        long outbox = count("outbox");
        for (String bad : List.of(body("show-1", 1, "hold-x", 1, 1), body("show-1", 1, "hold-x", 1, 1, "A1", "A1"),
                body("show-1", 1, "hold-x", 1, 1, "A 1"), body("show-1", 1, "hold-x", 1, 1, "A1,B1"),
                body("show-1", 1, "hold-x", 1, 1, "A".repeat(33)), body("show-1", 1, "hold-x", 1, 1, ""))) {
            assertRefused(post(app, alice(), key(), bad), 400, "INVALID_SEATS", bookings, outbox);
        }
    }

    @Test
    void clientSuppliedPriceOrIdentityFieldsAreRejectedAsUnknown() throws Exception {
        long bookings = count("booking");
        String base = body("show-1", 1, "hold-x", 1, 1, "A1");
        for (String extra : List.of("\"amountPaise\":1", "\"pricePaise\":1", "\"userId\":\"someone-else\"",
                "\"currency\":\"INR\"", "\"prices\":{\"A1\":1}")) {
            Reply reply = post(app, alice(), key(), base.substring(0, base.length() - 1) + "," + extra + "}");
            assertThat(reply.status()).as(extra).isEqualTo(400);
        }
        String nested = "{\"showId\":\"show-1\",\"showVersion\":1,\"holdId\":\"hold-x\",\"fencing\":{\"generation\":1,"
                + "\"counter\":1,\"pricePaise\":1},\"seatIds\":[\"A1\"]}";
        assertThat(post(app, alice(), key(), nested).status()).isEqualTo(400);
        assertThat(count("booking")).isEqualTo(bookings);
    }

    @Test
    void invalidFieldsAndKeysAre400() throws Exception {
        long bookings = count("booking");
        String ok = body("show-1", 1, "hold-x", 1, 1, "A1");
        assertThat(post(app, alice(), null, ok).status()).isEqualTo(400);
        assertThat(code(post(app, alice(), null, ok))).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        assertThat(code(post(app, alice(), "has space", ok))).isEqualTo("INVALID_IDEMPOTENCY_KEY");
        assertThat(code(post(app, alice(), "k".repeat(129), ok))).isEqualTo("INVALID_IDEMPOTENCY_KEY");
        for (String bad : List.of(body("show-1", -1, "hold-x", 1, 1, "A1"), body("show-1", 1, "hold-x", -1, 1, "A1"),
                body("show-1", 1, "hold-x", 1, -1, "A1"), body("show/1", 1, "hold-x", 1, 1, "A1"),
                body("show-1", 1, "h|old", 1, 1, "A1"), body("show-1", 1, "h".repeat(65), 1, 1, "A1"),
                "{\"showId\":\"show-1\",\"showVersion\":1,\"holdId\":\"hold-x\",\"seatIds\":[\"A1\"]}",
                "{\"showId\":\"show-1\",\"holdId\":\"hold-x\",\"fencing\":{\"generation\":1,\"counter\":1},\"seatIds\":[\"A1\"]}",
                "{\"showId\":\"show-1\",\"showVersion\":99999999999999999999,\"holdId\":\"hold-x\","
                        + "\"fencing\":{\"generation\":1,\"counter\":1},\"seatIds\":[\"A1\"]}",
                "not json", "[]", "{\"seatIds\":null}")) {
            Reply reply = post(app, alice(), key(), bad);
            assertThat(reply.status()).as(bad).isEqualTo(400);
        }
        assertThat(count("booking")).isEqualTo(bookings);
    }

    // ---- security ---------------------------------------------------------------------------------------------------

    @Test
    void theTokenIsRequiredAndTheCustomerRoleToo() throws Exception {
        String request = body("show-1", 1, "hold-x", 1, 1, "A1");
        assertThat(post(app, null, key(), request).status()).isEqualTo(401);
        assertThat(post(app, BookingStack.token("someone", "support"), key(), request).status()).isEqualTo(403);
        assertThat(BookingStack.call(app, "GET", "/v1/bookings", BookingStack.token("someone", "support"), null, null)
                .status()).isEqualTo(403);
        assertThat(BookingStack.call(app, "GET", "/v1/bookings", null, null, null).status()).isEqualTo(401);
    }

    // ---- reads ------------------------------------------------------------------------------------------------------

    @Test
    void onlyTheOwnerReadsABooking() throws Exception {
        Reply created = post(app, alice(), key(), body("show-1", 1, "hold-read", 1, 1, "A1"));
        String id = JSON.readTree(created.body()).path("bookingId").asText();

        Reply mine = BookingStack.call(app, "GET", "/v1/bookings/" + id, alice(), null, null);
        assertThat(mine.status()).isEqualTo(200);
        assertThat(JSON.readTree(mine.body()).path("bookingId").asText()).isEqualTo(id);

        Reply theirs = BookingStack.call(app, "GET", "/v1/bookings/" + id, bob(), null, null);
        assertThat(theirs.status()).isEqualTo(404);
        assertThat(code(theirs)).isEqualTo("BOOKING_NOT_FOUND");
        assertThat(theirs.body()).doesNotContain(id.substring(0, 8) + "-").doesNotContain("A1");
        // same answer as for an id that does not exist at all
        Reply missing = BookingStack.call(app, "GET", "/v1/bookings/" + UUID.randomUUID(), bob(), null, null);
        assertThat(missing.status()).isEqualTo(404);
        assertThat(missing.body()).isEqualTo(theirs.body());
        assertThat(BookingStack.call(app, "GET", "/v1/bookings/not-a-uuid", alice(), null, null).status())
                .isEqualTo(400);
    }

    @Test
    void theListIsTheCallersOwnNewestFirstAndBounded() throws Exception {
        String carol = BookingStack.token("user-carol", "customer");
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            Reply r = post(app, carol, key(), body("show-1", 1, "hold-list" + i, 1, i, "A1"));
            ids.add(JSON.readTree(r.body()).path("bookingId").asText());
            Thread.sleep(5);
        }
        post(app, bob(), key(), body("show-1", 1, "hold-notcarol", 1, 1, "A1"));

        JsonNode list = JSON.readTree(BookingStack.call(app, "GET", "/v1/bookings", carol, null, null).body());
        assertThat(list).hasSize(3);
        assertThat(list.get(0).path("bookingId").asText()).isEqualTo(ids.get(2));
        assertThat(list.get(2).path("bookingId").asText()).isEqualTo(ids.get(0));
        assertThat(list.get(0).path("seats")).hasSize(1);

        JsonNode limited = JSON.readTree(BookingStack.call(app, "GET", "/v1/bookings?limit=1", carol, null, null).body());
        assertThat(limited).hasSize(1);
        assertThat(BookingStack.call(app, "GET", "/v1/bookings?limit=0", carol, null, null).status()).isEqualTo(400);
        assertThat(BookingStack.call(app, "GET", "/v1/bookings?limit=101", carol, null, null).status()).isEqualTo(400);
    }

    // ---- Payment unavailable: fail safe ----------------------------------------------------------------------------

    @Test
    void dependencyDownThenRecoveryThenStalePolicy() throws Exception {
        String user = BookingStack.token("user-dave", "customer");
        long bookings = count("booking");
        long outbox = count("outbox");
        long seats = count("booking_seat");
        long sagas = count("saga_state");

        // (1) Payment down and the policy never fetched: 503, and no row anywhere
        shortLived.stop();
        Reply down = post(shortApp, user, key(), body("show-1", 1, "hold-dep", 1, 1, "A1"));
        assertThat(down.status()).isEqualTo(503);
        assertThat(code(down)).isEqualTo("POLICY_UNAVAILABLE");
        assertThat(count("booking")).isEqualTo(bookings);
        assertThat(count("booking_seat")).isEqualTo(seats);
        assertThat(count("saga_state")).isEqualTo(sagas);
        assertThat(count("outbox")).isEqualTo(outbox);

        // (2) Payment back: the retry with the same key works
        shortLived.restart();
        shortLived.policy("22222222-2222-2222-2222-222222222222", 5);
        String key = key();
        Reply ok = post(shortApp, user, key, body("show-1", 1, "hold-dep", 1, 1, "A1"));
        assertThat(ok.status()).isEqualTo(201);

        // (3) Payment down again after the copy is no longer fresh: the cached copy is used, not an invented one
        shortLived.stop();
        Thread.sleep(1300);
        Reply stale = post(shortApp, user, key(), body("show-1", 1, "hold-stale2", 1, 2, "B1"));
        assertThat(stale.status()).isEqualTo(201);
        String staleId = JSON.readTree(stale.body()).path("bookingId").asText();
        assertThat(jdbc.queryForObject("SELECT refund_policy_id::text FROM booking WHERE booking_id = ?::uuid",
                String.class, staleId)).isEqualTo("22222222-2222-2222-2222-222222222222");
        assertThat(jdbc.queryForObject("SELECT refund_policy_version FROM booking WHERE booking_id = ?::uuid",
                Integer.class, staleId)).isEqualTo(5);

        // a replay never needs Payment at all
        assertThat(post(shortApp, user, key, body("show-1", 1, "hold-dep", 1, 1, "A1")).status()).isEqualTo(200);
    }
}
