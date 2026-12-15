package dev.seatflow.chaos;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * The running throwaway stack the chaos tests talk to (make test-chaos): HTTP to the services, SQL to its Postgres
 * for arranging faults and checking invariants, and {@code docker compose} against its own project for killing,
 * pausing and restarting containers. It refuses to start against any project not named {@code sf-chaos*}, so no
 * test can touch the normal stack. Secrets come from the stack's env file and are never printed.
 */
final class Chaos {

    static final ObjectMapper JSON = new ObjectMapper();
    static final String CARD_OK = "4111111111111111";

    private static Chaos instance;

    static synchronized Chaos get() {
        if (instance == null) {
            instance = new Chaos();
        }
        return instance;
    }

    record Response(int status, JsonNode body, String raw) {
        String text(String field) {
            return body.path(field).asText(null);
        }

        @Override
        public String toString() {
            return "HTTP " + status + " " + raw;
        }
    }

    record Hold(String showId, String holdId, long generation, long counter, List<String> seats) {
    }

    private record Token(String value, Instant refreshAt) {
    }

    final Path root;
    final String project;
    private final Path envFile;
    private final Path override;
    private final Map<String, String> env = new HashMap<>();
    private final Map<String, Token> tokens = new HashMap<>();
    final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
            .version(HttpClient.Version.HTTP_1_1).build();

