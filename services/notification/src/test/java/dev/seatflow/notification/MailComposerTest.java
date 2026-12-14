package dev.seatflow.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.client.j2se.BufferedImageLuminanceSource;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import jakarta.mail.Message.RecipientType;
import jakarta.mail.Multipart;
import jakarta.mail.Part;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class MailComposerTest {

    private static final String NAME = "Alice Example";
    private static final String ADDRESS = "alice@example.test";
    // the shape of a real token: v1.<ticketId>.<kid>.<86 characters of Ed25519 signature>
    private static final String TOKEN_1 = "v1.6f1c3a2e-8d4b-4c19-9a77-2b5e0f9d1c34.k2026a." + "Ab-_".repeat(21) + "Cd";
    private static final String TOKEN_2 = "v1.0b9e7d61-33aa-4f0c-bb12-91c4de57a8f0.k2026a." + "Zy_-".repeat(21) + "Xw";

    private final MailComposer composer = new MailComposer("tickets@seatflow.local", false);

    private static BookingContext booking(String name, String email, List<BookingContext.Ticket> tickets) {
        return new BookingContext(UUID.randomUUID(), "CONFIRMED", name, email, "show-1",
                Instant.parse("2026-12-20T13:30:00Z"), "Asia/Kolkata",
                List.of(new BookingContext.Seat("A1", "GOLD"), new BookingContext.Seat("B1", "SILVER")), 40000, 30000L,
                10000L, tickets);
    }

    private static List<BookingContext.Ticket> twoTickets() {
        return List.of(new BookingContext.Ticket(UUID.randomUUID(), "A1", TOKEN_1),
                new BookingContext.Ticket(UUID.randomUUID(), "B1", TOKEN_2));
    }

    private MimeMessage compose(NotificationKind kind, BookingContext booking) {
        MimeMessage message = new MimeMessage((Session) null);
        composer.compose(message, kind, booking);
        return message;
    }

    /** The message as it goes over the wire and is read back. */
    private static MimeMessage wire(MimeMessage message) throws Exception {
        var out = new ByteArrayOutputStream();
        message.writeTo(out);
        return new MimeMessage((Session) null, new ByteArrayInputStream(out.toByteArray()));
    }

    private static void parts(Part part, List<Part> leaves) throws Exception {
        if (part.getContent() instanceof Multipart multipart) {
            for (int i = 0; i < multipart.getCount(); i++) {
                parts(multipart.getBodyPart(i), leaves);
            }
        } else {
            leaves.add(part);
        }
    }

    private static List<Part> parts(MimeMessage message) throws Exception {
        List<Part> leaves = new ArrayList<>();
        parts(message, leaves);
        return leaves;
    }

    private static String text(MimeMessage message) throws Exception {
        for (Part part : parts(message)) {
            if (part.isMimeType("text/plain")) {
                return ((String) part.getContent()).replace("\r\n", "\n");
            }
        }
        throw new AssertionError("no text part");
    }

    private static String decode(Part png) throws Exception {
        try (InputStream in = png.getInputStream()) {
            var image = ImageIO.read(in);
            return new QRCodeReader()
                    .decode(new BinaryBitmap(new HybridBinarizer(new BufferedImageLuminanceSource(image)))).getText();
        }
    }

    @Test
    void aConfirmationHasOnePngPerTicketThatDecodesToExactlyTheToken(CapturedOutput output) throws Exception {
        MimeMessage mail = wire(compose(NotificationKind.CONFIRMED, booking(NAME, ADDRESS, twoTickets())));

        List<Part> pngs = parts(mail).stream().filter(p -> {
            try {
                return p.isMimeType("image/png");
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }).toList();
        assertThat(pngs).hasSize(2);
        assertThat(pngs.get(0).getFileName()).isEqualTo("ticket-A1.png");
        assertThat(pngs.get(1).getFileName()).isEqualTo("ticket-B1.png");
        assertThat(decode(pngs.get(0))).isEqualTo(TOKEN_1);
        assertThat(decode(pngs.get(1))).isEqualTo(TOKEN_2);

        assertThat(mail.getRecipients(RecipientType.TO)).hasSize(1);
        assertThat(mail.getRecipients(RecipientType.TO)[0].toString()).isEqualTo(ADDRESS);
        assertThat(mail.getSubject()).isEqualTo("SeatFlow: your tickets");
        assertThat(text(mail)).contains("Hello Alice Example,", "A1 (GOLD), B1 (SILVER)", "INR 400.00",
                "20 Dec 2026, 19:00 IST").doesNotContain(TOKEN_1).doesNotContain(TOKEN_2);
        assertThat(output.getAll()).doesNotContain(ADDRESS).doesNotContain(NAME).doesNotContain(TOKEN_1);
    }

    @Test
    void onlyAConfirmationCarriesTicketsAndTheRefundAmountsAreStated() throws Exception {
        for (NotificationKind kind : NotificationKind.values()) {
            if (kind == NotificationKind.CONFIRMED) {
                continue;
            }
            // even if tickets were handed over by mistake, no other mail attaches them
            MimeMessage mail = wire(compose(kind, booking(NAME, ADDRESS, twoTickets())));
            assertThat(parts(mail)).as(kind.name()).hasSize(1);
            assertThat(mail.getSubject()).as(kind.name()).startsWith("SeatFlow: ").doesNotContain("Alice");
        }
        assertThat(text(wire(compose(NotificationKind.CANCELLED, booking(NAME, ADDRESS, List.of())))))
                .contains("INR 300.00", "INR 100.00");
        assertThat(MailComposer.money(5)).isEqualTo("INR 0.05");
    }

    @Test
    void aConfirmationWithoutTicketsIsNeverWritten() {
        assertThatThrownBy(() -> compose(NotificationKind.CONFIRMED, booking(NAME, ADDRESS, List.of())))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void anAddressThatCouldInjectHeadersOrRecipientsIsRefusedWithoutQuotingIt() {
        for (String bad : new String[] {null, "", "alice", "alice@example.test\r\nBcc: mallory@evil.test",
                "alice@example.test\nBcc: mallory@evil.test", "alice@example.test\r", " alice@example.test",
                "alice@example.test, mallory@evil.test", "Mallory <mallory@evil.test>", "\"a b\"@example.test",
                "alice@example.test;mallory@evil.test", "a".repeat(250) + "@example.test", "alice..x@example.test"}) {
            assertThatThrownBy(() -> compose(NotificationKind.FAILED, booking(NAME, bad, List.of())))
                    .as(String.valueOf(bad))
                    .isInstanceOf(UndeliverableException.class)
                    .hasMessage("no usable recipient address")
                    .hasNoCause();
        }
    }

    @Test
    void aNameWithLineBreaksIsNotUsedAndAddsNoHeader() throws Exception {
        for (String bad : new String[] {"Eve\r\nBcc: mallory@evil.test", "Eve\nSubject: x", "Eve x", "Eve\u0000"}) {
            MimeMessage mail = wire(compose(NotificationKind.FAILED, booking(bad, ADDRESS, List.of())));
            assertThat(mail.getHeader("Bcc")).isNull();
            assertThat(mail.getSubject()).isEqualTo("SeatFlow: your booking did not go through");
            assertThat(mail.getRecipients(RecipientType.TO)).hasSize(1);
            assertThat(text(mail)).startsWith("Hello,\n").doesNotContain("Eve").doesNotContain("mallory");
            assertThat(Collections.list(mail.getAllHeaderLines())).noneMatch(h -> h.contains("mallory"));
        }
    }

    @Test
    void realDeliveryNeverMailsAReservedTestDomain() {
        var real = new MailComposer("SeatFlow <sender@gmail.com>", true);
        for (String address : List.of("customer1@seatflow.local", "u1@loadtest.invalid", "a@b.test", "a@example.com",
                "a@mail.example.org", "a@x.example", "a@localhost")) {
            assertThatThrownBy(() -> real.compose(new MimeMessage((Session) null), NotificationKind.FAILED,
                    booking(NAME, address, List.of()))).as(address).isInstanceOf(UndeliverableException.class);
        }
        assertThatCode(() -> real.compose(new MimeMessage((Session) null), NotificationKind.FAILED,
                booking(NAME, "someone@gmail.com", List.of()))).doesNotThrowAnyException();
    }

    @Test
    void noRecordOfAContextNamesTheCustomerOrShowsAToken() {
        BookingContext booking = booking(NAME, ADDRESS, twoTickets());
        assertThat(booking.toString() + booking.tickets()).doesNotContain(ADDRESS).doesNotContain(NAME)
                .doesNotContain(TOKEN_1).doesNotContain(TOKEN_2);
    }
}
