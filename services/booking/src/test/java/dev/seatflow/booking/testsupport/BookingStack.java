package dev.seatflow.booking.testsupport;

import dev.seatflow.booking.BookingApplication;
import java.nio.file.Path;
import java.util.List;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

/** A throwaway Postgres with the Compose roles and schemas, and the real Booking application on it (no Kafka, no Keycloak). */
public final class BookingStack {

    public static final String PASSWORD = "it-only-password";
    private static final Path ROLES = Path.of("../../deploy/compose/postgres/init/01-roles-and-schemas.sh");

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
        String database = "jdbc:postgresql://" + postgres.getHost() + ":" + postgres.getMappedPort(5432)
                + "/" + postgres.getDatabaseName();
        return new SpringApplicationBuilder(BookingApplication.class).run(
                "--server.port=0",
                "--BOOKING_DB_URL=" + database,
                "--BOOKING_DB_PASSWORD=" + PASSWORD,
                "--BOOKING_MIGRATE_DB_URL=" + database,
                "--BOOKING_MIGRATE_DB_PASSWORD=" + PASSWORD,
                "--KAFKA_BROKERS=127.0.0.1:1",
                "--KEYCLOAK_ISSUER=http://127.0.0.1:1/realms/seatflow",
                "--KEYCLOAK_JWKS_URL=http://127.0.0.1:1/certs");
    }
}
