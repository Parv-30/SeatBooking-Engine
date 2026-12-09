package dev.seatflow.platform.admin;

import static dev.seatflow.platform.testsupport.TestWebApp.send;
import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.platform.testsupport.MessagingSupport;
import dev.seatflow.platform.testsupport.TestIssuer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Denied and failed admin actions end up in the outbox, whatever happens to the business transaction. */
class AdminGuardIT {

    @SpringBootConfiguration
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.kafka.autoconfigure.KafkaAutoConfiguration")
    @Import(Endpoints.class)
    static class App {}

    @RestController
    static class Endpoints {
        private final AdminGuard guard;
        private final JdbcTemplate jdbc;
        private final TransactionTemplate tx;

        Endpoints(AdminGuard guard, JdbcTemplate jdbc, PlatformTransactionManager transactions) {
            this.guard = guard;
            this.jdbc = jdbc;
            this.tx = new TransactionTemplate(transactions);
        }

        @GetMapping("/admin/v1/bookings/{id}")
        Map<String, String> read(@PathVariable("id") String id) {
            return Map.of("ok", id);
        }

        @PostMapping("/admin/v1/bookings/{id}/cancel")
        Map<String, String> cancel(@PathVariable("id") String id, Authentication auth) {
            return guard.run(auth, "CancelBooking", id, "CUSTOMER_REQUEST", () -> tx.execute(status -> {
                jdbc.update("INSERT INTO probe (id) VALUES (?)", id);
                throw new ApiException(409, "X");
            }));
        }

        @PostMapping("/admin/v1/bookings/{id}/crash")
        Map<String, String> crash(@PathVariable("id") String id, Authentication auth) {
            return guard.run(auth, "CrashBooking", id, null, () -> {
                throw new IllegalStateException("secret-detail");
            });
        }

        @PostMapping("/admin/v1/bookings/{id}/in-tx")
        Map<String, String> inTransaction(@PathVariable("id") String id, Authentication auth) {
            // Wrong on purpose: the guard inside an open transaction.
            return tx.execute(status -> guard.run(auth, "InTx", id, null, () -> Map.of("ok", id)));
        }

        @PostMapping("/admin/v1/bookings/{id}/ok")
        Map<String, String> ok(@PathVariable("id") String id, Authentication auth) {
            return guard.run(auth, "OkBooking", id, null, () -> Map.of("ok", id));
        }
    }

    private static final PostgreSQLContainer POSTGRES = MessagingSupport.postgres();
    private static TestIssuer issuer;
    private static ConfigurableApplicationContext app;
    private static JdbcTemplate jdbc;

    @BeforeAll
    static void start() {
        POSTGRES.start();
        MessagingSupport.createSchema(POSTGRES);
        issuer = new TestIssuer();
        var args = new ArrayList<String>();
        args.add("--server.port=0");
        String url = POSTGRES.getJdbcUrl();
        args.add("--spring.datasource.url=" + url + (url.contains("?") ? "&" : "?")
                + "connectTimeout=2&socketTimeout=2");
        args.add("--spring.datasource.username=" + POSTGRES.getUsername());
        args.add("--spring.datasource.password=" + POSTGRES.getPassword());
        args.add("--spring.datasource.hikari.connection-timeout=1000");
        args.add("--seatflow.messaging.producer=booking-service");
        for (String property : issuer.securityProperties()) {
            args.add("--" + property);
        }
        app = new SpringApplicationBuilder(App.class).run(args.toArray(String[]::new));
        jdbc = app.getBean(JdbcTemplate.class);
        jdbc.execute("CREATE TABLE probe (id text PRIMARY KEY)");
    }

    @AfterAll
    static void stop() {
        app.close();
        issuer.close();
        POSTGRES.stop();
    }

    @BeforeEach
    void clean() {
        MessagingSupport.truncate(jdbc);
        jdbc.execute("TRUNCATE probe");
    }

