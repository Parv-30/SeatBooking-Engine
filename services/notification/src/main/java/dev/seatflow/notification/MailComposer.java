package dev.seatflow.notification;

import jakarta.activation.DataHandler;
import jakarta.mail.MessagingException;
import jakarta.mail.Part;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.util.ByteArrayDataSource;
import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Component;

/**
 * Writes one mail as plain text and HTML ({@link MailTemplate}); a confirmation also carries one QR PNG per ticket,
 * inline where the HTML shows it and named so it can be saved. Nothing of the customer's reaches a header but the
 * recipient address, which must be a single plain {@code local@domain} (no CR or LF, spaces, lists, display names or
 * quoting), so a mail cannot be injected. No message of an exception here quotes the address, the name or a token.
 */
@Component
public class MailComposer {

    private static final int MAX_ADDRESS = 254;
    private static final String SENDER_NAME = "SeatFlow";
    private static final Pattern ADDRESS = Pattern.compile(
            "[A-Za-z0-9!#$%&'*+/=?^_`{|}~-]+(?:\\.[A-Za-z0-9!#$%&'*+/=?^_`{|}~-]+)*"
                    + "@[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?)*");
    private static final Pattern UNSAFE_FILE_CHARS = Pattern.compile("[^A-Za-z0-9_-]");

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
            int mode = tickets ? MimeMessageHelper.MULTIPART_MODE_MIXED_RELATED
                    : MimeMessageHelper.MULTIPART_MODE_MIXED;
            var helper = new MimeMessageHelper(message, mode, StandardCharsets.UTF_8.name());
            var template = new MailTemplate(kind, booking);
            // whatever display name is configured, the sender reads as SeatFlow
            helper.setFrom(new InternetAddress(from).getAddress(), SENDER_NAME);
            helper.setTo(to);
            helper.setSubject(template.subject());
            helper.setText(template.text(), template.html());
            if (tickets) {
                for (int i = 0; i < booking.tickets().size(); i++) {
                    addQr(helper, i, booking.tickets().get(i));
                }
            }
            message.saveChanges();
        } catch (MessagingException | UnsupportedEncodingException e) {
            throw new IllegalStateException("mail could not be built: " + e.getClass().getSimpleName());
        }
    }

    private static void addQr(MimeMessageHelper helper, int index, BookingContext.Ticket ticket)
            throws MessagingException {
        var part = new MimeBodyPart();
        part.setDataHandler(new DataHandler(new ByteArrayDataSource(QrImage.png(ticket.token()), "image/png")));
        part.setFileName("ticket-" + UNSAFE_FILE_CHARS.matcher(ticket.seatId()).replaceAll("-") + ".png");
        part.setDisposition(Part.INLINE);
        part.setContentID("<" + MailTemplate.qrContentId(index) + ">");
        // in MIXED_RELATED mode this is the related multipart, beside the HTML that shows the image
        helper.getMimeMultipart().addBodyPart(part);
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

    static String money(long paise) {
        return String.format(Locale.ROOT, "INR %d.%02d", paise / 100, paise % 100);
    }
}
