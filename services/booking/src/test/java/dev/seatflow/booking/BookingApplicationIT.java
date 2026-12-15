package dev.seatflow.booking;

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
class BookingApplicationIT {

    private static final String SERVICE = "booking";
    private static final String OTHER_SERVICE = "payment";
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
        return new SpringApplicationBuilder(BookingApplication.class).run(
                "--server.port=0",
                prefix + "_DB_URL=" + database,
                prefix + "_DB_PASSWORD=" + PASSWORD,
                prefix + "_MIGRATE_DB_URL=" + database,
                prefix + "_MIGRATE_DB_PASSWORD=" + PASSWORD,
                "--KAFKA_BROKERS=127.0.0.1:1",
                "--TICKET_KEYS_JSON_B64=" + dev.seatflow.booking.testsupport.TicketKeys.singleKeyRing(),
                "--KEYCLOAK_ISSUER=http://127.0.0.1:1/realms/seatflow",
                "--KEYCLOAK_JWKS_URL=http://127.0.0.1:1/certs");
    }

    @Test
    void migrationsApplyAsOwnerAndASecondStartChangesNothing() throws SQLException {
        start().close();
        List<String> history = history();
        assertThat(history).hasSize(10);
        assertThat(history.get(0)).startsWith("1|messaging|true|");
        assertThat(history.get(1)).startsWith("2|protect schema history|true|");
        assertThat(history.get(2)).startsWith("3|booking|true|");
        assertThat(history.get(3)).startsWith("4|booking policy ref|true|");
        assertThat(history.get(4)).startsWith("5|one live ticket per seat|true|");
        assertThat(history.get(5)).startsWith("6|sweep state|true|");
        assertThat(history.get(6)).startsWith("7|refund obligation sweep|true|");
        assertThat(history.get(7)).startsWith("8|outbox traceparent|true|");
        assertThat(history.get(8)).startsWith("9|booking show labels|true|");
        assertThat(history.get(9)).startsWith("10|cancelled show|true|");
        assertThat(asAdmin("SELECT tablename || ':' || tableowner FROM pg_tables WHERE schemaname = '"
                + SERVICE + "' ORDER BY tablename"))
                .containsExactly(
                        "aggregate_seq:" + SERVICE + "_owner",
                        "booking:" + SERVICE + "_owner",
                        "booking_seat:" + SERVICE + "_owner",
                        "cancelled_show:" + SERVICE + "_owner",
                        "flyway_schema_history:" + SERVICE + "_owner",
                        "outbox:" + SERVICE + "_owner",
                        "processed_event:" + SERVICE + "_owner",
                        "saga_state:" + SERVICE + "_owner",
                        "sweep_state:" + SERVICE + "_owner",
                        "ticket:" + SERVICE + "_owner");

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
