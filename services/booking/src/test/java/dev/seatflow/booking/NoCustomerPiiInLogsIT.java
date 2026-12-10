package dev.seatflow.booking;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.booking.testsupport.BookingStack;
import dev.seatflow.booking.testsupport.CheckoutHarness;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** project-rules.md invariant 11: no name, email or card token in a log line or an event, from create to cancel. */
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class NoCustomerPiiInLogsIT {

    @Container
    static final PostgreSQLContainer POSTGRES = BookingStack.postgres();

    @Test
    void createPayAndCancelNeverNameTheCustomer(CapturedOutput output) throws Exception {
        try (CheckoutHarness h = CheckoutHarness.start(POSTGRES)) {
            // the harness creates with name "Alice Example" and email alice@example.test, and pays with this token
            UUID id = h.confirmed("hold-pii", "A1", "A2");
            assertThat(h.booking(id)).containsEntry("contact_name", "Alice Example")
                    .containsEntry("contact_email", "alice@example.test");
            h.quote(CheckoutHarness.USER, id);
            h.quote("user-mallory", id);
            h.cancel(CheckoutHarness.USER, id, UUID.randomUUID().toString(), 1);
            assertThat(h.cancel(CheckoutHarness.USER, id, UUID.randomUUID().toString(), 45000).status()).isEqualTo(202);
            h.seat.queueRelease("status:503");
            h.runner().runNow(id, CheckoutHarness.shortWait());
            h.makeDue(id);
            h.runner().runNow(id, CheckoutHarness.shortWait());
            assertThat(h.status(id)).isEqualTo("CANCELLED");
            h.jdbc.update("UPDATE booking SET updated_at = now() - interval '61 seconds' WHERE booking_id = ?", id);
            h.payment.report(id, "SETTLED", h.amount(id)).put("ledgerTransactionId", UUID.randomUUID().toString());
            h.refunds().tick();
            assertThat(h.count(id, "RefundRequested")).isEqualTo(2);

            assertThat(output.getAll()).as("the logs were captured").contains("booking moved");
            List<String> events = h.jdbc.queryForList("SELECT body::text FROM outbox", String.class);
            assertThat(events).isNotEmpty();
            for (String secret : List.of("Alice Example", "alice@example.test", "tok_0123456789abcdef")) {
                assertThat(output.getAll()).doesNotContain(secret);
                assertThat(events).noneMatch(body -> body.contains(secret));
            }
        }
    }
}
