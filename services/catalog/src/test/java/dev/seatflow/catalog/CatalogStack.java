package dev.seatflow.catalog;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

/** One Postgres with the Compose stack's roles, shared by the tests that start the application. */
final class CatalogStack {

    private static final String PASSWORD = "it-only-password";
    private static final PostgreSQLContainer POSTGRES = postgres();

    private static PostgreSQLContainer postgres() {
        PostgreSQLContainer container = new PostgreSQLContainer("postgres:16.4")
                .withCopyFileToContainer(MountableFile.forHostPath(
                                Path.of("../../deploy/compose/postgres/init/01-roles-and-schemas.sh"), 0755),
                        "/docker-entrypoint-initdb.d/01-roles-and-schemas.sh")
                .withEnv("KEYCLOAK_DB_PASSWORD", PASSWORD);
        for (String service : List.of("SEAT", "BOOKING", "PAYMENT", "CATALOG", "AUDIT", "NOTIFICATION")) {
            container.withEnv(service + "_OWNER_PASSWORD", PASSWORD);
            container.withEnv(service + "_APP_PASSWORD", PASSWORD);
        }
        container.start(); // removed by Testcontainers when the JVM exits
        return container;
    }

    private CatalogStack() {}

    /** A started application on an emptied schema; the tick is off, tests call the beans. */
    static ConfigurableApplicationContext start(String... extra) {
        List<String> args = new ArrayList<>(List.of("--KEYCLOAK_ISSUER=http://127.0.0.1:1/realms/seatflow",
                "--KEYCLOAK_JWKS_URL=http://127.0.0.1:1/certs"));
        args.addAll(List.of(extra));
        return startTrusting(args.toArray(String[]::new));
    }

    /** As {@link #start}, for a test that brings its own {@code KEYCLOAK_*} arguments. */
    static ConfigurableApplicationContext startTrusting(String... extra) {
        String db = "jdbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getMappedPort(5432) + "/"
                + POSTGRES.getDatabaseName();
        List<String> args = new ArrayList<>(List.of("--server.port=0", "--CATALOG_DB_URL=" + db,
                "--CATALOG_DB_PASSWORD=" + PASSWORD, "--CATALOG_MIGRATE_DB_URL=" + db,
                "--CATALOG_MIGRATE_DB_PASSWORD=" + PASSWORD, "--KAFKA_BROKERS=127.0.0.1:1",
                "--catalog.tick.enabled=false",
                "--seatflow.outbox.relay.enabled=false"));
        args.addAll(List.of(extra));
        ConfigurableApplicationContext app =
                new SpringApplicationBuilder(CatalogApplication.class).run(args.toArray(String[]::new));
        app.getBean(JdbcTemplate.class).execute("DELETE FROM show_price; DELETE FROM show; DELETE FROM seat_template; "
                + "DELETE FROM screen; DELETE FROM venue; DELETE FROM movie; DELETE FROM import_state; "
                + "DELETE FROM outbox; DELETE FROM aggregate_seq");
        return app;
    }
}
