package dev.seatflow.payment.testsupport;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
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
import dev.seatflow.events.Actor;
import dev.seatflow.events.Envelope;
import dev.seatflow.payment.PaymentApplication;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

/**
 * One throwaway Postgres (the Compose role script on an empty database) and a JWKS endpoint per test JVM, and
 * the real Payment application on top. Kafka is absent: listeners and the relay are off, and tests feed the
 * consumer records by hand.
 */
public final class PaymentStack {

    public static final String PASSWORD = "it-only-password";
    private static final Path ROLES = Path.of("../../deploy/compose/postgres/init/01-roles-and-schemas.sh");
    private static final String ISSUER = "http://issuer.test/realms/seatflow";
    private static final ObjectMapper JSON = new ObjectMapper().registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    public static final PostgreSQLContainer POSTGRES = postgres();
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

    private PaymentStack() {
    }

    private static PostgreSQLContainer postgres() {
        PostgreSQLContainer container = new PostgreSQLContainer("postgres:16.4")
                .withCopyFileToContainer(MountableFile.forHostPath(ROLES, 0755),
                        "/docker-entrypoint-initdb.d/01-roles-and-schemas.sh")
                .withEnv("KEYCLOAK_DB_PASSWORD", PASSWORD);
        for (String service : List.of("SEAT", "BOOKING", "PAYMENT", "CATALOG", "AUDIT", "NOTIFICATION")) {
            container.withEnv(service + "_OWNER_PASSWORD", PASSWORD);
            container.withEnv(service + "_APP_PASSWORD", PASSWORD);
        }
        container.start();
        return container;
    }

    public static ConfigurableApplicationContext start() {
        return start(new String[0]);
    }

    /** Starts the application; later arguments win, so {@code extra} can override any default below. */
    public static ConfigurableApplicationContext start(String... extra) {
        String database = "jdbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getMappedPort(5432)
                + "/" + POSTGRES.getDatabaseName();
        List<String> args = new java.util.ArrayList<>(List.of(
                "--server.port=0",
                "--PAYMENT_DB_URL=" + database, "--PAYMENT_DB_PASSWORD=" + PASSWORD,
                "--PAYMENT_MIGRATE_DB_URL=" + database, "--PAYMENT_MIGRATE_DB_PASSWORD=" + PASSWORD,
                "--KAFKA_BROKERS=127.0.0.1:1",
                "--spring.kafka.listener.auto-startup=false", "--seatflow.outbox.relay.enabled=false",
                "--KEYCLOAK_ISSUER=" + ISSUER,
                "--KEYCLOAK_JWKS_URL=http://127.0.0.1:" + JWKS.getAddress().getPort() + "/jwks"));
        // a repeated argument would be joined into "a,b" by Spring: drop the default it replaces
        for (String argument : extra) {
            String name = argument.substring(0, argument.indexOf('=') + 1);
            args.removeIf(existing -> existing.startsWith(name));
            args.add(argument);
        }
        return new SpringApplicationBuilder(PaymentApplication.class).run(args.toArray(new String[0]));
    }

    /** A signed token: {@code azp} is the calling client, {@code roles} the realm roles. */
    public static String token(String azp, String... roles) {
        return token(Instant.now(), azp, roles);
    }

    /** The same token from a sign-in ten minutes ago: too old for a sensitive admin action. */
    public static String staleToken(String azp, String... roles) {
        return token(Instant.now().minusSeconds(600), azp, roles);
    }

    private static String token(Instant signedIn, String azp, String[] roles) {
        try {
            JWTClaimsSet claims = new JWTClaimsSet.Builder().issuer(ISSUER).audience("seatflow-api")
                    .subject("caller").jwtID(UUID.randomUUID().toString()).claim("azp", azp)
                    .issueTime(Date.from(Instant.now().minusSeconds(5)))
                    .expirationTime(Date.from(Instant.now().plusSeconds(300)))
                    .claim("realm_access", Map.of("roles", List.of(roles))).claim("auth_time", signedIn.getEpochSecond())
                    .build();
            SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(KEY.getKeyID()).build(), claims);
            jwt.sign(new RSASSASigner(KEY));
            return jwt.serialize();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public record Reply(int status, String body, String type) {
    }

    public static Reply call(ConfigurableApplicationContext app, String method, String path, String token,
                             String idempotencyKey, String body) throws Exception {
        String port = app.getEnvironment().getProperty("local.server.port");
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(20)).header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json");
        if (idempotencyKey != null) {
            request.header("Idempotency-Key", idempotencyKey);
        }
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body));
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpResponse<String> response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
            return new Reply(response.statusCode(), response.body(), "");
        }
    }

    /** A booking.events record as Kafka would deliver it. */
    public static ConsumerRecord<String, byte[]> bookingEvent(String type, UUID eventId, UUID bookingId,
                                                              String payloadJson) {
        try {
            Envelope envelope = new Envelope(eventId.toString(), type, 1, "booking-service", Instant.now(),
                    bookingId.toString(), 1, new Actor("booking-service", "system"), "corr-" + eventId,
                    "cause-" + eventId, "trace" + eventId.toString().replace("-", ""), JSON.readTree(payloadJson));
            return new ConsumerRecord<>("booking.events", 0, 0L, bookingId.toString(),
                    JSON.writeValueAsBytes(envelope));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
