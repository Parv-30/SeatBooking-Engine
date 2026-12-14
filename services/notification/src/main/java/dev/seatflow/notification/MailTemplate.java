package dev.seatflow.notification;

import java.time.DateTimeException;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Locale;
import java.util.Objects;

/**
 * The words and the look of each mail: the plain-text body and the HTML one. The HTML is for mail clients (Gmail
 * first): tables, inline styles only, no script, style sheet, web font or remote resource, and colours that stay
 * readable when a client inverts them. Colours and shapes are the site's (web/DESIGN.md).
 *
 * <p>Every dynamic value reaches the HTML through {@link #esc}; a name with a control or line-break character, or an
 * oversized one, is not used at all.
 */
final class MailTemplate {

    private static final int MAX_LABEL = 200;
    private static final int MAX_IN_SUBJECT = 60;
    private static final String SENT_BY = "Sent by SeatFlow.";
    private static final String WHY = "You got this mail because a booking was made with this address on SeatFlow.";
    private static final String DEMO = "SeatFlow is a demo project: no real payment is taken and no money moves.";
    private static final String ONE_SEAT_EACH =
            "Keep this mail. Each QR code is one seat, so send a code only to the person using that seat.";

    private static final String PAGE = "#f1eee6";
    private static final String RAISED = "#fffdf8";
    private static final String INK = "#151311";
    private static final String PAPER = "#fcfaf5";
    private static final String MUTED = "#5b5650";
    private static final String MUTED_ON_INK = "#b8b2a8";
    private static final String TOMATO = "#ff5436";
    private static final String LIME = "#c8f23c";
    private static final String SKY = "#66c7ff";
    private static final String SUN = "#ffcf33";

