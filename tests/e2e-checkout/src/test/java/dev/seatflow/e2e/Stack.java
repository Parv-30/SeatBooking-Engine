package dev.seatflow.e2e;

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
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * The running throwaway stack the e2e tests talk to (make test-e2e): HTTP to the services, SQL to its Postgres for
 * arranging faults, and {@code docker compose} against its own project for stopping and killing containers. It
 * refuses to start against any project not named {@code sf-e2e*}, so no test can ever touch the normal stack.
 * Secrets come from the stack's env file and are never printed.
 */
final class Stack {

    static final ObjectMapper JSON = new ObjectMapper();

    static final String CARD_OK = "4111111111111111";
    static final String CARD_DECLINE = "4000000000000002";
    static final String CARD_INSUFFICIENT = "4000000000009995";
    static final String CARD_CAPTURE_TIMEOUT_APPLIED = "4000000000000119";
    static final String CARD_CAPTURE_TIMEOUT_NOT_APPLIED = "4000000000000127";
    static final String CARD_REFUND_DECLINE = "4000000000000267";

    private static Stack instance;

    static synchronized Stack get() {
        if (instance == null) {
            instance = new Stack();
        }
        return instance;
    }

    record Response(int status, Map<String, String> headers, JsonNode body, String raw) {
        String text(String field) {
            return body.path(field).asText(null);
        }

        String header(String name) {
            return headers.get(name.toLowerCase(java.util.Locale.ROOT));
        }

        @Override
        public String toString() {
            return "HTTP " + status + " " + raw;
        }
    }

    record Hold(String showId, String holdId, long generation, long counter, List<String> seats) {
    }

    private record Token(String value, Instant refreshAt, Map<String, String> form) {
    }

    final Path root;
    private final String project;
    private final Path envFile;
    private final Path override;
    private final Map<String, String> env = new HashMap<>();
    private final Map<String, Token> tokens = new HashMap<>();
    /** Every token handed out, to its cache key: a test may keep one longer than it lives. */
    private final Map<String, String> issued = new HashMap<>();
    final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
            .version(HttpClient.Version.HTTP_1_1).build();

