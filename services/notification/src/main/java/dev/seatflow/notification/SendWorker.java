package dev.seatflow.notification;

import dev.seatflow.platform.web.CorrelationFilter;
import dev.seatflow.platform.work.Backoff;
import dev.seatflow.platform.work.LeaseClaims;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.eclipse.angus.mail.smtp.SMTPAddressFailedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.slf4j.spi.LoggingEventBuilder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Sends what is owed. Each row is leased (any number of replicas), its facts are read from Booking at send time, and a
 * failure of Booking or SMTP backs the row off (500 ms doubling to 5 min) and alerts. The one thing given up is a mail
 * whose recipient the server refuses for good (550, 551 or 553 to {@code RCPT TO}, unless the answer is about the
 * sender): it becomes {@code UNDELIVERABLE}.
 * A process that dies between the SMTP accept and the {@code SENT} update sends that mail again: at least once.
 *
 * <p>Two mails are closed unsent when the booking's state shows they are not wanted: a confirmation of a booking no
 * longer {@code CONFIRMED} or whose show was cancelled, and {@code REFUND_SETTLED} of a booking the customer did not cancel (a compensation's
 * refund is announced by {@code REFUNDED}).
 *
 * <p>Logs carry ids, kinds and exception types only: a mail exception's message can quote the address.
 */
@Component
public class SendWorker {

    private static final Logger LOG = LoggerFactory.getLogger(SendWorker.class);
    private static final String TABLE = "notification";
    private static final String DUE = "status = 'PENDING' AND next_retry_at <= clock_timestamp()";
    /** RFC 5321 answers that mean this mailbox will not take mail. Others (a relay or sender problem) are retried. */
    private static final Set<Integer> NO_SUCH_RECIPIENT = Set.of(550, 551, 553);

    private final NotificationStore notifications;
    private final BookingClient bookings;
    private final MailComposer composer;
    private final JavaMailSender mail;
    private final MeterRegistry meters;
    private final LeaseClaims claims;
    private final Duration lease;
    private final int batch;
    private final int alertAfter;
    private final String owner = "notification-" + UUID.randomUUID();
    private volatile boolean stopping;

    public SendWorker(NotificationStore notifications, BookingClient bookings, MailComposer composer,
            JavaMailSender mail, MeterRegistry meters, JdbcTemplate jdbc,
            @Value("${notification.send.lease:60s}") Duration lease,
            @Value("${notification.send.batch:100}") int batch,
            @Value("${notification.send.alert-after:5}") int alertAfter) {
        this.notifications = notifications;
        this.bookings = bookings;
        this.composer = composer;
        this.mail = mail;
        this.meters = meters;
        this.claims = new LeaseClaims(jdbc);
        this.lease = lease;
        this.batch = batch;
        this.alertAfter = alertAfter;
    }

    @EventListener(ContextClosedEvent.class)
    void stop() {
        stopping = true;
    }

    /** One row at a time, so a lease only has to cover one mail. */
    @Scheduled(fixedDelayString = "${notification.send.interval-ms:5000}")
    public void tick() {
        for (int i = 0; i < batch && !stopping; i++) {
            List<UUID> claimed = claims.claim(TABLE, "id", DUE, owner, lease, 1);
            if (claimed.isEmpty()) {
                return;
            }
            notifications.pending(claimed.get(0)).ifPresent(this::handle);
        }
    }

    private void handle(NotificationStore.Pending row) {
        put(CorrelationFilter.CORRELATION_ID, row.correlationId());
        put(CorrelationFilter.TRACE_ID, row.traceId());
        try {
            send(row);
        } catch (UndeliverableException e) {
            notifications.undeliverable(row.id(), owner);
            alert(row, "undeliverable", e);
        } catch (RuntimeException e) {
            notifications.retryLater(row.id(), owner,
                    Backoff.SLOW.delay(row.retryCount(), ThreadLocalRandom.current().nextDouble()));
            meters.counter("notification_send_failures_total", "kind", row.kind().name()).increment();
            if (row.retryCount() + 1 >= alertAfter) {
                alert(row, "send_failing", e);
            } else {
                describe(row, e).log("mail not sent, will retry");
            }
        } finally {
            MDC.remove(CorrelationFilter.CORRELATION_ID);
            MDC.remove(CorrelationFilter.TRACE_ID);
        }
    }

    private void send(NotificationStore.Pending row) {
        BookingContext booking = bookings.context(row.bookingId());
        if (!wanted(row.kind(), booking.status(), booking.showCancelled())) {
            notifications.sent(row.id(), owner);
            LOG.atInfo().addKeyValue("bookingId", row.bookingId()).addKeyValue("kind", row.kind().name())
                    .log("mail no longer wanted, closed");
            return;
        }
        MimeMessage message = mail.createMimeMessage();
        composer.compose(message, row.kind(), booking);
        if (!claims.extend(TABLE, "id", row.id(), owner, lease)) {
            return; // another worker has the row now
        }
        try {
            mail.send(message);
        } catch (MailSendException e) {
            if (!recipientRefused(e)) {
                throw e;
            }
            notifications.undeliverable(row.id(), owner);
            alert(row, "recipient_rejected", e);
            return;
        }
        notifications.sent(row.id(), owner);
        meters.counter("notification_sent_total", "kind", row.kind().name()).increment();
        LOG.atInfo().addKeyValue("bookingId", row.bookingId()).addKeyValue("kind", row.kind().name()).log("mail sent");
    }

    static boolean wanted(NotificationKind kind, String status, boolean showCancelled) {
        return switch (kind) {
            // cancelled before the ticket mail went out: the cancellation mail is the one that matters now
            case CONFIRMED -> "CONFIRMED".equals(status) && !showCancelled;
            // "not cancelled" rather than "is REFUNDED": Booking may not have processed the settlement yet
            case REFUND_SETTLED -> "CANCELLATION_PENDING".equals(status) || "CANCELLED".equals(status);
            default -> true;
        };
    }

    static boolean recipientRefused(MailSendException failure) {
        for (Exception message : failure.getMessageExceptions()) {
            for (Exception next = message; next instanceof MessagingException chain; next = chain.getNextException()) {
                if (next instanceof SMTPAddressFailedException refused
                        && NO_SUCH_RECIPIENT.contains(refused.getReturnCode()) && !aboutTheSender(refused)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Gmail answers 550 for its daily limit (5.4.5) and its policy blocks (5.7.x): not a fact about the mailbox. */
    private static boolean aboutTheSender(SMTPAddressFailedException refused) {
        String answer = String.valueOf(refused.getMessage());
        return answer.contains("5.4.5") || answer.contains("5.7.");
    }

    private void alert(NotificationStore.Pending row, String type, RuntimeException e) {
        meters.counter("notification_alerts_total", "type", type).increment();
        describe(row, e).addKeyValue("alert", type).log("notification alert");
    }

    private static LoggingEventBuilder describe(NotificationStore.Pending row, RuntimeException e) {
        LoggingEventBuilder event = LOG.atWarn().addKeyValue("bookingId", row.bookingId())
                .addKeyValue("kind", row.kind().name()).addKeyValue("retryCount", row.retryCount())
                .addKeyValue("exceptionType", e.getClass().getSimpleName());
        // Booking's failures carry a fixed code; every other message is withheld
        return e instanceof BookingUnavailableException ? event.addKeyValue("code", e.getMessage()) : event;
    }

    private static void put(String key, String value) {
        if (value != null) {
            MDC.put(key, value);
        }
    }
}