    private static final String DISPLAY =
            "font-family:'Bricolage Grotesque','Helvetica Neue',Helvetica,Arial,sans-serif;font-weight:800;";
    private static final String BODY = "font-family:'Schibsted Grotesk','Helvetica Neue',Helvetica,Arial,sans-serif;";
    private static final String CAPTION =
            BODY + "font-size:12px;line-height:16px;font-weight:700;letter-spacing:1px;text-transform:uppercase;";
    private static final String TABLE =
            "<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\" "
                    + "style=\"border-collapse:separate;\">";

    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm z", Locale.ENGLISH);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEEE d MMMM yyyy", Locale.ENGLISH);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH);
    private static final DateTimeFormatter ZONE = DateTimeFormatter.ofPattern("z", Locale.ENGLISH);

    private final NotificationKind kind;
    private final BookingContext booking;
    private final ZonedDateTime starts;
    private final String name;
    private final String movie;
    private final String venue;
    private final String screen;

    MailTemplate(NotificationKind kind, BookingContext booking) {
        this.kind = kind;
        this.booking = booking;
        this.starts = booking.showStartsAt().atZone(zone(booking.venueTz()));
        this.name = usable(booking.contactName());
        this.movie = usable(booking.movieTitle());
        this.venue = usable(booking.venueName());
        this.screen = usable(booking.screenName());
    }

    /** The Content-ID of the QR image of the {@code index}th ticket, as the HTML refers to it. */
    static String qrContentId(int index) {
        return "seat-qr-" + (index + 1) + "@seatflow";
    }

    String subject() {
        String title = movie;
        if (title != null && title.codePointCount(0, title.length()) > MAX_IN_SUBJECT) {
            title = title.substring(0, title.offsetByCodePoints(0, MAX_IN_SUBJECT)).stripTrailing() + "...";
        }
        String of = title == null ? "" : " for " + title;
        if (offShow()) {
            return "SeatFlow: your booking" + of + ": the show was cancelled";
        }
        return "SeatFlow: " + switch (kind) {
            case CONFIRMED -> "your tickets" + of;
            case FAILED -> "your booking" + of + " did not go through";
            case EXPIRED -> "your booking" + of + " expired";
            case COMPENSATING -> "we could not complete your booking" + of;
            case CANCELLED -> "your booking" + of + " is cancelled";
            case REFUNDED -> "your booking" + of + " has been refunded";
            case REFUND_SETTLED -> "your refund" + of + " is complete";
        };
    }

    // ---- plain text ----

    String text() {
        StringBuilder out = new StringBuilder(greeting()).append("\n\n").append(message(true)).append('\n');
        out.append('\n').append(movie == null ? "Show: " + booking.showId() : "Movie: " + movie);
        if (venue != null) {
            out.append("\nVenue: ").append(venue);
        }
        if (screen != null) {
            out.append("\nScreen: ").append(screen);
        }
        out.append("\nStarts: ").append(WHEN.format(starts));
        out.append("\nSeats: ").append(String.join(", ",
                booking.seats().stream().map(s -> s.seatId() + " (" + s.tier() + ")").toList()));
        out.append("\nBooking amount: ").append(MailComposer.money(booking.amountPaise()));
        out.append("\nBooking: ").append(booking.bookingId());
        out.append("\n\n-- \n").append(SENT_BY).append('\n');
        if (kind == NotificationKind.CONFIRMED) {
            out.append(ONE_SEAT_EACH).append('\n');
        }
        return out.append(WHY).append('\n').append(DEMO).append('\n').toString();
    }

    private String greeting() {
        return name == null ? "Hello," : "Hello " + name + ",";
    }

    /**
     * The cancelled show is why this mail is written. A customer's own cancel that cost a fee stays their own cancel,
     * and the two refund mails keep their words.
     */
    private boolean offShow() {
        return booking.showCancelled() && switch (kind) {
            case CANCELLED -> fullRefund();
            case FAILED, EXPIRED, COMPENSATING -> true;
            case CONFIRMED, REFUNDED, REFUND_SETTLED -> false;
        };
    }

    private boolean fullRefund() {
        return booking.refundPaise() != null && Long.valueOf(0).equals(booking.feePaise());
    }

    private String message(boolean plain) {
        String charged = "Any amount that was charged is returned to your card in full.";
        Long refund = booking.refundPaise();
        Long fee = booking.feePaise();
        if (offShow()) {
            return kind == NotificationKind.CANCELLED
                    ? "The show was cancelled and your tickets are no longer valid. The full amount of "
                            + amount(refund, plain) + " goes back to your card."
                    : "The show was cancelled, so no ticket was issued. "
                            + "Any amount that was charged is returned to your card in full.";
        }
        return switch (kind) {
            case CONFIRMED -> "Your booking is confirmed. "
                    + (plain ? "One QR code per seat is attached." : "Each seat has its own QR code below.");
            case FAILED -> "Your booking did not go through and no ticket was issued. " + charged;
            case EXPIRED -> "Your booking expired before it was paid and no ticket was issued. " + charged;
            case COMPENSATING -> "We could not complete your booking and no ticket is valid for it. "
                    + "Any amount you paid is being refunded to your card in full.";
            case CANCELLED -> "Your booking is cancelled and its tickets are no longer valid."
                    + (refund == null ? "" : " A refund of " + amount(refund, plain) + " goes back to your card"
                            + (fee == null ? "." : "; the cancellation fee is " + amount(fee, plain) + "."));
            case REFUNDED -> "Your booking has been refunded to your card.";
            case REFUND_SETTLED -> refund == null ? "The refund for this booking has been sent to your card."
                    : "Your refund of " + amount(refund, plain) + " has been sent to your card.";
        };
    }

    // ---- HTML ----

    String html() {
        StringBuilder out = new StringBuilder(8192);
        out.append("<!DOCTYPE html>\n<html lang=\"en\"><head><meta charset=\"utf-8\">")
                .append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
                .append("<meta name=\"color-scheme\" content=\"light\">")
                .append("<meta name=\"supported-color-schemes\" content=\"light\">")
                .append("<title>SeatFlow</title></head>\n<body style=\"margin:0;padding:0;background-color:")
                .append(PAGE).append(";\">\n")
                // the line a mail list shows beside the subject
                .append("<div style=\"display:none;max-height:0;overflow:hidden;mso-hide:all;\">").append(esc(preview()))
                .append("</div>\n").append(TABLE).append("<tr><td align=\"center\" bgcolor=\"").append(PAGE)
                .append("\" style=\"padding:24px 12px 40px;background-color:").append(PAGE).append(";\">\n")
                .append("<table role=\"presentation\" width=\"600\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\" ")
                .append("style=\"width:100%;max-width:600px;border-collapse:separate;text-align:left;\">\n");
        wordmark(out);
        hero(out);
        gap(out, 16);
        if (kind == NotificationKind.CONFIRMED) {
            admission(out);
            for (int i = 0; i < booking.tickets().size(); i++) {
                gap(out, 16);
                stub(out, i);
            }
        } else {
            receipt(out);
        }
        footer(out);
        return out.append("</table>\n</td></tr></table>\n</body></html>\n").toString();
    }

    private String preview() {
        String seats = String.join(", ", booking.seats().stream().map(BookingContext.Seat::seatId).toList());
        return headline() + " " + (movie == null ? "" : movie + ", ") + WHEN.format(starts)
                + (seats.isEmpty() ? "" : ", seats " + seats);
    }

    private String headline() {
        if (offShow()) {
            return "The show was cancelled.";
        }
        return switch (kind) {
            case CONFIRMED -> "You are in.";
            case FAILED -> "That did not go through.";
            case EXPIRED -> "Your booking timed out.";
            case COMPENSATING -> "We could not finish your booking.";
            case CANCELLED -> "Booking cancelled.";
            case REFUNDED -> "Money back.";
            case REFUND_SETTLED -> "Refund sent.";
        };
    }

    private String accent() {
        return switch (kind) {
            case CONFIRMED, REFUND_SETTLED -> LIME;
            case FAILED -> TOMATO;
            case EXPIRED, COMPENSATING -> SUN;
            case CANCELLED, REFUNDED -> SKY;
        };
    }

    /** The sender's name at the head of every mail. */
    private void wordmark(StringBuilder out) {
        out.append("<tr><td style=\"padding:0 4px 16px;\">").append(TABLE).append("<tr><td valign=\"middle\">")
                .append("<table role=\"presentation\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\"><tr>")
                .append("<td style=\"padding-right:10px;\">");
        mark(out);
        out.append("</td><td style=\"").append(DISPLAY).append("font-size:28px;line-height:30px;color:").append(INK)
                .append(";\">SeatFlow</td></tr></table></td><td align=\"right\" valign=\"middle\" style=\"")
                .append(CAPTION).append("color:").append(MUTED).append(";\">").append(about())
                .append("</td></tr></table></td></tr>\n");
    }

    private String about() {
        return switch (kind) {
            case CONFIRMED -> "Your tickets";
            case FAILED, EXPIRED, COMPENSATING, CANCELLED -> "Booking update";
            case REFUNDED, REFUND_SETTLED -> "Your refund";
        };
    }

    /** The mark of the site's nav, drawn with cells: tomato leaf, sky dot, lime half round. */
    private static void mark(StringBuilder out) {
        out.append("<table role=\"presentation\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\" ")
                .append("style=\"border-collapse:separate;\"><tr>");
        shape(out, 12, 12, TOMATO, "9px 2px 2px 2px");
        out.append("<td width=\"2\"></td>");
        shape(out, 12, 12, SKY, "6px");
        out.append("</tr><tr><td colspan=\"3\" height=\"2\" style=\"font-size:0;line-height:0;\">&nbsp;</td></tr>")
                .append("<tr><td colspan=\"3\" width=\"26\" height=\"11\" bgcolor=\"").append(LIME)
                .append("\" style=\"font-size:0;line-height:0;border-radius:2px 2px 13px 13px;background-color:")
                .append(LIME).append(";\">&nbsp;</td></tr></table>");
    }

    private static void shape(StringBuilder out, int width, int height, String colour, String radius) {
        out.append("<td width=\"").append(width).append("\" height=\"").append(height).append("\" bgcolor=\"")
                .append(colour).append("\" style=\"font-size:0;line-height:0;border-radius:").append(radius)
                .append(";background-color:").append(colour).append(";\">&nbsp;</td>");
    }

    private void hero(StringBuilder out) {
        open(out, accent(), "32px 32px 32px 8px", "28px 28px 30px");
        out.append("<p style=\"margin:0 0 10px;").append(BODY).append("font-size:16px;line-height:22px;color:")
                .append(INK).append(";\">").append(esc(greeting())).append("</p>")
                .append("<h1 style=\"margin:0 0 12px;").append(DISPLAY)
                .append("font-size:44px;line-height:46px;letter-spacing:-1px;color:").append(INK).append(";\">")
                .append(esc(headline())).append("</h1>")
                .append("<p style=\"margin:0;").append(BODY).append("font-size:17px;line-height:26px;color:")
                .append(INK).append(";\">").append(esc(message(false))).append("</p>");
        close(out);
    }

    /** The cinema ticket: what is on, where, when, which seats, what was paid. */
    private void admission(StringBuilder out) {
        card(out);
        out.append("<tr><td bgcolor=\"").append(INK).append("\" style=\"padding:26px 28px 8px;background-color:")
                .append(INK).append(";border-radius:20px 20px 0 0;\">")
                .append(TABLE).append("<tr><td valign=\"middle\" style=\"").append(CAPTION).append("color:")
                .append(LIME).append(";\">SeatFlow cinema ticket &middot; Admit ").append(booking.tickets().size())
                .append("</td><td width=\"26\" align=\"right\" valign=\"middle\">");
        mark(out);
        out.append("</td></tr></table>")
                .append("<div style=\"padding-top:8px;").append(DISPLAY)
                .append("font-size:36px;line-height:39px;letter-spacing:-0.5px;word-break:break-word;color:")
                .append(PAPER).append(";\">").append(esc(movie == null ? "Your show" : movie)).append("</div>");
        if (venue != null) {
            out.append("<div style=\"padding-top:6px;").append(BODY).append("font-size:16px;line-height:23px;color:")
                    .append(MUTED_ON_INK).append(";\">").append(esc(venue)).append("</div>");
        }
        out.append("</td></tr>\n<tr><td bgcolor=\"").append(INK).append("\" style=\"padding:14px 28px 0;")
                .append("background-color:").append(INK).append(";\">");
        // inline blocks, so a narrow screen wraps a whole field instead of breaking its value
        field(out, "Date", esc(DAY.format(starts)));
        field(out, "Time", esc(TIME.format(starts)) + " <span style=\"font-size:13px;color:" + MUTED_ON_INK + ";\">"
                + esc(ZONE.format(starts)) + "</span>");
        if (screen != null) {
            field(out, "Screen", esc(screen));
        }
        out.append("</td></tr>\n<tr><td bgcolor=\"").append(INK).append("\" style=\"padding:4px 28px 0;")
                .append("background-color:").append(INK).append(";\">")
                .append("<div style=\"").append(CAPTION).append("padding-bottom:6px;color:").append(MUTED_ON_INK)
                .append(";\">Seats</div>");
        chips(out);
        out.append("</td></tr>\n");
        perforation(out, INK, MUTED);
        out.append("<tr><td bgcolor=\"").append(INK).append("\" style=\"padding:6px 28px 14px;background-color:")
                .append(INK).append(";border-radius:0 0 20px 20px;\">");
        field(out, "Total paid", "<span style=\"" + DISPLAY + "font-size:28px;color:" + LIME + ";\">"
                + amount(booking.amountPaise(), false) + "</span>");
        field(out, "Booking reference", "<span style=\"font-family:Consolas,Menlo,monospace;font-weight:400;"
                + "font-size:13px;word-break:break-all;\">" + booking.bookingId() + "</span>");
        out.append("</td></tr>\n</table></td></tr>\n");
    }

    private static void field(StringBuilder out, String label, String escapedValue) {
        out.append("<div style=\"display:inline-block;vertical-align:top;max-width:100%;margin:0 32px 12px 0;\">")
                .append("<div style=\"").append(CAPTION).append("color:").append(MUTED_ON_INK).append(";\">")
                .append(label).append("</div><div style=\"padding-top:4px;").append(BODY)
                .append("font-weight:700;font-size:18px;line-height:32px;color:").append(PAPER).append(";\">")
                .append(escapedValue).append("</div></div>\n");
    }

    private void chips(StringBuilder out) {
        for (BookingContext.Seat seat : booking.seats()) {
            out.append("<span style=\"display:inline-block;margin:0 8px 8px 0;padding:6px 14px;background-color:")
                    .append(LIME).append(";border-radius:12px 3px 12px 3px;").append(BODY)
                    .append("font-size:14px;line-height:20px;color:").append(INK).append(";\"><b style=\"font-size:17px;\">")
                    .append(esc(seat.seatId())).append("</b> ").append(esc(seat.tier())).append("</span> ");
        }
    }

    /** One seat's part of the ticket, complete on its own, with its code on white. */
    private void stub(StringBuilder out, int index) {
        String seatId = booking.tickets().get(index).seatId();
        String tier = booking.seats().stream().filter(s -> s.seatId().equals(seatId)).map(BookingContext.Seat::tier)
                .findFirst().orElse(null);
        String band = index % 2 == 0 ? TOMATO : SKY;
        card(out);
        out.append("<tr><td bgcolor=\"").append(band).append("\" style=\"padding:18px 28px 16px;background-color:")
                .append(band).append(";border-radius:20px 20px 0 0;\">").append(TABLE).append("<tr><td valign=\"bottom\">")
                .append("<div style=\"").append(CAPTION).append("color:").append(INK).append(";\">SeatFlow &middot; Ticket ")
                .append(index + 1).append(" of ").append(booking.tickets().size()).append("</div>")
                .append("<div style=\"").append(DISPLAY).append("font-size:40px;line-height:44px;color:").append(INK)
                .append(";\">Seat ").append(esc(seatId)).append("</div></td>");
        if (tier != null) {
            out.append("<td valign=\"bottom\" align=\"right\" style=\"").append(DISPLAY)
                    .append("font-size:18px;line-height:28px;color:").append(INK).append(";\">").append(esc(tier))
                    .append("</td>");
        }
        out.append("</tr></table></td></tr>\n");
        perforation(out, RAISED, MUTED_ON_INK);
        out.append("<tr><td align=\"center\" bgcolor=\"").append(RAISED).append("\" style=\"padding:4px 20px 22px;")
                .append("background-color:").append(RAISED).append(";border-radius:0 0 20px 20px;\">")
                .append("<table role=\"presentation\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\" ")
                .append("style=\"border-collapse:separate;\"><tr><td align=\"center\" bgcolor=\"#ffffff\" ")
                .append("style=\"padding:8px;background-color:#ffffff;border-radius:12px;\">")
                .append("<img src=\"cid:").append(qrContentId(index)).append("\" width=\"240\" height=\"240\" ")
                .append("alt=\"QR code for seat ").append(esc(seatId)).append("\" style=\"display:block;width:240px;")
                .append("max-width:100%;height:auto;border:0;").append(BODY).append("font-size:14px;color:").append(INK)
                .append(";\"></td></tr></table>")
                .append("<div style=\"padding-top:10px;").append(BODY).append("font-weight:700;font-size:15px;")
                .append("line-height:22px;color:").append(INK).append(";\">")
                .append(esc(movie == null ? "Your show" : movie)).append("</div>")
                .append("<div style=\"").append(BODY).append("font-size:13px;line-height:20px;color:").append(MUTED)
                .append(";\">").append(esc(joined(WHEN.format(starts), screen, venue))).append("</div></td></tr>\n")
                .append("</table></td></tr>\n");
    }

    /** Every other mail: what the booking was, and the money. */
    private void receipt(StringBuilder out) {
        card(out);
        out.append("<tr><td bgcolor=\"").append(RAISED).append("\" style=\"padding:24px 28px 8px;background-color:")
                .append(RAISED).append(";border-radius:20px 20px 0 0;\">")
                .append("<div style=\"").append(DISPLAY).append("font-size:28px;line-height:32px;word-break:break-word;")
                .append("color:").append(INK).append(";\">").append(esc(movie == null ? "Your show" : movie))
                .append("</div>");
        String where = joined(venue, screen);
        if (!where.isEmpty()) {
            line(out, where, MUTED);
        }
        line(out, DAY.format(starts) + ", " + TIME.format(starts) + " " + ZONE.format(starts), INK);
        line(out, "Seats " + String.join(", ",
                booking.seats().stream().map(s -> s.seatId() + " (" + s.tier() + ")").toList()), INK);
        out.append("</td></tr>\n");
        perforation(out, RAISED, MUTED_ON_INK);
        out.append("<tr><td bgcolor=\"").append(RAISED).append("\" style=\"padding:4px 28px 24px;background-color:")
                .append(RAISED).append(";border-radius:0 0 20px 20px;\">").append(TABLE);
        boolean cancelled = kind == NotificationKind.CANCELLED || kind == NotificationKind.REFUND_SETTLED;
        row(out, "Booking amount", booking.amountPaise(), false);
        if (cancelled && booking.feePaise() != null && !(booking.showCancelled() && fullRefund())) {
            row(out, "Cancellation fee", booking.feePaise(), false);
        }
        if (cancelled && booking.refundPaise() != null) {
            row(out, "Refund to your card", booking.refundPaise(), true);
        }
        out.append("</table><div style=\"padding-top:16px;").append(CAPTION).append("color:").append(MUTED)
                .append(";\">Booking reference</div><div style=\"padding-top:4px;font-family:Consolas,Menlo,monospace;")
                .append("font-size:14px;line-height:20px;word-break:break-all;color:").append(INK).append(";\">")
                .append(booking.bookingId()).append("</div></td></tr>\n</table></td></tr>\n");
    }

    private static void line(StringBuilder out, String value, String colour) {
        out.append("<div style=\"padding-top:6px;").append(BODY).append("font-size:16px;line-height:23px;color:")
                .append(colour).append(";\">").append(esc(value)).append("</div>");
    }

    private static void row(StringBuilder out, String label, long paise, boolean strong) {
        String cell = "padding:8px 12px;" + BODY + "font-size:" + (strong ? "17px;font-weight:700" : "16px")
                + ";line-height:24px;color:" + INK + ";" + (strong ? "background-color:" + LIME + ";" : "");
        String fill = strong ? " bgcolor=\"" + LIME + "\"" : "";
        out.append("<tr><td").append(fill).append(" style=\"").append(cell)
                .append(strong ? "border-radius:12px 0 0 12px;" : "").append("\">").append(label)
                .append("</td><td align=\"right\"").append(fill).append(" style=\"").append(cell)
                .append(strong ? "border-radius:0 12px 12px 0;" : "").append("white-space:nowrap;\">")
                .append(amount(paise, false)).append("</td></tr>");
    }

    /** A dashed tear line with a punched half circle of the page at each end. */
    private static void perforation(StringBuilder out, String card, String dash) {
        out.append("<tr><td bgcolor=\"").append(card).append("\" style=\"padding:6px 0;background-color:").append(card)
                .append(";\">").append(TABLE).append("<tr>");
        shape(out, 14, 28, PAGE, "0 14px 14px 0");
        out.append("<td valign=\"middle\" style=\"padding:0 10px;\"><div style=\"border-top:2px dashed ").append(dash)
                .append(";font-size:0;line-height:0;\">&nbsp;</div></td>");
        shape(out, 14, 28, PAGE, "14px 0 0 14px");
        out.append("</tr></table></td></tr>\n");
    }

    /** A rounded card built of rows; the caller closes it with {@code </table></td></tr>}. */
    private static void card(StringBuilder out) {
        out.append("<tr><td>").append(TABLE).append('\n');
    }

    private static void open(StringBuilder out, String colour, String radius, String padding) {
        out.append("<tr><td bgcolor=\"").append(colour).append("\" style=\"padding:").append(padding)
                .append(";background-color:").append(colour).append(";border-radius:").append(radius).append(";\">");
    }

    private static void close(StringBuilder out) {
        out.append("</td></tr>\n");
    }

    private static void gap(StringBuilder out, int height) {
        out.append("<tr><td height=\"").append(height).append("\" style=\"height:").append(height)
                .append("px;font-size:0;line-height:0;\">&nbsp;</td></tr>\n");
    }

    /** Who sent it and why, closed like every page of the site with the name set large. */
    private void footer(StringBuilder out) {
        gap(out, 24);
        open(out, INK, "32px 32px 32px 8px", "26px 28px 22px");
        if (kind == NotificationKind.CONFIRMED) {
            small(out, ONE_SEAT_EACH, PAPER);
        }
        small(out, "<b>" + SENT_BY + "</b> " + WHY, PAPER);
        small(out, DEMO, MUTED_ON_INK);
        out.append("<div style=\"padding-top:8px;").append(DISPLAY)
                .append("font-size:56px;line-height:56px;letter-spacing:-1px;color:").append(PAPER)
                .append(";\">SeatFlow</div>");
        close(out);
    }

    /** {@code html} is fixed text of this class only. */
    private static void small(StringBuilder out, String html, String colour) {
        out.append("<p style=\"margin:0 0 10px;").append(BODY).append("font-size:13px;line-height:20px;color:")
                .append(colour).append(";\">").append(html).append("</p>");
    }

    // ---- values ----

    /** Null for a value that is not fit to print: missing, blank, oversized or with a control or line-break character. */
    private static String usable(String value) {
        boolean ok = value != null && !value.isBlank() && value.length() <= MAX_LABEL
                && value.codePoints().noneMatch(c -> Character.isISOControl(c) || c == 0x2028 || c == 0x2029);
        return ok ? value : null;
    }

    private static String joined(String... parts) {
        return String.join(" · ", Arrays.stream(parts).filter(Objects::nonNull).toList());
    }

    static String esc(String value) {
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                case '\'' -> out.append("&#39;");
                default -> out.append(c);
            }
        }
        return out.toString();
    }

    private static String amount(long paise, boolean plain) {
        String money = MailComposer.money(paise);
        return plain ? money : "₹" + money.substring("INR ".length());
    }

    private static ZoneId zone(String name) {
        try {
            return name == null ? ZoneOffset.UTC : ZoneId.of(name);
        } catch (DateTimeException e) {
            return ZoneOffset.UTC;
        }
    }
}