    private Stack() {
        root = findRoot();
        project = System.getenv("SEATFLOW_PROJECT");
        String file = System.getenv("SEATFLOW_ENV_FILE");
        String extra = System.getenv("SEATFLOW_COMPOSE_OVERRIDE");
        if (project == null || !project.startsWith("sf-e2e") || file == null || extra == null) {
            throw new IllegalStateException("run through `make test-e2e`: these tests stop and kill containers and "
                    + "only run against a throwaway sf-e2e project");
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

    String catalogUrl() {
        return url("CATALOG_HOST_PORT");
    }

    String auditUrl() {
        return url("AUDIT_HOST_PORT");
    }

    String providerUrl() {
        return url("RECONCILE_LEDGER_HOST_PORT");
    }

    // ---- HTTP ----

    /** @param body a String is sent as is, anything else as JSON; null sends no body */
    Response http(String method, String url, String bearer, Object body, Map<String, String> headers) {
        try {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(40));
            if (bearer != null) {
                request.header("Authorization", "Bearer " + current(bearer));
            }
            if (body != null) {
                request.header("Content-Type", "application/json");
            }
            headers.forEach(request::setHeader);
            request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body instanceof String s ? s : JSON.writeValueAsString(body)));
            HttpResponse<String> response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
            Map<String, String> answered = new HashMap<>();
            response.headers().map().forEach((k, v) -> answered.put(k.toLowerCase(java.util.Locale.ROOT), v.getFirst()));
            String raw = response.body();
            JsonNode json = raw.isBlank() || !raw.stripLeading().matches("(?s)[\\[{].*")
                    ? JSON.missingNode() : JSON.readTree(raw);
            return new Response(response.statusCode(), answered, json, raw);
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

    private static Map<String, String> idempotent() {
        return Map.of("Idempotency-Key", UUID.randomUUID().toString());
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
                Instant.now().plusSeconds(Math.max(5, response.body().path("expires_in").asLong() - 60)), form));
        issued.put(value, cacheKey);
        return value;
    }

    /** The live token of the same identity, for one that was handed out earlier; anything else unchanged. */
    private synchronized String current(String bearer) {
        String cacheKey = issued.get(bearer);
        return cacheKey == null ? bearer : token(cacheKey, tokens.get(cacheKey).form());
    }

    String customerToken(String user) {
        return token(user, Map.of("grant_type", "password", "client_id", "seatflow-dev-cli", "username", user,
                "password", env("DEV_USER_PASSWORD")));
    }

    /**
     * An admin's token from a real sign-in on Keycloak's login page (code flow with PKCE, as the console does). The
     * password grant carries no {@code auth_time}, and a sensitive admin action needs a sign-in of the last 5 minutes.
     */
    String adminToken() {
        try {
            String base = url("KEYCLOAK_HOST_PORT").replace("127.0.0.1", "localhost")
                    + "/realms/seatflow/protocol/openid-connect";
            String redirect = "http://localhost:5174/admin/auth/callback";
            byte[] random = new byte[32];
            new java.security.SecureRandom().nextBytes(random);
            String verifier = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
            String challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
                    java.security.MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
            HttpResponse<String> page = client.send(HttpRequest.newBuilder(URI.create(base + "/auth?client_id=seatflow-admin"
                    + "&response_type=code&scope=openid%20profile&state=e2e&code_challenge_method=S256&code_challenge="
                    + challenge + "&redirect_uri=" + URLEncoder.encode(redirect, StandardCharsets.UTF_8)))
                    .timeout(Duration.ofSeconds(20)).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(page.statusCode()).as("login page").isEqualTo(200);
            java.util.regex.Matcher form = java.util.regex.Pattern.compile("action=\"([^\"]+)\"").matcher(page.body());
            assertThat(form.find()).as("login form").isTrue();
            // the cookies are Secure, which the client would not send over http
            String cookies = String.join("; ", page.headers().allValues("set-cookie").stream()
                    .map(c -> c.substring(0, c.indexOf(';') < 0 ? c.length() : c.indexOf(';'))).toList());
            HttpResponse<String> login = client.send(HttpRequest.newBuilder(URI.create(form.group(1).replace("&amp;", "&")))
                    .timeout(Duration.ofSeconds(20)).header("Cookie", cookies)
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString("username=admin1&password="
                            + URLEncoder.encode(env("DEV_USER_PASSWORD"), StandardCharsets.UTF_8) + "&credentialId=")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(login.statusCode()).as("sign-in answers a redirect").isEqualTo(302);
            String location = login.headers().firstValue("location").orElse("");
            java.util.regex.Matcher code = java.util.regex.Pattern.compile("[?&]code=([^&]+)").matcher(location);
            assertThat(code.find()).as("authorization code in the redirect").isTrue();
            Response token = http("POST", base + "/token", null, "grant_type=authorization_code&client_id=seatflow-admin"
                    + "&code=" + code.group(1) + "&code_verifier=" + verifier + "&redirect_uri="
                    + URLEncoder.encode(redirect, StandardCharsets.UTF_8),
                    Map.of("Content-Type", "application/x-www-form-urlencoded"));
            assertThat(token.status()).as("code exchange").isEqualTo(200);
            return token.text("access_token");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    String bookingClientToken() {
        return clientToken("seatflow-booking", env("BOOKING_CLIENT_SECRET"));
    }

    private String clientToken(String client, String secret) {
        return token(client, Map.of("grant_type", "client_credentials", "client_id", client, "client_secret", secret));
    }

    static String subject(String jwt) {
        try {
            return JSON.readTree(Base64.getUrlDecoder().decode(jwt.split("\\.")[1])).path("sub").asText();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // ---- compose ----

    /** {@code docker compose} on this stack's own project; returns the output, fails on a non-zero exit. */
    String compose(String... args) {
        List<String> command = new ArrayList<>(List.of("docker", "compose",
                "-f", root.resolve("deploy/compose/docker-compose.yml").toString(), "-f", override.toString(),
                "-p", project, "--env-file", envFile.toString(), "--profile", "core", "--profile", "ledger"));
        command.addAll(Arrays.asList(args));
        try {
            Path out = Files.createTempFile("e2e-compose", ".out");
            try {
                Process process = new ProcessBuilder(command).redirectErrorStream(true)
                        .redirectOutput(out.toFile()).start();
                if (!process.waitFor(3, TimeUnit.MINUTES)) {
                    process.destroyForcibly();
                    throw new IllegalStateException("docker compose timed out: " + Arrays.toString(args));
                }
                String output = Files.readString(out, StandardCharsets.UTF_8);
                if (process.exitValue() != 0) {
                    throw new IllegalStateException("docker compose " + String.join(" ", args) + " failed: " + output);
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

    void awaitReady(String portVariable, String path) {
        waitFor(Duration.ofMinutes(2), path + " on " + portVariable, () -> {
            try {
                return http("GET", url(portVariable) + path, null, null).status() == 200;
            } catch (UncheckedIOException notYet) {
                return false;
            }
        });
    }

    void kill(String service) {
        compose("kill", service);
    }

    void startBooking() {
        compose("start", "booking");
        awaitReady("BOOKING_HOST_PORT", "/actuator/health/readiness");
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

    /** psql inside the provider's database container (it has no host port). */
    String ledgerSql(String sql) {
        return compose("exec", "-T", "ledger-postgres", "psql", "-U", "postgres", "-d", "ledger_db", "-tA",
                "-v", "ON_ERROR_STOP=1", "-c", sql).strip();
    }

    // ---- the customer's steps ----

    void seedShow(String showId, int seats) {
        compose("exec", "-T", "-e", "SEAT_DEV_SEED=1", "seat", "/seat-cli", "seed-show", "--show", showId,
                "--seats", Integer.toString(seats));
    }

    Response holdResponse(String token, String showId, List<String> seats) {
        return http("POST", seatUrl() + "/v1/shows/" + showId + "/holds", token,
                Map.of("seatIds", seats, "showVersion", 1), idempotent());
    }

    /** Arranges a hold. Seat allows a user 5 a second, which a run of quick tests with one customer can exceed. */
    Hold hold(String token, String showId, List<String> seats) {
        Response[] last = new Response[1];
        waitFor(Duration.ofSeconds(10), () -> "a hold within the rate limit, last: " + last[0], () -> {
            last[0] = holdResponse(token, showId, seats);
            return last[0].status() != 429;
        });
        Response response = last[0];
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

    /** POST /v1/bookings; returns the new booking id. */
    String book(String token, Hold hold) {
        Response response = http("POST", bookingUrl() + "/v1/bookings", token, bookingBody(hold), idempotent());
        assertThat(response.status()).as("create booking: %s", response).isEqualTo(201);
        return response.text("bookingId");
    }

    Response booking(String token, String bookingId) {
        return http("GET", bookingUrl() + "/v1/bookings/" + bookingId, token, null);
    }

    /** Waits for the booking to reach {@code status}; the last view is part of the failure message. */
    JsonNode await(String token, String bookingId, String status, Duration max) {
        Response[] last = new Response[1];
        waitFor(max, () -> "booking " + bookingId + " to be " + status + ", last: " + last[0], () -> {
            try {
                last[0] = booking(token, bookingId);
            } catch (UncheckedIOException restarting) {
                return false;
            }
            return last[0].status() == 200 && status.equals(last[0].text("status"));
        });
        return last[0].body();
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
                idempotent());
    }

    void pay(String token, String bookingId, String testCard) {
        Response response = payResponse(token, bookingId, tokenize(testCard));
        assertThat(response.status()).as("pay: %s", response).isEqualTo(202);
    }

    /** Hold, book, wait for the reservation, pay with the good test card and wait for CONFIRMED. */
    String confirmedBooking(String token, String showId, List<String> seats) {
        String bookingId = book(token, hold(token, showId, seats));
        await(token, bookingId, "AWAITING_PAYMENT", Duration.ofSeconds(30));
        pay(token, bookingId, CARD_OK);
        await(token, bookingId, "CONFIRMED", Duration.ofSeconds(60));
        return bookingId;
    }

    /** Payment's view of the booking's payment (internal API, as Booking reads it). */
    Response payment(String bookingId) {
        return http("GET", paymentUrl() + "/internal/v1/payments/by-booking/" + bookingId, bookingClientToken(), null);
    }

    Response provider(String method, String path, Object body, Map<String, String> headers) {
        return http(method, providerUrl() + path, env("PROVIDER_API_KEY"), body, headers);
    }

    /** The types of the events Payment has published about the booking. */
    List<String> paymentEvents(String bookingId) {
        return column("SELECT body->>'type' FROM payment.outbox WHERE body->'payload'->>'bookingId' = ?", bookingId);
    }

    /** The provider's own record of the booking's charge. */
    JsonNode providerPayment(String bookingId) {
        Response response = provider("GET", "/v1/payments/by-reference/" + bookingId, null, Map.of());
        assertThat(response.status()).as("provider payment: %s", response).isEqualTo(200);
        return response.body();
    }

    // ---- mail ----

    /** The messages in MailHog that name the booking. */
    List<JsonNode> mails(String bookingId) {
        Response response = http("GET", url("MAILHOG_HOST_PORT") + "/api/v2/messages?limit=250", null, null);
        assertThat(response.status()).isEqualTo(200);
        List<JsonNode> out = new ArrayList<>();
        response.body().path("items").forEach(m -> {
            if (m.path("Content").path("Body").asText().contains(bookingId)) {
                out.add(m);
            }
        });
        return out;
    }

    void awaitMails(String bookingId, int count) {
        waitFor(Duration.ofSeconds(60), () -> count + " mails about " + bookingId + ", have " + mails(bookingId).size(),
                () -> mails(bookingId).size() >= count);
        assertThat(mails(bookingId)).hasSize(count);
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
}
