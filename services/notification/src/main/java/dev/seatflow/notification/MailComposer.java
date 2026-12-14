package dev.seatflow.notification;

import jakarta.mail.MessagingException;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Component;

/**
 * Writes one plain-text mail, with one QR PNG per ticket for a confirmation. Nothing of the customer's reaches a header
 * but the recipient address, which must be a single plain {@code local@domain} (no CR or LF, spaces, lists, display
 * names or quoting), so a mail cannot be injected. A name with a control or line-break character is not used. No
 * message of an exception here quotes the address, the name or a token.
 */
@Component
public class MailComposer {

    private static final int MAX_ADDRESS = 254;
    private static final int MAX_NAME = 200;
    private static final Pattern ADDRESS = Pattern.compile(
            "[A-Za-z0-9!#$%&'*+/=?^_`{|}~-]+(?:\\.[A-Za-z0-9!#$%&'*+/=?^_`{|}~-]+)*"
                    + "@[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?)*");
    private static final Pattern UNSAFE_FILE_CHARS = Pattern.compile("[^A-Za-z0-9_-]");
    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm z", Locale.ENGLISH);

    private static final Pattern RESERVED_DOMAIN = Pattern.compile(
            "(?i)(.*\\.)?(local|localhost|test|invalid|example|example\\.(com|net|org))");

    private final String from;
    private final boolean realDelivery;

    public MailComposer(@Value("${notification.mail.from:tickets@seatflow.local}") String from,
            @Value("${notification.mail.real-delivery:false}") boolean realDelivery) {
        this.from = from;
        this.realDelivery = realDelivery;
    }

    /**
     * Fills {@code message}.
     *
     * @throws UndeliverableException when there is no usable address, or a reserved test domain on real delivery
     * @throws IllegalStateException for a confirmation without tickets (never sent) or a message that cannot be built
     */
    public void compose(MimeMessage message, NotificationKind kind, BookingContext booking) {
        InternetAddress to = recipient(booking.contactEmail());
        // test accounts must never leave the machine, whatever made the booking
        if (realDelivery && RESERVED_DOMAIN.matcher(to.getAddress().substring(to.getAddress().indexOf('@') + 1)).matches()) {
            throw new UndeliverableException();
        }
        boolean tickets = kind == NotificationKind.CONFIRMED;
        if (tickets && booking.tickets().isEmpty()) {
            throw new IllegalStateException("a confirmation needs its tickets");
        }
        try {
            var helper = new MimeMessageHelper(message, tickets, StandardCharsets.UTF_8.name());
            helper.setFrom(from);
            helper.setTo(to);
            helper.setSubject(subject(kind));
            helper.setText(body(kind, booking), false);
            if (tickets) {
                for (BookingContext.Ticket ticket : booking.tickets()) {
                    helper.addAttachment("ticket-" + UNSAFE_FILE_CHARS.matcher(ticket.seatId()).replaceAll("-") + ".png",
                            new ByteArrayResource(QrImage.png(ticket.token())), "image/png");
                }
            }
            message.saveChanges();
        } catch (MessagingException e) {
            throw new IllegalStateException("mail could not be built: " + e.getClass().getSimpleName());
        }
    }

    private static InternetAddress recipient(String address) {
        if (address == null || address.length() > MAX_ADDRESS || !ADDRESS.matcher(address).matches()) {
            throw new UndeliverableException();
        }
        try {
            return new InternetAddress(address, true);
        } catch (AddressException e) {
            throw new UndeliverableException();
        }
    }

    private static String greeting(String name) {
        boolean usable = name != null && !name.isBlank() && name.length() <= MAX_NAME
                && name.codePoints().noneMatch(c -> Character.isISOControl(c) || c == 0x2028 || c == 0x2029);
        return usable ? "Hello " + name + "," : "Hello,";
    }

    private static String subject(NotificationKind kind) {
        return "SeatFlow: " + switch (kind) {
            case CONFIRMED -> "your tickets";
            case FAILED -> "your booking did not go through";
            case EXPIRED -> "your booking expired";
            case COMPENSATING -> "we could not complete your booking";
            case CANCELLED -> "your booking is cancelled";
            case REFUNDED -> "your booking has been refunded";
            case REFUND_SETTLED -> "your refund is complete";
        };
    }

    private static String body(NotificationKind kind, BookingContext b) {
        return greeting(b.contactName()) + "\n\n" + message(kind, b)
                + "\n\nBooking: " + b.bookingId()
                + "\nShow: " + b.showId()
                + "\nStarts: " + WHEN.withZone(zone(b.venueTz())).format(b.showStartsAt())
                + "\nSeats: " + String.join(", ", b.seats().stream()
                        .map(s -> s.seatId() + " (" + s.tier() + ")").toList())
                + "\nBooking amount: " + money(b.amountPaise())
                + "\n\nSeatFlow\n";
    }

    private static String message(NotificationKind kind, BookingContext b) {
        String charged = "Any amount that was charged is returned to your card in full.";
        return switch (kind) {
            case CONFIRMED -> "Your booking is confirmed. One QR code per seat is attached.";
            case FAILED -> "Your booking did not go through and no ticket was issued. " + charged;
            case EXPIRED -> "Your booking expired before it was paid and no ticket was issued. " + charged;
            case COMPENSATING -> "We could not complete your booking and no ticket is valid for it. "
                    + "Any amount you paid is being refunded to your card in full.";
            case CANCELLED -> "Your booking is cancelled and its tickets are no longer valid."
                    + (b.refundPaise() == null ? "" : " A refund of " + money(b.refundPaise()) + " goes back to your card"
                            + (b.feePaise() == null ? "." : "; the cancellation fee is " + money(b.feePaise()) + "."));
            case REFUNDED -> "Your booking has been refunded to your card.";
            case REFUND_SETTLED -> b.refundPaise() == null ? "The refund for this booking has been sent to your card."
                    : "Your refund of " + money(b.refundPaise()) + " has been sent to your card.";
        };
    }

    static String money(long paise) {
        return String.format(Locale.ROOT, "INR %d.%02d", paise / 100, paise % 100);
    }

    private static ZoneId zone(String name) {
        try {
            return name == null ? ZoneOffset.UTC : ZoneId.of(name);
        } catch (DateTimeException e) {
            return ZoneOffset.UTC;
        }
    }
}
