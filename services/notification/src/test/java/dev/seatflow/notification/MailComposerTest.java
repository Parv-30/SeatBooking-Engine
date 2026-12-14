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
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimePart;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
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
        return booking(name, email, "The Long Night", "Orion Cinemas, Indiranagar", "Screen 2", tickets);
    }

    private static BookingContext booking(String name, String email, String movie, String venue, String screen,
            List<BookingContext.Ticket> tickets) {
        return new BookingContext(UUID.randomUUID(), "CONFIRMED", name, email, "show-1",
                Instant.parse("2026-12-20T13:30:00Z"), "Asia/Kolkata", movie, venue, screen,
                List.of(new BookingContext.Seat("A1", "GOLD"), new BookingContext.Seat("B1", "SILVER")), 40000, 30000L,
                10000L, false, tickets);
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

    private static String html(MimeMessage message) throws Exception {
        for (Part part : parts(message)) {
            if (part.isMimeType("text/html")) {
                return (String) part.getContent();
            }
        }
        throw new AssertionError("no html part");
    }

    private static List<Part> images(MimeMessage message) throws Exception {
        List<Part> images = new ArrayList<>();
        for (Part part : parts(message)) {
            if (part.isMimeType("image/png")) {
                images.add(part);
            }
        }
        return images;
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

        List<Part> pngs = images(mail);
        assertThat(pngs).hasSize(2);
        assertThat(pngs.get(0).getFileName()).isEqualTo("ticket-A1.png");
        assertThat(pngs.get(1).getFileName()).isEqualTo("ticket-B1.png");
        assertThat(decode(pngs.get(0))).isEqualTo(TOKEN_1);
        assertThat(decode(pngs.get(1))).isEqualTo(TOKEN_2);

        assertThat(mail.getRecipients(RecipientType.TO)).hasSize(1);
        assertThat(mail.getRecipients(RecipientType.TO)[0].toString()).isEqualTo(ADDRESS);
        assertThat(mail.getSubject()).isEqualTo("SeatFlow: your tickets for The Long Night");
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
            assertThat(parts(mail)).as(kind.name()).hasSize(2);
            assertThat(images(mail)).as(kind.name()).isEmpty();
            assertThat(mail.getSubject()).as(kind.name()).startsWith("SeatFlow: ").doesNotContain("Alice");
        }
        assertThat(text(wire(compose(NotificationKind.CANCELLED, booking(NAME, ADDRESS, List.of())))))
                .contains("INR 300.00", "INR 100.00");
        assertThat(MailComposer.money(5)).isEqualTo("INR 0.05");
    }

    private static BookingContext offShow(Long refund, Long fee) {
        return new BookingContext(UUID.randomUUID(), "CANCELLED", NAME, ADDRESS, "show-1",
                Instant.parse("2026-12-20T13:30:00Z"), "Asia/Kolkata", "The Long Night", "Orion Cinemas", "Screen 2",
                List.of(new BookingContext.Seat("A1", "GOLD")), 40000, refund, fee, true, List.of());
    }

    @Test
    void aShowCancelSaysSoAndNamesNoFee() throws Exception {
        MimeMessage mail = wire(compose(NotificationKind.CANCELLED, offShow(40000L, 0L)));
        String body = "The show was cancelled and your tickets are no longer valid. "
                + "The full amount of %s goes back to your card.";
        assertThat(text(mail)).contains(body.formatted("INR 400.00")).doesNotContain("fee", "INR 0.00");
        assertThat(html(mail)).contains(body.formatted("\u20b9400.00"), "The show was cancelled.")
                .doesNotContain("Cancellation fee", "\u20b90.00");
        assertThat(mail.getSubject()).isEqualTo("SeatFlow: your booking for The Long Night: the show was cancelled");
        assertThat(html(wire(compose(NotificationKind.REFUND_SETTLED, offShow(40000L, 0L)))))
                .doesNotContain("Cancellation fee");

        for (NotificationKind kind : List.of(NotificationKind.FAILED, NotificationKind.EXPIRED,
                NotificationKind.COMPENSATING)) {
            MimeMessage none = wire(compose(kind, offShow(null, null)));
            assertThat(text(none)).as(kind.name()).contains("The show was cancelled, so no ticket was issued. "
                    + "Any amount that was charged is returned to your card in full.");
            assertThat(html(none)).as(kind.name()).contains("The show was cancelled.");
            assertThat(none.getSubject()).as(kind.name()).endsWith("the show was cancelled");
        }
    }

    @Test
    void aCustomersOwnCancelWithAFeeKeepsItsWordsOnACancelledShow() throws Exception {
        MimeMessage mail = wire(compose(NotificationKind.CANCELLED, offShow(30000L, 10000L)));
        assertThat(text(mail)).contains("Your booking is cancelled and its tickets are no longer valid.",
                "the cancellation fee is INR 100.00").doesNotContain("show was cancelled");
        assertThat(html(mail)).contains("Cancellation fee", "Booking cancelled.");
        assertThat(mail.getSubject()).isEqualTo("SeatFlow: your booking for The Long Night is cancelled");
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
            assertThat(mail.getSubject()).isEqualTo("SeatFlow: your booking for The Long Night did not go through");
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
    void theTicketMailReadsLikeATicketAndShowsEachQrInPlace() throws Exception {
        BookingContext booking = booking(NAME, ADDRESS, twoTickets());
        MimeMessage mail = wire(compose(NotificationKind.CONFIRMED, booking));
        String html = html(mail);

        assertThat(html).contains("The Long Night", "Orion Cinemas, Indiranagar", "Screen 2", "Sunday 20 December 2026",
                "19:00", "IST", "A1", "B1", "GOLD", "SILVER", "\u20b9400.00", booking.bookingId().toString(),
                "Hello Alice Example,");
        assertThat(html).containsSubsequence("Ticket 1 of 2", "Seat A1", "Ticket 2 of 2", "Seat B1");
        assertThat(text(mail)).contains("The Long Night", "Orion Cinemas, Indiranagar", "Screen 2",
                "Booking: " + booking.bookingId(), "A1 (GOLD), B1 (SILVER)", "INR 400.00");

        List<Part> pngs = images(mail);
        for (int i = 0; i < pngs.size(); i++) {
            String id = ((MimePart) pngs.get(i)).getContentID();
            assertThat(pngs.get(i).getDisposition()).isEqualTo(Part.INLINE);
            assertThat(id).startsWith("<").endsWith(">");
            assertThat(html).contains("src=\"cid:" + id.substring(1, id.length() - 1) + "\"");
        }
        assertThat(html).contains("alt=\"QR code for seat A1\"", "alt=\"QR code for seat B1\"");
        assertThat(html).doesNotContain(TOKEN_1).doesNotContain(TOKEN_2);
        // nothing to block, run or clip: no script, no style sheet, no remote resource, under Gmail's 102 KB
        assertThat(html).doesNotContain("<script").doesNotContain("<style").doesNotContain("<link")
                .doesNotContain("http://").doesNotContain("https://");
        assertThat(html.getBytes(StandardCharsets.UTF_8).length).isLessThan(100_000);
    }

    @Test
    void everyMailHasBothBodiesAndItsOwnHeadline() throws Exception {
        List<String> headlines = new ArrayList<>();
        for (NotificationKind kind : NotificationKind.values()) {
            BookingContext booking = booking(NAME, ADDRESS, twoTickets());
            MimeMessage mail = wire(compose(kind, booking));
            String html = html(mail);
            assertThat(mail.getContentType()).as(kind.name()).startsWith("multipart/");
            assertThat(html).as(kind.name()).startsWith("<!DOCTYPE html>").contains("The Long Night",
                    booking.bookingId().toString()).doesNotContain("<script").doesNotContain("null");
            assertThat(text(mail)).as(kind.name()).contains("The Long Night", booking.bookingId().toString())
                    .doesNotContain("<").doesNotContain("null");
            headlines.add(html.substring(html.indexOf("<h1"), html.indexOf("</h1>")));
        }
        assertThat(headlines).doesNotHaveDuplicates().hasSize(NotificationKind.values().length);
        assertThat(html(wire(compose(NotificationKind.CANCELLED, booking(NAME, ADDRESS, List.of())))))
                .contains("\u20b9400.00", "\u20b9300.00", "\u20b9100.00");
    }

    @Test
    void everyDynamicValueIsEscapedInTheHtml() throws Exception {
        String hostile = "<img src=x onerror=a()>&\"'";
        BookingContext booking = new BookingContext(UUID.randomUUID(), "CONFIRMED", hostile, ADDRESS, "show-1",
                Instant.parse("2026-12-20T13:30:00Z"), "Asia/Kolkata", hostile, hostile, hostile,
                List.of(new BookingContext.Seat(hostile, hostile)), 40000, null, null, false,
                List.of(new BookingContext.Ticket(UUID.randomUUID(), hostile, TOKEN_1)));
        for (NotificationKind kind : NotificationKind.values()) {
            String html = html(wire(compose(kind, booking)));
            assertThat(html).as(kind.name()).doesNotContain("<img src=x").doesNotContain("onerror=a()>")
                    .contains("&lt;img src=x onerror=a()&gt;&amp;&quot;&#39;");
        }
    }

    @Test
    void aBookingWithoutShowNamesStillMakesACompleteMail() throws Exception {
        // bookings made before the names were recorded, and unusable names, are left out
        for (String name : new String[] {null, "", "  ", "Two\r\nlines", "x".repeat(201)}) {
            MimeMessage mail = wire(compose(NotificationKind.CONFIRMED,
                    booking(NAME, ADDRESS, name, name, name, twoTickets())));
            assertThat(html(mail)).doesNotContain("null").doesNotContain("Two").doesNotContain("xxxxxxxxxx")
                    .contains("Your show", "Seat A1", "Sunday 20 December 2026");
            assertThat(text(mail)).doesNotContain("null").doesNotContain("Two").contains("Show: show-1",
                    "A1 (GOLD), B1 (SILVER)");
            assertThat(images(mail)).hasSize(2);
        }
    }

    @Test
    void bookingsAnswerCarriesTheShowNamesWhenItHasThem() {
        UUID id = UUID.randomUUID();
        String base = "{\"bookingId\":\"" + id + "\",\"status\":\"CONFIRMED\",\"showId\":\"s\","
                + "\"showStartsAt\":\"2026-12-20T13:30:00Z\",\"amountPaise\":1,\"seats\":[],\"tickets\":[]";
        BookingContext named = BookingClient.parse(id, (base
                + ",\"movieTitle\":\"M\",\"venueName\":\"V\",\"screenName\":\"S\"}")
                .getBytes(StandardCharsets.UTF_8));
        assertThat(List.of(named.movieTitle(), named.venueName(), named.screenName())).containsExactly("M", "V", "S");
        BookingContext bare = BookingClient.parse(id, (base + "}").getBytes(StandardCharsets.UTF_8));
        assertThat(bare.movieTitle()).isNull();
        assertThat(bare.venueName()).isNull();
        assertThat(bare.screenName()).isNull();
    }

    @Test
    void everyMailIsSentBySeatFlowAndSaysWhy() throws Exception {
        for (String from : List.of("tickets@seatflow.local", "Somebody Else <sender@gmail.com>")) {
            var composer = new MailComposer(from, false);
            for (NotificationKind kind : NotificationKind.values()) {
                MimeMessage message = new MimeMessage((Session) null);
                composer.compose(message, kind, booking(NAME, ADDRESS, twoTickets()));
                MimeMessage mail = wire(message);
                var sender = (InternetAddress) mail.getFrom()[0];
                assertThat(sender.getPersonal()).isEqualTo("SeatFlow");
                assertThat(sender.getAddress()).isIn("tickets@seatflow.local", "sender@gmail.com");
                for (String body : List.of(html(mail), text(mail))) {
                    assertThat(body).as(kind.name()).contains("Sent by SeatFlow",
                            "because a booking was made with this address", "demo project",
                            "no real payment is taken");
                }
            }
        }
    }

    @Test
    void theSubjectNamesTheMovieOnlyWhenItCanSafely() throws Exception {
        for (NotificationKind kind : NotificationKind.values()) {
            assertThat(wire(compose(kind, booking(NAME, ADDRESS, twoTickets()))).getSubject()).as(kind.name())
                    .startsWith("SeatFlow: ").contains("The Long Night");
            for (String movie : new String[] {null, "  ", "Film\r\nBcc: mallory@evil.test"}) {
                MimeMessage mail = wire(compose(kind,
                        booking(NAME, ADDRESS, movie, "Orion", "Screen 2", twoTickets())));
                assertThat(mail.getSubject()).as(kind.name()).startsWith("SeatFlow: ").doesNotContain("Film")
                        .doesNotContain("null");
                assertThat(mail.getHeader("Bcc")).isNull();
            }
        }
        String longTitle = "A".repeat(150);
        assertThat(wire(compose(NotificationKind.CONFIRMED,
                booking(NAME, ADDRESS, longTitle, "Orion", "Screen 2", twoTickets()))).getSubject())
                .hasSizeLessThan(120).endsWith("...");
    }

    @Test
    void noRecordOfAContextNamesTheCustomerOrShowsAToken() {
        BookingContext booking = booking(NAME, ADDRESS, twoTickets());
        assertThat(booking.toString() + booking.tickets()).doesNotContain(ADDRESS).doesNotContain(NAME)
                .doesNotContain(TOKEN_1).doesNotContain(TOKEN_2);
    }
}