    private Chaos() {
        root = findRoot();
        project = System.getenv("SEATFLOW_PROJECT");
        String file = System.getenv("SEATFLOW_ENV_FILE");
        String extra = System.getenv("SEATFLOW_COMPOSE_OVERRIDE");
        if (project == null || !project.startsWith("sf-chaos") || file == null || extra == null) {
            throw new IllegalStateException("run through `make test-chaos`: these tests kill containers and only run "
                    + "against a throwaway sf-chaos project");
        }
        envFile = root.resolve(file);
        override = root.resolve(extra);
        try {
            for (String line : Files.readAllLines(envFile)) {
                String s = line.strip();
                int eq = s.indexOf('=');
                if (eq > 0 && !s.startsWith("#")) {
                    env.put(s.substring(0, eq), s.substring(eq + 1).strip());
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Path findRoot() {
        for (Path p = Path.of("").toAbsolutePath(); p != null; p = p.getParent()) {
            if (Files.exists(p.resolve("deploy/compose/docker-compose.yml"))) {
                return p;
            }
        }
        throw new IllegalStateException("repository root not found");
    }

    String env(String name) {
        String value = env.get(name);
        if (value == null) {
            throw new IllegalStateException(name + " is missing in the env file");
        }
        return value;
    }

    private String url(String portVariable) {
        return "http://127.0.0.1:" + env(portVariable);
    }

    String seatUrl() {
        return url("SEAT_HOST_PORT");
    }

    String bookingUrl() {
        return url("BOOKING_HOST_PORT");
    }

    String paymentUrl() {
        return url("PAYMENT_HOST_PORT");
    }

    String providerUrl() {
        return url("RECONCILE_LEDGER_HOST_PORT");
    }

    // ---- HTTP ----

    /** @param body a String is sent as is, anything else as JSON; null sends no body. Throws UncheckedIOException when nothing answers. */
    Response http(String method, String url, String bearer, Object body, Map<String, String> headers) {
        try {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(20));
            if (bearer != null) {
                request.header("Authorization", "Bearer " + bearer);
            }
            if (body != null) {
                request.header("Content-Type", "application/json");
            }
            headers.forEach(request::setHeader);
            request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body instanceof String s ? s : JSON.writeValueAsString(body)));
            HttpResponse<String> response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
            String raw = response.body();
            JsonNode json = raw.isBlank() || !raw.stripLeading().matches("(?s)[\\[{].*")
                    ? JSON.missingNode() : JSON.readTree(raw);
            return new Response(response.statusCode(), json, raw);
        } catch (IOException e) {
            throw new UncheckedIOException(method + " " + url, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    Response http(String method, String url, String bearer, Object body) {
        return http(method, url, bearer, body, Map.of());
    }

    // ---- identity ----

    private synchronized String token(String cacheKey, Map<String, String> form) {
        Token cached = tokens.get(cacheKey);
        if (cached != null && Instant.now().isBefore(cached.refreshAt())) {
            return cached.value();
        }
        StringBuilder encoded = new StringBuilder();
        form.forEach((k, v) -> encoded.append(encoded.isEmpty() ? "" : "&").append(k).append('=')
                .append(URLEncoder.encode(v, StandardCharsets.UTF_8)));
        Response response = http("POST", url("KEYCLOAK_HOST_PORT").replace("127.0.0.1", "localhost")
                + "/realms/seatflow/protocol/openid-connect/token", null, encoded.toString(),
                Map.of("Content-Type", "application/x-www-form-urlencoded"));
        assertThat(response.status()).as("token for %s", cacheKey).isEqualTo(200);
        String value = response.text("access_token");
        tokens.put(cacheKey, new Token(value,
                Instant.now().plusSeconds(Math.max(5, response.body().path("expires_in").asLong() - 60))));
        return value;
    }

    String customerToken(String user) {
        return token(user, Map.of("grant_type", "password", "client_id", "seatflow-dev-cli", "username", user,
                "password", env("DEV_USER_PASSWORD")));
    }

    static String subject(String jwt) {
        try {
            return JSON.readTree(Base64.getUrlDecoder().decode(jwt.split("\\.")[1])).path("sub").asText();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    String bookingClientToken() {
        return token("seatflow-booking", Map.of("grant_type", "client_credentials", "client_id", "seatflow-booking",
                "client_secret", env("BOOKING_CLIENT_SECRET")));
    }

    // ---- compose ----

    /** {@code docker compose} on this stack's own project; returns the output, fails on a non-zero exit. */
    String compose(String... args) {
        List<String> command = new ArrayList<>(List.of("docker", "compose",
                "-f", root.resolve("deploy/compose/docker-compose.yml").toString(), "-f", override.toString(),
                "-p", project, "--env-file", envFile.toString(), "--profile", "core", "--profile", "ledger"));
        command.addAll(Arrays.asList(args));
        return run(command, 4);
    }

    /** A docker command that is not a compose command: only ever on this project's own named volumes. */
    String docker(String... args) {
        List<String> command = new ArrayList<>(List.of("docker"));
        command.addAll(Arrays.asList(args));
        return run(command, 2);
    }

    private String run(List<String> command, int minutes) {
        try {
            Path out = Files.createTempFile("chaos-docker", ".out");
            try {
                Process process = new ProcessBuilder(command).redirectErrorStream(true)
                        .redirectOutput(out.toFile()).start();
                if (!process.waitFor(minutes, TimeUnit.MINUTES)) {
                    process.destroyForcibly();
                    throw new IllegalStateException("docker timed out: " + command.subList(command.size() - 2, command.size()));
                }
                String output = Files.readString(out, StandardCharsets.UTF_8);
                if (process.exitValue() != 0) {
                    throw new IllegalStateException("docker failed (" + process.exitValue() + "): " + output);
                }
                return output;
            } finally {
                Files.deleteIfExists(out);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** A hard crash: SIGKILL, no graceful shutdown (the containers of the chaos override do not restart by themselves). */
    void kill(String service) {
        compose("kill", service);
    }

    /** Starts or creates the service as the stack did (no rebuild, dependencies left alone) and waits until healthy. */
    void up(String service) {
        compose("up", "-d", "--no-deps", "--no-build", "--wait", "--wait-timeout", "240", service);
    }

    void pause(String service) {
        compose("pause", service);
    }

    /** Idempotent: a service that is not paused is left alone. */
    void unpause(String service) {
        try {
            compose("unpause", service);
        } catch (IllegalStateException e) {
            if (!String.valueOf(e.getMessage()).contains("is not paused")) {
                throw e;
            }
        }
    }

    /** Deletes Redis's data as a lost disk would: container and the project's own redisdata volume. */
    void wipeRedis() {
        compose("rm", "-f", "-s", "-v", "redis");
        docker("volume", "rm", "-f", project + "_redisdata");
    }

    String redisCli(String... args) {
        List<String> a = new ArrayList<>(List.of("exec", "-T", "redis", "sh", "-c"));
        a.add("redis-cli --no-auth-warning -a \"$REDIS_PASSWORD\" " + String.join(" ", args));
        return compose(a.toArray(String[]::new)).strip();
    }

    void awaitReady(String portVariable, String path) {
        waitFor(Duration.ofMinutes(3), path + " on " + portVariable, () -> {
            try {
                return http("GET", url(portVariable) + path, null, null).status() == 200;
            } catch (UncheckedIOException notYet) {
                return false;
            }
        });
    }

    void awaitAllReady() {
        awaitReady("SEAT_HOST_PORT", "/readyz");
        awaitReady("BOOKING_HOST_PORT", "/actuator/health/readiness");
        awaitReady("PAYMENT_HOST_PORT", "/actuator/health/readiness");
        awaitReady("RECONCILE_LEDGER_HOST_PORT", "/actuator/health");
    }

    // ---- SQL (superuser of the stack's Postgres: arranges faults and reads what the APIs do not show) ----

    Connection db() {
        try {
            return DriverManager.getConnection(
                    "jdbc:postgresql://127.0.0.1:" + env("POSTGRES_HOST_PORT") + "/" + env("POSTGRES_DB"),
                    env("POSTGRES_USER"), env("POSTGRES_PASSWORD"));
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    void sql(String sql, Object... parameters) {
        try (Connection c = db(); PreparedStatement ps = prepare(c, sql, parameters)) {
            ps.execute();
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The first column of every row, as text. */
    List<String> column(String sql, Object... parameters) {
        try (Connection c = db(); PreparedStatement ps = prepare(c, sql, parameters); ResultSet rs = ps.executeQuery()) {
            List<String> out = new ArrayList<>();
            while (rs.next()) {
                out.add(rs.getString(1));
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    String one(String sql, Object... parameters) {
        List<String> rows = column(sql, parameters);
        assertThat(rows).as(sql).hasSize(1);
        return rows.getFirst();
    }

    long count(String sql, Object... parameters) {
        return Long.parseLong(one(sql, parameters));
    }

    private static PreparedStatement prepare(Connection c, String sql, Object... parameters) throws SQLException {
        PreparedStatement ps = c.prepareStatement(sql);
        for (int i = 0; i < parameters.length; i++) {
            ps.setObject(i + 1, parameters[i]);
        }
        return ps;
    }

    /** {@code seatId:status:ownershipVersion} of every row Seat holds for the booking, in seat order. */
    List<String> seatRows(String bookingId) {
        return column("SELECT seat_id || ':' || status || ':' || ownership_version FROM seat.seat_booking "
                + "WHERE booking_id = ? ORDER BY seat_id", bookingId);
    }

    /** Every seat row of the shows, as {@code show:seat:booking:status:version}, for a before/after comparison. */
    List<String> allSeatRows(String showPrefix) {
        return column("SELECT show_id || ':' || seat_id || ':' || booking_id || ':' || status || ':' || ownership_version "
                + "FROM seat.seat_booking WHERE show_id LIKE ? ORDER BY show_id, seat_id", showPrefix + "%");
    }

    long generation() {
        return count("SELECT generation FROM seat.redis_generation");
    }

    /** Events written to the outbox of any service and not yet published to Kafka. */
    long outboxBacklog() {
        return count("SELECT (SELECT count(*) FROM seat.outbox WHERE published_at IS NULL)"
                + " + (SELECT count(*) FROM booking.outbox WHERE published_at IS NULL)"
                + " + (SELECT count(*) FROM payment.outbox WHERE published_at IS NULL)"
                + " + (SELECT count(*) FROM catalog.outbox WHERE published_at IS NULL)");
    }

    /** psql inside the provider's database container (it has no host port). */
    String ledgerSql(String sql) {
        return compose("exec", "-T", "ledger-postgres", "psql", "-U", "postgres", "-d", "ledger_db", "-tA",
                "-v", "ON_ERROR_STOP=1", "-c", sql).strip();
    }

    // ---- the customer's steps ----

    void seedShows(String tag, int shows) {
        for (int n = 1; n <= shows; n++) {
            compose("exec", "-T", "-e", "SEAT_DEV_SEED=1", "seat", "/seat-cli", "seed-show", "--show",
                    "chaos-" + tag + "-" + n, "--seats", "100");
        }
    }

    static String show(String tag, int n) {
        return "chaos-" + tag + "-" + n;
    }

    /** The seat id of the n-th seat of a 100-seat show: A1..A20, B1..B20, ... E20. */
    static String seat(int n) {
        return (char) ('A' + n / 20) + Integer.toString(n % 20 + 1);
    }

    Response holdResponse(String token, String showId, List<String> seats) {
        return http("POST", seatUrl() + "/v1/shows/" + showId + "/holds", token,
                Map.of("seatIds", seats, "showVersion", 1), Map.of("Idempotency-Key", UUID.randomUUID().toString()));
    }

    /** Arranges a hold, riding out the per-user rate limit. */
    Hold hold(String token, String showId, List<String> seats) {
        Response[] last = new Response[1];
        waitFor(Duration.ofSeconds(20), () -> "a hold within the rate limit, last: " + last[0], () -> {
            last[0] = holdResponse(token, showId, seats);
            return last[0].status() != 429;
        });
        return asHold(showId, seats, last[0]);
    }

    static Hold asHold(String showId, List<String> seats, Response response) {
        assertThat(response.status()).as("hold %s %s: %s", showId, seats, response).isEqualTo(201);
        return new Hold(showId, response.text("holdId"), response.body().path("fencing").path("generation").asLong(),
                response.body().path("fencing").path("counter").asLong(), seats);
    }

    static Map<String, Object> bookingBody(Hold hold) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("showId", hold.showId());
        body.put("showVersion", 1);
        body.put("holdId", hold.holdId());
        body.put("fencing", Map.of("generation", hold.generation(), "counter", hold.counter()));
        body.put("seatIds", hold.seats());
        return body;
    }

    static String createKey(Hold hold) {
        return "create-" + hold.holdId();
    }

    Response createBooking(String token, Hold hold) {
        return http("POST", bookingUrl() + "/v1/bookings", token, bookingBody(hold),
                Map.of("Idempotency-Key", createKey(hold)));
    }

    /** POST /v1/bookings; returns the new booking id. */
    String book(String token, Hold hold) {
        Response response = createBooking(token, hold);
        assertThat(response.status()).as("create booking: %s", response).isIn(200, 201);
        return response.text("bookingId");
    }

    Response booking(String token, String bookingId) {
        return http("GET", bookingUrl() + "/v1/bookings/" + bookingId, token, null);
    }

    String status(String token, String bookingId) {
        return booking(token, bookingId).text("status");
    }

    /** The status in the database, which stays readable while Booking is down. */
    String dbStatus(String bookingId) {
        return one("SELECT status FROM booking.booking WHERE booking_id = ?::uuid", bookingId);
    }

    /** Waits for the booking to reach {@code status}; the last view is part of the failure message. */
    void await(String token, String bookingId, String status, Duration max) {
        Response[] last = new Response[1];
        waitFor(max, () -> "booking " + bookingId + " to be " + status + ", last: " + last[0]
                + ", db: " + dbStatus(bookingId), () -> {
            try {
                last[0] = booking(token, bookingId);
            } catch (UncheckedIOException restarting) {
                return false;
            }
            return last[0].status() == 200 && status.equals(last[0].text("status"));
        });
    }

    /** The browser's call: card number to the simulator's public connector, never through SeatFlow. */
    String tokenize(String testCard) {
        Response response = http("POST", url("SIM_PUBLIC_HOST_PORT") + "/v1/card-tokens", env("LEDGER_PUBLISHABLE_KEY"),
                Map.of("number", testCard, "expiryMonth", 12, "expiryYear", 2030, "cvc", "123"));
        assertThat(response.status()).as("tokenize: %s", response).isEqualTo(201);
        return response.text("token");
    }

    Response payResponse(String token, String bookingId, String cardToken) {
        return http("POST", bookingUrl() + "/v1/bookings/" + bookingId + "/pay", token, Map.of("cardToken", cardToken),
                Map.of("Idempotency-Key", "pay-" + bookingId));
    }

    void pay(String token, String bookingId) {
        Response response = payResponse(token, bookingId, tokenize(CARD_OK));
        assertThat(response.status()).as("pay: %s", response).isEqualTo(202);
    }

    /** A booking the customer has reserved and not yet paid. */
    String reserved(String token, String showId, List<String> seats) {
        String bookingId = book(token, hold(token, showId, seats));
        await(token, bookingId, "AWAITING_PAYMENT", Duration.ofSeconds(60));
        return bookingId;
    }

    String confirmedBooking(String token, String showId, List<String> seats) {
        String bookingId = reserved(token, showId, seats);
        pay(token, bookingId);
        await(token, bookingId, "CONFIRMED", Duration.ofSeconds(90));
        return bookingId;
    }

    // ---- the provider ----

    /** The provider's own record of the booking's charge. */
    Response providerPayment(String bookingId) {
        return http("GET", providerUrl() + "/v1/payments/by-reference/" + bookingId, env("PROVIDER_API_KEY"), null);
    }

    // ---- waiting ----

    static void waitFor(Duration max, String what, Supplier<Boolean> done) {
        waitFor(max, () -> what, done);
    }

    static void waitFor(Duration max, Supplier<String> what, Supplier<Boolean> done) {
        Instant end = Instant.now().plus(max);
        while (!done.get()) {
            if (Instant.now().isAfter(end)) {
                throw new AssertionError("timed out after " + max + " waiting for " + what.get());
            }
            pause(Duration.ofMillis(250));
        }
    }

    static void pause(Duration d) {
        try {
            Thread.sleep(d);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** Machine-readable result line the driver script copies into its summary. */
    /** Polls holds until one is created (201); anything else keeps it polling until the deadline. */
    static Response waitForHold(Chaos c, String token, String show, List<String> seats, Duration max) {
        Response[] last = new Response[1];
        waitFor(max, () -> "a hold on " + show + " " + seats + ", last: " + last[0], () -> {
            try {
                last[0] = c.holdResponse(token, show, seats);
            } catch (UncheckedIOException e) {
                return false;
            }
            return last[0].status() == 201;
        });
        return last[0];
    }

    /** Polls until Seat gives a definite answer (not 429, not 503, not unreachable): the refusal or the hold. */
    static Response waitForRefusalOrHold(Chaos c, String token, String show, List<String> seats, Duration max) {
        Response[] last = new Response[1];
        waitFor(max, () -> "a definite answer for a hold on " + show + " " + seats + ", last: " + last[0], () -> {
            try {
                last[0] = c.holdResponse(token, show, seats);
            } catch (UncheckedIOException e) {
                return false;
            }
            // 429 and 503 are not an answer; ACTIVE_HOLD_EXISTS is a hold of the user's own that outlived the booking it
            // belonged to while Redis was away, which Seat's repair sweep removes shortly after Redis is back
            return last[0].status() != 429 && last[0].status() != 503
                    && !"ACTIVE_HOLD_EXISTS".equals(last[0].text("code"));
        });
        return last[0];
    }

    static void report(String line) {
        System.out.println("[CHAOS] " + line);
    }

    static String lower(String s) {
        return s.toLowerCase(Locale.ROOT);
    }
}
