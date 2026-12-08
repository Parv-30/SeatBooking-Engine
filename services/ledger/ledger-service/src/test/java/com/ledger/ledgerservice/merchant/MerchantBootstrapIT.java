package com.ledger.ledgerservice.merchant;

import com.ledger.ledgerservice.LedgerServiceApplication;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.List;

import static com.ledger.ledgerservice.merchant.MerchantTestSupport.KEY_1;
import static com.ledger.ledgerservice.merchant.MerchantTestSupport.KEY_2;
import static com.ledger.ledgerservice.merchant.MerchantTestSupport.probe;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/** Real application starts against one database, as successive deployments would be. */
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class MerchantBootstrapIT {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16.4")
            .withDatabaseName("ledger_db")
            .withUsername("ledger")
            .withPassword("ledger");

    private static final String LEGACY_WARNING = "legacy API is also on";

    JdbcTemplate jdbc;

    @BeforeEach
    void emptyDatabase() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()));
        jdbc.execute("DROP SCHEMA public CASCADE");
        jdbc.execute("CREATE SCHEMA public");
    }

    /** A null argument leaves that property unset, so only application.yml's placeholder remains. */
    private static ConfigurableApplicationContext start(String keys, String webhookValues, String webhookUrl,
                                                        String... extraArgs) {
        List<String> args = new ArrayList<>(List.of(
                "--server.port=0",
                "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(),
                "--holds.enabled=false",
                "--ledger.outbox.enabled=false",
                "--ledger.merchant.enabled=true"));
        if (keys != null) {
            args.add("--ledger.merchant.secret-keys=" + keys);
        }
        if (webhookValues != null) {
            args.add("--ledger.merchant.webhook-secrets=" + webhookValues);
        }
        if (webhookUrl != null) {
            args.add("--ledger.merchant.webhook-url=" + webhookUrl);
        }
        args.addAll(List.of(extraArgs));
        return new SpringApplicationBuilder(LedgerServiceApplication.class)
                .profiles("test")
                .run(args.toArray(String[]::new));
    }

    private static ConfigurableApplicationContext start(String keys) {
        return start(keys, MerchantTestSupport.WEBHOOK_VALUE, MerchantTestSupport.WEBHOOK_URL);
    }

    private static int status(ConfigurableApplicationContext app, String key) {
        return probe(app.getEnvironment().getRequiredProperty("local.server.port", Integer.class), key).statusCode();
    }

    private List<String> storedKeys() {
        return jdbc.queryForList("""
                SELECT key_id || ':' || merchant_id || ':' || secret_sha256 || ':' || status || ':' || created_at
                FROM merchant_api_key ORDER BY key_id""", String.class);
    }

    private String statusOf(String keyId) {
        return jdbc.queryForObject("SELECT status FROM merchant_api_key WHERE key_id = ?", String.class, keyId);
    }

    @Test
    void keysAreAddedRotatedAndRevokedAcrossStarts() {
        try (var app = start(KEY_1)) {
            assertThat(status(app, KEY_1)).isEqualTo(200);
        }
        List<String> first = storedKeys();
        assertThat(first).hasSize(1);

        try (var app = start(KEY_1)) {
            assertThat(status(app, KEY_1)).isEqualTo(200);
        }
        assertThat(storedKeys()).isEqualTo(first);

        try (var app = start(KEY_1 + "," + KEY_2)) {
            assertThat(status(app, KEY_1)).isEqualTo(200);
            assertThat(status(app, KEY_2)).isEqualTo(200);
        }

        try (var app = start(KEY_2)) {
            assertThat(status(app, KEY_1)).isEqualTo(401);
            assertThat(status(app, KEY_2)).isEqualTo(200);
        }
        assertThat(statusOf("k1")).isEqualTo("REVOKED");
        assertThat(statusOf("k2")).isEqualTo("ACTIVE");

        // A revoked id stays revoked: bringing a key back needs a new id.
        try (var app = start(KEY_1 + "," + KEY_2)) {
            assertThat(status(app, KEY_1)).isEqualTo(401);
        }
        assertThat(statusOf("k1")).isEqualTo("REVOKED");
    }

    @Test
    void aListWithNoActiveKeyStopsTheStartAndRevokesNothing() {
        start(KEY_1 + "," + KEY_2).close();
        start(KEY_1).close(); // an out-of-date replica restarts during the rotation
        List<String> before = storedKeys();

        Throwable failure = catchThrowable(() -> start(KEY_2).close());

        assertThat(failure).hasStackTraceContaining("no listed key id is active");
        assertThat(stackTrace(failure)).doesNotContain("b2".repeat(32));
        assertThat(storedKeys()).isEqualTo(before);
        assertThat(statusOf("k1")).isEqualTo("ACTIVE");
        assertThat(statusOf("k2")).isEqualTo("REVOKED");
    }

    @Test
    void aStartWithTheLegacyApiAlsoOnIsWarnedAbout(CapturedOutput output) {
        start(KEY_1, MerchantTestSupport.WEBHOOK_VALUE, MerchantTestSupport.WEBHOOK_URL,
                "--ledger.api.legacy.enabled=false").close();
        assertThat(output.getAll()).doesNotContain(LEGACY_WARNING);

        start(KEY_1).close();
        assertThat(output.getAll().lines().filter(line -> line.contains(LEGACY_WARNING)))
                .singleElement().asString().contains("WARN");
    }

    @Test
    void theMerchantRowFollowsTheConfiguredWebhookUrl() {
        start(KEY_1).close();
        start(KEY_1, MerchantTestSupport.WEBHOOK_VALUE, "http://payment:8080/v1/provider/webhooks").close();

        assertThat(jdbc.queryForList("SELECT merchant_id || ' ' || webhook_url FROM merchant", String.class))
                .containsExactly("seatflow http://payment:8080/v1/provider/webhooks");
    }

    @Test
    void aKnownIdWithAnotherSecretStopsTheStartAndChangesNothing() {
        start(KEY_1).close();
        List<String> before = storedKeys();
        String changed = "sk_test_k1_" + "ef".repeat(32);

        Throwable failure = catchThrowable(() -> start(KEY_2 + "," + changed).close());

        assertThat(failure).hasStackTraceContaining("key id k1 has a different secret");
        assertThat(stackTrace(failure)).doesNotContain("ef".repeat(32));
        assertThat(storedKeys()).isEqualTo(before);
    }

    @Test
    void badConfigurationStopsTheStartWithoutPrintingAValue() {
        String third = "sk_test_k3_" + "c3".repeat(32);
        String sameId = "sk_test_k1_" + "d4".repeat(32);
        for (String keys : new String[]{"", "sk_test_k1_" + "e5".repeat(8), "pk_test_" + "e5".repeat(32),
                KEY_1 + "," + KEY_2 + "," + third, KEY_1 + "," + sameId}) {
            Throwable failure = catchThrowable(() -> start(keys).close());
            assertThat(failure).hasStackTraceContaining("LEDGER_MERCHANT_SECRET_KEYS");
            assertThat(stackTrace(failure))
                    .doesNotContain("e5".repeat(8))
                    .doesNotContain("a1".repeat(32))
                    .doesNotContain("d4".repeat(32));
        }
        for (String values : new String[]{"", " , ", "one,two,three"}) {
            assertThat(catchThrowable(() -> start(KEY_1, values, MerchantTestSupport.WEBHOOK_URL).close()))
                    .hasStackTraceContaining("LEDGER_WEBHOOK_SECRETS");
        }
        assertThat(catchThrowable(() -> start(KEY_1, MerchantTestSupport.WEBHOOK_VALUE, " ").close()))
                .hasStackTraceContaining("LEDGER_WEBHOOK_URL");
    }

    @Test
    void anEnabledProviderHasNoFallbackForItsKeysSecretsOrUrl() {
        assertThat(catchThrowable(() -> start(null, "v", "http://x").close()))
                .hasStackTraceContaining("LEDGER_MERCHANT_SECRET_KEYS");
        assertThat(catchThrowable(() -> start(KEY_1, null, "http://x").close()))
                .hasStackTraceContaining("LEDGER_WEBHOOK_SECRETS");
        assertThat(catchThrowable(() -> start(KEY_1, "v", null).close()))
                .hasStackTraceContaining("LEDGER_WEBHOOK_URL");
    }

    private static String stackTrace(Throwable failure) {
        StringWriter text = new StringWriter();
        failure.printStackTrace(new PrintWriter(text));
        return text.toString();
    }
}
