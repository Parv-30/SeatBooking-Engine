package dev.seatflow.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.actuate.endpoint.web.PathMappedEndpoints;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

/** The real application against a real Postgres. Kafka and Keycloak are deliberately absent. */
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class PaymentApplicationIT {

    private static final String SERVICE = "payment";
    private static final String OTHER_SERVICE = "booking";
    private static final int POOL_SIZE = 20;
    private static final String PASSWORD = "it-only-password";

    /** The role and grant script of the Compose stack, run on an empty database. */
    private static final Path ROLES = Path.of("../../deploy/compose/postgres/init/01-roles-and-schemas.sh");

    @Container
    static final PostgreSQLContainer POSTGRES = postgres();

    private static PostgreSQLContainer postgres() {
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

    private static ConfigurableApplicationContext start() {
        String database = "jdbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getMappedPort(5432)
                + "/" + POSTGRES.getDatabaseName();
        String prefix = "--" + SERVICE.toUpperCase(Locale.ROOT);
        // Nothing listens on port 1.
        return new SpringApplicationBuilder(PaymentApplication.class).run(
                "--server.port=0",
                prefix + "_DB_URL=" + database,
                prefix + "_DB_PASSWORD=" + PASSWORD,
                prefix + "_MIGRATE_DB_URL=" + database,
                prefix + "_MIGRATE_DB_PASSWORD=" + PASSWORD,
                "--KAFKA_BROKERS=127.0.0.1:1",
                "--KEYCLOAK_ISSUER=http://127.0.0.1:1/realms/seatflow",
                "--KEYCLOAK_JWKS_URL=http://127.0.0.1:1/certs");
    }

    @Test
    void migrationsApplyAsOwnerAndASecondStartChangesNothing() throws SQLException {
        start().close();
        List<String> history = history();
        assertThat(history).hasSize(6);
        assertThat(history.get(0)).startsWith("1|messaging|true|");
        assertThat(history.get(1)).startsWith("2|protect schema history|true|");
        assertThat(history.get(2)).startsWith("3|payment|true|");
        assertThat(history.get(3)).startsWith("4|refund slow alert|true|");
        assertThat(history.get(4)).startsWith("5|refund retry key|true|");
        assertThat(history.get(5)).startsWith("6|outbox traceparent|true|");
        assertThat(asAdmin("SELECT tablename || ':' || tableowner FROM pg_tables WHERE schemaname = '"
                + SERVICE + "' ORDER BY tablename"))
                .containsExactly(
                        "admin_request:" + SERVICE + "_owner",
                        "aggregate_seq:" + SERVICE + "_owner",
                        "booking_flag:" + SERVICE + "_owner",
                        "flyway_schema_history:" + SERVICE + "_owner",
                        "outbox:" + SERVICE + "_owner",
                        "payment:" + SERVICE + "_owner",
                        "processed_event:" + SERVICE + "_owner",
                        "refund:" + SERVICE + "_owner",
                        "refund_policy:" + SERVICE + "_owner",
                        "webhook_quarantine:" + SERVICE + "_owner");

        start().close();
        assertThat(history()).isEqualTo(history);
    }

    @Test
    void runsAsTheAppRoleConfinedToItsOwnSchema() {
        try (ConfigurableApplicationContext app = start()) {
            JdbcTemplate jdbc = app.getBean(JdbcTemplate.class);
            assertThat(jdbc.queryForObject("SELECT current_user", String.class)).isEqualTo(SERVICE + "_app");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox", Integer.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM processed_event", Integer.class)).isZero();
            assertThatThrownBy(() -> jdbc.execute("CREATE TABLE not_allowed (id int)"))
                    .hasStackTraceContaining("permission denied");
            assertThatThrownBy(() -> jdbc.execute("SELECT * FROM " + OTHER_SERVICE + ".outbox"))
                    .hasStackTraceContaining("permission denied");
        }
    }

    @Test
    void paymentSchemaEnforcesItsInvariantsForTheAppRole() {
        try (ConfigurableApplicationContext app = start()) {
            JdbcTemplate jdbc = app.getBean(JdbcTemplate.class);
            String pay = "INSERT INTO payment (payment_id, booking_id, user_id, amount_paise, pay_by, status, "
                    + "correlation_id, trace_id, %s) VALUES (gen_random_uuid(), %s, 'u', %s, now(), 'INITIATED', 'c', 't', %s)";
            String booking = "'" + java.util.UUID.randomUUID() + "'";
            jdbc.execute(String.format(pay, "refunded_paise", booking, "1000", "1000"));
            // one payment per booking, positive amount, refunds never above the payment
            assertThatThrownBy(() -> jdbc.execute(String.format(pay, "refunded_paise", booking, "1000", "0")))
                    .hasStackTraceContaining("duplicate key");
            String other = "'" + java.util.UUID.randomUUID() + "'";
            assertThatThrownBy(() -> jdbc.execute(String.format(pay, "refunded_paise", other, "0", "0")))
                    .hasStackTraceContaining("check constraint");
            assertThatThrownBy(() -> jdbc.execute(String.format(pay, "refunded_paise", other, "1000", "1001")))
                    .hasStackTraceContaining("check constraint");
            assertThatThrownBy(() -> jdbc.execute(
                    "UPDATE payment SET refund_reserved_paise = 1 WHERE booking_id = " + booking))
                    .hasStackTraceContaining("check constraint");
            assertThatThrownBy(() -> jdbc.execute(
                    "UPDATE payment SET posted_paise = 900 WHERE booking_id = " + booking))
                    .hasStackTraceContaining("check constraint");

            // exactly one active policy, the seeded default
            assertThat(jdbc.queryForObject(
                    "SELECT count(*) FROM refund_policy WHERE active AND version = 1 AND created_by = 'system'",
                    Integer.class)).isEqualTo(1);
            assertThatThrownBy(() -> jdbc.execute("INSERT INTO refund_policy VALUES (gen_random_uuid(), 2, '[]', "
                    + "true, 'x', now())")).hasStackTraceContaining("one_active_policy");
            assertThat(jdbc.queryForObject("SELECT jsonb_array_length(slabs) FROM refund_policy", Integer.class))
                    .isEqualTo(3);

            // refund: one per booking, unique reference, bound to a payment
            String refund = "INSERT INTO refund (refund_id, payment_id, booking_id, reference, amount_paise, trigger, "
                    + "status) SELECT gen_random_uuid(), payment_id, booking_id, '%s', 10, 'CANCEL', 'REQUESTED' "
                    + "FROM payment WHERE booking_id = " + booking;
            jdbc.execute(String.format(refund, "refund:a"));
            assertThatThrownBy(() -> jdbc.execute(String.format(refund, "refund:b")))
                    .hasStackTraceContaining("duplicate key");

            // M4: the reference is unique on its own (a second booking, same reference)
            String otherBooking = "'" + java.util.UUID.randomUUID() + "'";
            jdbc.execute(String.format(pay, "refunded_paise", otherBooking, "1000", "0"));
            assertThatThrownBy(() -> jdbc.execute("INSERT INTO refund (refund_id, payment_id, booking_id, reference, "
                    + "amount_paise, trigger, status) SELECT gen_random_uuid(), payment_id, booking_id, 'refund:a', 10, "
                    + "'CANCEL', 'REQUESTED' FROM payment WHERE booking_id = " + otherBooking))
                    .hasStackTraceContaining("refund_reference_key");

            // status values, refund amounts and slab are constrained
            assertThatThrownBy(() -> jdbc.execute("UPDATE payment SET status = 'SETTLD'"))
                    .hasStackTraceContaining("check constraint");
            assertThatThrownBy(() -> jdbc.execute("UPDATE refund SET status = 'DONE'"))
                    .hasStackTraceContaining("check constraint");
            for (String bad : List.of("reserved_paise = 11", "reserved_paise = -1", "fee_paise = -1",
                    "slab_percent = 101", "slab_percent = -1", "requested_paise = -1")) {
                assertThatThrownBy(() -> jdbc.execute("UPDATE refund SET " + bad)).as(bad)
                        .hasStackTraceContaining("check constraint");
            }
            jdbc.execute("UPDATE refund SET reserved_paise = 10, fee_paise = 0, slab_percent = 90");
            assertThatThrownBy(() -> jdbc.execute("UPDATE payment SET posted_paise = 0"))
                    .hasStackTraceContaining("check constraint");

            // the sweeper indexes exist
            assertThat(jdbc.queryForList("SELECT indexname FROM pg_indexes WHERE schemaname = 'payment'", String.class))
                    .contains("payment_due", "payment_lease", "payment_verify_due", "refund_due", "refund_lease",
                            "refund_payment", "webhook_quarantine_open", "one_active_policy");

            // the bigserial of the quarantine table is usable by the app role
            jdbc.execute("INSERT INTO webhook_quarantine (reason, raw_body) VALUES ('r', '{}')");
        }
    }

    @Test
    void theAppRoleCannotWriteTheMigrationHistory() {
        try (ConfigurableApplicationContext app = start()) {
            JdbcTemplate jdbc = app.getBean(JdbcTemplate.class);
            for (String write : List.of(
                    "INSERT INTO flyway_schema_history (installed_rank, description, type, script, installed_by, "
                            + "execution_time, success) VALUES (99, 'x', 'SQL', 'x', 'x', 0, true)",
                    "UPDATE flyway_schema_history SET success = false",
                    "DELETE FROM flyway_schema_history")) {
                assertThatThrownBy(() -> jdbc.execute(write)).hasStackTraceContaining("permission denied");
            }
        }
    }

    @Test
    void settingsMatchTheDeploymentRules(CapturedOutput output) {
        try (ConfigurableApplicationContext app = start()) {
            assertThat(app.getBean(HikariDataSource.class).getMaximumPoolSize()).isEqualTo(POOL_SIZE);
            assertThat(app.getEnvironment().getProperty("server.shutdown")).isEqualTo("graceful");
            assertThat(app.getBean(PathMappedEndpoints.class).getAllRootPaths())
                    .containsExactlyInAnyOrder("health", "prometheus");
            assertThat(output.getOut().lines().filter(line -> line.contains("\"message\":\"Started ")))
                    .isNotEmpty()
                    .allSatisfy(line -> assertThat(line).startsWith("{").contains("\"service\":\"" + SERVICE + "\""));
        }
    }

    @Test
    void readinessNeedsPostgresButNotKafkaOrKeycloak() throws Exception {
        try (ConfigurableApplicationContext app = start()) {
            assertThat(status(app, "/actuator/health/readiness")).isEqualTo(200);
            assertThat(status(app, "/v1/probe")).isEqualTo(401);

            asAdmin("ALTER ROLE " + SERVICE + "_app NOLOGIN");
            try {
                asAdmin("SELECT pg_terminate_backend(pid)::text FROM pg_stat_activity WHERE usename = '"
                        + SERVICE + "_app'");
                assertThat(status(app, "/actuator/health/readiness")).isEqualTo(503);
                assertThat(status(app, "/actuator/health/liveness")).isEqualTo(200);
            } finally {
                asAdmin("ALTER ROLE " + SERVICE + "_app LOGIN");
            }
        }
    }

    private static List<String> history() throws SQLException {
        return asAdmin("SELECT concat_ws('|', version, description, success::text, checksum::text, "
                + "installed_on::text) FROM " + SERVICE + ".flyway_schema_history "
                + "WHERE version IS NOT NULL ORDER BY installed_rank");
    }

    /** Runs one statement as the superuser and returns the first column of any rows. */
    private static List<String> asAdmin(String sql) throws SQLException {
        try (var connection = DriverManager.getConnection(
                        POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                var statement = connection.createStatement()) {
            var rows = new ArrayList<String>();
            if (statement.execute(sql)) {
                try (var result = statement.getResultSet()) {
                    while (result.next()) {
                        rows.add(result.getString(1));
                    }
                }
            }
            return rows;
        }
    }

    private static int status(ConfigurableApplicationContext app, String path)
            throws IOException, InterruptedException {
        String port = app.getEnvironment().getProperty("local.server.port");
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(20))
                .build();
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
        }
    }
}
