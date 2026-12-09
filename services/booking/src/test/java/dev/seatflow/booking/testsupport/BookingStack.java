package dev.seatflow.booking.testsupport;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import dev.seatflow.booking.BookingApplication;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

/**
 * A throwaway Postgres with the Compose roles and schemas, a JWKS endpoint, and the real Booking application on it
 * (no Kafka; the relay and listeners are off). Tokens are signed with the JWKS key, so the real resource server
 * validates them.
 */
public final class BookingStack {

    public static final String PASSWORD = "it-only-password";
    private static final Path ROLES = Path.of("../../deploy/compose/postgres/init/01-roles-and-schemas.sh");
    private static final String ISSUER = "http://issuer.test/realms/seatflow";
    private static final RSAKey KEY;
    private static final HttpServer JWKS;

    static {
        try {
            KEY = new RSAKeyGenerator(2048).keyID("rsa-1").keyUse(KeyUse.SIGNATURE).generate();
            byte[] jwks = new JWKSet(KEY.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
            JWKS = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            JWKS.createContext("/jwks", exchange -> {
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, jwks.length);
                exchange.getResponseBody().write(jwks);
                exchange.close();
            });
            JWKS.start();
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private BookingStack() {
    }

    public static PostgreSQLContainer postgres() {
        PostgreSQLContainer container = new PostgreSQLContainer("postgres:16.4")
                .withCopyFileToContainer(MountableFile.forHostPath(ROLES, 0755),
                        "/docker-entrypoint-initdb.d/01-roles-and-schemas.sh")
                .withEnv("KEYCLOAK_DB_PASSWORD", PASSWORD);
        for (String service : List.of("SEAT", "BOOKING", "PAYMENT", "CATALOG", "AUDIT", "NOTIFICATION")) {
            container.withEnv(service + "_OWNER_PASSWORD", PASSWORD);
            container.withEnv(service + "_APP_PASSWORD", PASSWORD);
        }
        return container;
    }

    public static ConfigurableApplicationContext start(PostgreSQLContainer postgres) {
        return start(postgres, new String[0]);
    }

    /** Later arguments win, so {@code extra} can override any default below. */
    public static ConfigurableApplicationContext start(PostgreSQLContainer postgres, String... extra) {
        String database = "jdbc:postgresql://" + postgres.getHost() + ":" + postgres.getMappedPort(5432)
                + "/" + postgres.getDatabaseName();
        List<String> args = new ArrayList<>(List.of(
                "--server.port=0",
                "--BOOKING_DB_URL=" + database,
                "--BOOKING_DB_PASSWORD=" + PASSWORD,
                "--BOOKING_MIGRATE_DB_URL=" + database,
                "--BOOKING_MIGRATE_DB_PASSWORD=" + PASSWORD,
                // the saga sweep and the inline reserve are off unless a test turns them on, so a test drives them
                "--booking.saga.sweep.enabled=false", "--booking.saga.inline-budget=0s",
                "--KAFKA_BROKERS=127.0.0.1:1",
                "--TICKET_KEYS_JSON_B64=" + TicketKeys.singleKeyRing(),
                "--spring.kafka.listener.auto-startup=false", "--seatflow.outbox.relay.enabled=false",
                "--KEYCLOAK_ISSUER=" + ISSUER,
                "--KEYCLOAK_JWKS_URL=http://127.0.0.1:" + JWKS.getAddress().getPort() + "/jwks"));
        // a repeated key would be merged by Spring into a list ("0s,3s"), so an extra argument replaces its default
        for (String override : extra) {
            String key = override.contains("=") ? override.substring(0, override.indexOf('=') + 1) : override;
            args.removeIf(arg -> arg.startsWith(key));
        }
        args.addAll(List.of(extra));
        return new SpringApplicationBuilder(BookingApplication.class).run(args.toArray(new String[0]));
    }

    /** A signed end-user token: {@code sub} is the user, {@code roles} the realm roles. */
    public static String token(String sub, String... roles) {
        return token(sub, Map.of(), roles);
    }

    public static String token(String sub, Map<String, Object> claims, String... roles) {
        try {
            JWTClaimsSet.Builder builder = new JWTClaimsSet.Builder().issuer(ISSUER).audience("seatflow-api")
                    .subject(sub).jwtID(UUID.randomUUID().toString())
                    .issueTime(Date.from(Instant.now().minusSeconds(5)))
                    .expirationTime(Date.from(Instant.now().plusSeconds(300)))
                    .claim("realm_access", Map.of("roles", List.of(roles)));
            claims.forEach(builder::claim);
            SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(KEY.getKeyID()).build(),
                    builder.build());
            jwt.sign(new RSASSASigner(KEY));
            return jwt.serialize();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public record Reply(int status, String body) {
    }

    public static Reply call(ConfigurableApplicationContext app, String method, String path, String token,
            String idempotencyKey, String body) throws Exception {
        String port = app.getEnvironment().getProperty("local.server.port");
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(30)).header("Content-Type", "application/json");
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        if (idempotencyKey != null) {
            request.header("Idempotency-Key", idempotencyKey);
        }
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body));
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpResponse<String> response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
            return new Reply(response.statusCode(), response.body());
        }
    }
}