    private static com.fasterxml.jackson.databind.JsonNode onlyEvent() {
        List<String> bodies = jdbc.queryForList("SELECT body::text FROM outbox", String.class);
        assertThat(bodies).hasSize(1);
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().readTree(bodies.get(0));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static java.net.http.HttpResponse<String> call(String method, String path, String token) {
        return send(app, method, path, null, "Authorization", "Bearer " + token);
    }

    @Test
    void aCustomerOnAnAdminRouteGets403AndOneDeniedEvent() {
        UUID booking = UUID.randomUUID();
        var response = call("GET", "/admin/v1/bookings/" + booking, issuer.token("customer"));

        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(response.body()).isEqualTo("{\"code\":\"FORBIDDEN\",\"message\":\"access denied\"}");
        var event = onlyEvent();
        assertThat(event.get("type").asText()).isEqualTo("AdminActionDenied");
        assertThat(event.get("aggregateId").asText()).isEqualTo(booking.toString());
        assertThat(event.get("actor").get("id").asText()).isEqualTo("user-1");
        assertThat(event.get("actor").get("role").asText()).isEqualTo("customer");
        assertThat(event.get("payload").get("action").asText()).isEqualTo("GET /admin/v1/bookings/{id}");
        assertThat(event.get("payload").get("targetId").asText()).isEqualTo(booking.toString());
        assertThat(event.get("payload").get("resultCode").asText()).isEqualTo("FORBIDDEN");
        assertThat(event.get("payload").has("reasonCode")).isFalse();
        assertThat(jdbc.queryForObject("SELECT topic || '/' || key FROM outbox", String.class))
                .isEqualTo("admin.actions/" + booking);
    }

    @Test
    void aHeadRequestIsDeniedAndAuditedToo() {
        var response = call("HEAD", "/admin/v1/bookings/" + UUID.randomUUID(), issuer.token("support"));

        assertThat(response.statusCode()).isEqualTo(403);
        var event = onlyEvent();
        assertThat(event.get("payload").get("action").asText()).isEqualTo("HEAD /admin/v1/bookings/{id}");
        assertThat(event.get("actor").get("role").asText()).isEqualTo("support");
    }

    @Test
    void aPathWithoutAnIdIsItsOwnTarget() {
        assertThat(call("GET", "/admin/v1/refund-policy", issuer.token()).statusCode()).isEqualTo(403);

        var event = onlyEvent();
        assertThat(event.get("payload").get("targetId").asText()).isEqualTo("/admin/v1/refund-policy");
        assertThat(event.get("payload").get("action").asText()).isEqualTo("GET /admin/v1/refund-policy");
        assertThat(event.get("actor").get("role").asText()).isEqualTo("system");
    }

    @Test
    void anUnavailableOutboxStillAnswers403() {
        jdbc.execute("ALTER TABLE outbox RENAME TO outbox_off");
        try {
            var response = call("GET", "/admin/v1/bookings/" + UUID.randomUUID(), issuer.token("customer"));
            assertThat(response.statusCode()).isEqualTo(403);
            assertThat(response.body()).isEqualTo("{\"code\":\"FORBIDDEN\",\"message\":\"access denied\"}");
        } finally {
            jdbc.execute("ALTER TABLE outbox_off RENAME TO outbox");
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox", Long.class)).isZero();
    }

    @Test
    void anAdminSucceedingWritesNoGuardEvent() {
        var response = call("POST", "/admin/v1/bookings/b-1/ok", issuer.token("admin"));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox", Long.class)).isZero();
    }

    @Test
    void theGuardRefusesToRunInsideATransaction() {
        var response = call("POST", "/admin/v1/bookings/b-3/in-tx", issuer.token("admin"));

        // Fails fast with a generic 500, no lock wait and no event.
        assertThat(response.statusCode()).isEqualTo(500);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox", Long.class)).isZero();
    }

    @Test
    void theEnvelopeIsCompleteAndRepeatedDenialsAreSequenced() throws Exception {
        UUID booking = UUID.randomUUID();
        for (int i = 0; i < 2; i++) {
            assertThat(call("GET", "/admin/v1/bookings/" + booking + "?email=a@b.test", issuer.token("customer"))
                    .statusCode()).isEqualTo(403);
        }

        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        List<String> bodies = jdbc.queryForList("SELECT body::text FROM outbox ORDER BY id", String.class);
        assertThat(bodies).hasSize(2);
        for (int i = 0; i < 2; i++) {
            var event = mapper.readTree(bodies.get(i));
            assertThat(UUID.fromString(event.get("eventId").asText())).isNotNull();
            assertThat(event.get("producer").asText()).isEqualTo("booking-service");
            assertThat(event.get("version").asInt()).isEqualTo(1);
            assertThat(event.get("aggregateSeq").asLong()).isEqualTo(i + 1);
            assertThat(event.get("correlationId").asText()).isNotBlank();
            assertThat(event.get("traceId").asText()).matches("[0-9a-f]{32}");
            assertThat(event.get("occurredAt").asText()).isNotBlank();
            // The query string never reaches the record.
            assertThat(event.toString()).doesNotContain("a@b.test");
        }
    }

    @Test
    void anApiExceptionRollsBackAndIsAuditedOnce() {
        var response = call("POST", "/admin/v1/bookings/b-1/cancel", issuer.token("admin"));

        assertThat(response.statusCode()).isEqualTo(409);
        assertThat(response.body()).isEqualTo("{\"code\":\"X\",\"message\":\"Conflict\"}");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM probe", Long.class)).isZero();
        var event = onlyEvent();
        assertThat(event.get("type").asText()).isEqualTo("AdminActionFailed");
        assertThat(event.get("actor").get("role").asText()).isEqualTo("admin");
        assertThat(event.get("payload").get("action").asText()).isEqualTo("CancelBooking");
        assertThat(event.get("payload").get("targetId").asText()).isEqualTo("b-1");
        assertThat(event.get("payload").get("resultCode").asText()).isEqualTo("X");
        assertThat(event.get("payload").get("reasonCode").asText()).isEqualTo("CUSTOMER_REQUEST");
    }

    @Test
    void anUnexpectedFailureIsAuditedAsInternalWithoutItsMessage() {
        var response = call("POST", "/admin/v1/bookings/b-2/crash", issuer.token("admin"));

        assertThat(response.statusCode()).isEqualTo(500);
        var event = onlyEvent();
        assertThat(event.get("payload").get("resultCode").asText()).isEqualTo("INTERNAL");
        assertThat(event.toString()).doesNotContain("secret-detail");
    }
}
