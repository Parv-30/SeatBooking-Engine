package dev.seatflow.platform.admin;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.platform.testsupport.TestIssuer;
import dev.seatflow.platform.testsupport.TestWebApp;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** A web service without an outbox must say at startup that admin denials are not audited. */
class AdminWithoutOutboxTest {

    @Test
    void startupWarnsThatDenialAuditingIsOff() {
        PrintStream original = System.out;
        var captured = new ByteArrayOutputStream();
        // Spring re-initialises logging at startup, so a test appender would be dropped; read the console.
        System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try (var issuer = new TestIssuer(); var app = TestWebApp.start(new Class<?>[0], issuer.securityProperties())) {
            System.setOut(original);
            assertThat(app.getBeanNamesForType(AdminGuard.class)).isEmpty();
            assertThat(app.getBeanNamesForType(AdminDeniedAuditor.class)).isEmpty();
        } finally {
            System.setOut(original);
        }
        String console = captured.toString(StandardCharsets.UTF_8);
        assertThat(console).contains("\"level\":\"WARN\"").contains("NOT audited");
    }
}
