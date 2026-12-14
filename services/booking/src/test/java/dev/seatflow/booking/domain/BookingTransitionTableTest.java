package dev.seatflow.booking.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.seatflow.booking.domain.Code.Kind;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The RFC 0002 section 5.1 trigger x state grid, copied cell by cell into booking-grid.csv (not generated from the
 * machine). Notation: Bn transition, "-" stale, "!" impossible, "409" conflict, "replay", "m" mirror, "flag", and
 * the conditional cells "B9|B12" (B9 without a payment request, else B12), "B9|-" (B9 without one, else "-"),
 * "B8|-" (B8 with one, else "-") and "B21" (only while no payment settled, else "-"). Every cell is asserted under all four combinations of the two facts.
 */
class BookingTransitionTableTest {

    private static final List<String> COLUMNS = List.of("PE", "RS", "AP", "PU", "CS", "CO", "FS", "FP", "CM", "RP",
            "RD", "CP", "CA", "EX");
    private static final List<BookingStatus> STATES = List.of(BookingStatus.PENDING, BookingStatus.RESERVING_SEATS,
            BookingStatus.AWAITING_PAYMENT, BookingStatus.PAYMENT_UNKNOWN, BookingStatus.CONFIRMING_SEATS,
            BookingStatus.CONFIRMED, BookingStatus.FAILED_SEATS_UNAVAILABLE, BookingStatus.FAILED_PAYMENT,
            BookingStatus.COMPENSATING, BookingStatus.REFUND_PENDING, BookingStatus.REFUNDED,
            BookingStatus.CANCELLATION_PENDING, BookingStatus.CANCELLED, BookingStatus.EXPIRED);

    private record Cell(Trigger trigger, BookingStatus state, String expected) {
        @Override
        public String toString() {
            return trigger + " in " + state + " = " + expected;
        }
    }

    private static Map<Trigger, List<String>> grid() throws IOException {
        Map<Trigger, List<String>> rows = new LinkedHashMap<>();
        try (InputStream in = BookingTransitionTableTest.class.getResourceAsStream("/booking-grid.csv")) {
            assertThat(in).as("booking-grid.csv on the test classpath").isNotNull();
            List<String> lines = new String(in.readAllBytes(), StandardCharsets.UTF_8).lines()
                    .filter(l -> !l.isBlank()).toList();
            assertThat(List.of(lines.get(0).split(",", -1))).as("header").isEqualTo(
                    concat("trigger", COLUMNS));
            for (String line : lines.subList(1, lines.size())) {
                String[] parts = line.split(",", -1);
                Trigger trigger = Trigger.valueOf(parts[0]);
                assertThat(rows).as("duplicate row " + trigger).doesNotContainKey(trigger);
                assertThat(parts).as("cells of " + trigger).hasSize(COLUMNS.size() + 1);
                rows.put(trigger, List.of(parts).subList(1, parts.length));
            }
        }
        return rows;
    }

    private static List<String> concat(String first, List<String> rest) {
        List<String> all = new ArrayList<>();
        all.add(first);
        all.addAll(rest);
        return all;
    }

    static Stream<Cell> cells() throws IOException {
        List<Cell> all = new ArrayList<>();
        grid().forEach((trigger, row) -> {
            for (int i = 0; i < STATES.size(); i++) {
                all.add(new Cell(trigger, STATES.get(i), row.get(i)));
            }
        });
        return all.stream();
    }

    /** What a cell must answer for given facts. */
    static Code expected(String cell, Facts facts) {
        return switch (cell) {
            case "-" -> Code.of(Kind.STALE);
            case "!" -> Code.of(Kind.IMPOSSIBLE);
            case "409" -> Code.of(Kind.CONFLICT);
            case "replay" -> Code.of(Kind.REPLAY);
            case "m" -> Code.of(Kind.MIRROR);
            case "flag" -> Code.of(Kind.FLAG);
            case "B9|B12" -> Code.move(facts.paymentRequested() ? 12 : 9);
            case "B9|-" -> facts.paymentRequested() ? Code.of(Kind.STALE) : Code.move(9);
            case "B8|-" -> facts.paymentRequested() ? Code.move(8) : Code.of(Kind.STALE);
            case "B21" -> facts.paymentSettled() ? Code.of(Kind.STALE) : Code.move(21);
            default -> {
                assertThat(cell).matches("B\\d+");
                yield Code.move(Integer.parseInt(cell.substring(1)));
            }
        };
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cells")
    void everyCellMatchesTheRfcUnderEveryFactCombination(Cell cell) {
        for (boolean requested : new boolean[] {false, true}) {
            for (boolean settled : new boolean[] {false, true}) {
                Facts facts = new Facts(requested, settled);
                assertThat(BookingMachine.decide(cell.state(), cell.trigger(), facts))
                        .as(cell + " with " + facts)
                        .isEqualTo(expected(cell.expected(), facts));
            }
        }
    }

    @Test
    void theCsvHasOneRowPerTriggerAndOneCellPerState() throws IOException {
        assertThat(Trigger.values()).hasSize(20);
        assertThat(BookingStatus.values()).hasSize(14).containsExactlyElementsOf(STATES);
        assertThat(grid().keySet()).containsExactlyInAnyOrder(Trigger.values());
        assertThat(cells().count()).isEqualTo(20L * 14L);
    }

    /** The transition table of RFC 5.1, typed separately: id, source states, target. */
    private record Rfc(int id, Set<String> from, String to) { }

    private static final List<Rfc> RFC_TRANSITIONS = List.of(
            new Rfc(2, Set.of("PE"), "RS"), new Rfc(3, Set.of("RS"), "AP"), new Rfc(4, Set.of("RS"), "FS"),
            new Rfc(5, Set.of("AP"), "AP"), new Rfc(6, Set.of("AP", "PU"), "CS"),
            new Rfc(7, Set.of("AP", "PU"), "FP"), new Rfc(8, Set.of("AP"), "PU"), new Rfc(9, Set.of("AP"), "EX"),
            new Rfc(12, Set.of("AP", "PU"), "CM"), new Rfc(13, Set.of("PU"), "CM"), new Rfc(14, Set.of("CS"), "CO"),
            new Rfc(15, Set.of("CS"), "CM"), new Rfc(16, Set.of("AP", "PU", "FS", "FP", "EX"), "CM"),
            new Rfc(17, Set.of("CO"), "CP"), new Rfc(19, Set.of("CP"), "CA"),
            new Rfc(20, Set.of("CM", "FS", "FP", "EX"), "RP"), new Rfc(21, Set.of("CM"), "FP"),
            new Rfc(22, Set.of("CM", "RP", "FS", "FP", "EX"), "RD"));

    private static BookingStatus status(String abbreviation) {
        return STATES.get(COLUMNS.indexOf(abbreviation));
    }

    @Test
    void transitionTargetsAndSourcesMatchTheRfcTable() {
        for (Rfc rfc : RFC_TRANSITIONS) {
            assertThat(BookingMachine.target(rfc.id())).as("target of B" + rfc.id()).isEqualTo(status(rfc.to()));
            Set<BookingStatus> allowed = EnumSet.noneOf(BookingStatus.class);
            for (BookingStatus state : BookingStatus.values()) {
                if (BookingMachine.allowedFrom(rfc.id(), state)) {
                    allowed.add(state);
                }
            }
            Set<BookingStatus> expected = EnumSet.noneOf(BookingStatus.class);
            rfc.from().forEach(a -> expected.add(status(a)));
            assertThat(allowed).as("sources of B" + rfc.id()).isEqualTo(expected);
        }
        assertThatThrownBy(() -> BookingMachine.target(18)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BookingMachine.target(0)).isInstanceOf(IllegalArgumentException.class);
    }

    /** Where each B-number appears in the CSV is exactly where the RFC table lets it start. */
    @Test
    void everyMoveInTheGridStartsWhereTheTransitionTableAllowsAndNothingElse() throws IOException {
        Map<Integer, Set<BookingStatus>> seen = new java.util.TreeMap<>();
        grid().forEach((trigger, row) -> {
            for (int i = 0; i < STATES.size(); i++) {
                for (String part : row.get(i).split("\\|")) {
                    if (part.matches("B\\d+")) {
                        seen.computeIfAbsent(Integer.parseInt(part.substring(1)), k -> EnumSet.noneOf(BookingStatus.class))
                                .add(STATES.get(i));
                    }
                }
            }
        });
        for (Rfc rfc : RFC_TRANSITIONS) {
            if (rfc.id() == 1) {
                continue;
            }
            Set<BookingStatus> expected = EnumSet.noneOf(BookingStatus.class);
            rfc.from().forEach(a -> expected.add(status(a)));
            assertThat(seen).as("B" + rfc.id() + " appears in the grid").containsKey(rfc.id());
            assertThat(seen.get(rfc.id())).as("cells of B" + rfc.id()).isEqualTo(expected);
        }
        assertThat(seen.keySet()).doesNotContain(1, 10, 11, 18);
    }

    @Test
    void aMoveCodeCarriesItsTransitionAndNothingElseDoes() {
        assertThatThrownBy(() -> Code.move(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Code.of(Kind.MOVE)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BookingMachine.decide(null, Trigger.PAY, Facts.NONE))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /** From AWAITING_PAYMENT, CONFIRMED is reachable only through a matched settlement (SETTLED_MATCH, then CONFIRM_OK). */
    @Test
    void awaitingPaymentCannotReachConfirmedWithoutAMatchedSettlement() {
        for (Trigger banned : List.of(Trigger.SETTLED_MATCH)) {
            Set<BookingStatus> reached = reachable(BookingStatus.AWAITING_PAYMENT, banned);
            assertThat(reached).as("without " + banned).doesNotContain(BookingStatus.CONFIRMING_SEATS,
                    BookingStatus.CONFIRMED);
        }
        assertThat(reachable(BookingStatus.AWAITING_PAYMENT, null)).contains(BookingStatus.CONFIRMED);
        // the only moves into CONFIRMING_SEATS and CONFIRMED
        for (BookingStatus from : BookingStatus.values()) {
            for (Trigger trigger : Trigger.values()) {
                for (boolean requested : new boolean[] {false, true}) {
                    for (boolean settled : new boolean[] {false, true}) {
                        Code code = BookingMachine.decide(from, trigger, new Facts(requested, settled));
                        if (code.isMove() && BookingMachine.target(code.transition()) == BookingStatus.CONFIRMING_SEATS) {
                            assertThat(trigger).isEqualTo(Trigger.SETTLED_MATCH);
                        }
                        if (code.isMove() && BookingMachine.target(code.transition()) == BookingStatus.CONFIRMED) {
                            assertThat(trigger).isEqualTo(Trigger.CONFIRM_OK);
                            assertThat(from).isEqualTo(BookingStatus.CONFIRMING_SEATS);
                        }
                    }
                }
            }
        }
    }

    private static Set<BookingStatus> reachable(BookingStatus start, Trigger banned) {
        Set<BookingStatus> seen = EnumSet.of(start);
        List<BookingStatus> queue = new ArrayList<>(List.of(start));
        while (!queue.isEmpty()) {
            BookingStatus from = queue.remove(0);
            for (Trigger trigger : Trigger.values()) {
                if (trigger == banned) {
                    continue;
                }
                for (boolean requested : new boolean[] {false, true}) {
                    for (boolean settled : new boolean[] {false, true}) {
                        Code code = BookingMachine.decide(from, trigger, new Facts(requested, settled));
                        if (code.isMove() && seen.add(BookingMachine.target(code.transition()))) {
                            queue.add(BookingMachine.target(code.transition()));
                        }
                    }
                }
            }
        }
        return seen;
    }

    @Test
    void theGuardedCellsFollowTheFacts() {
        Facts none = new Facts(false, false);
        Facts requested = new Facts(true, false);
        assertThat(BookingMachine.decide(BookingStatus.AWAITING_PAYMENT, Trigger.UNPAID_EXPIRY, none)).isEqualTo(Code.move(9));
        assertThat(BookingMachine.decide(BookingStatus.AWAITING_PAYMENT, Trigger.UNPAID_EXPIRY, requested).kind())
                .isEqualTo(Kind.STALE);
        assertThat(BookingMachine.decide(BookingStatus.AWAITING_PAYMENT, Trigger.FLAG_LEAD, none).kind())
                .isEqualTo(Kind.STALE);
        assertThat(BookingMachine.decide(BookingStatus.AWAITING_PAYMENT, Trigger.FLAG_LEAD, requested))
                .isEqualTo(Code.move(8));
        // a late settlement in CM, RP, RD is stale for the move and still has to be recorded: closes B21
        for (BookingStatus s : List.of(BookingStatus.COMPENSATING, BookingStatus.REFUND_PENDING, BookingStatus.REFUNDED)) {
            assertThat(BookingMachine.decide(s, Trigger.SETTLED_MATCH, none).kind()).isEqualTo(Kind.STALE);
            assertThat(BookingMachine.decide(s, Trigger.SETTLED_BAD, none).kind()).isEqualTo(Kind.STALE);
        }
        assertThat(BookingMachine.decide(BookingStatus.COMPENSATING, Trigger.PAYMENT_FAILED, new Facts(true, true)).kind())
                .isEqualTo(Kind.STALE);
    }

    @Test
    void aCancelledShowUsesTheExistingPaths() {
        Facts requested = new Facts(true, false);
        assertThat(BookingMachine.decide(BookingStatus.AWAITING_PAYMENT, Trigger.SHOW_CANCELLED, Facts.NONE))
                .isEqualTo(Code.move(9));
        assertThat(BookingMachine.decide(BookingStatus.AWAITING_PAYMENT, Trigger.SHOW_CANCELLED, requested))
                .isEqualTo(Code.move(12));
        assertThat(BookingMachine.decide(BookingStatus.PAYMENT_UNKNOWN, Trigger.SHOW_CANCELLED, requested))
                .isEqualTo(Code.move(12));
        assertThat(BookingMachine.decide(BookingStatus.CONFIRMED, Trigger.SHOW_CANCELLED, new Facts(true, true)))
                .isEqualTo(Code.move(17));
        for (BookingStatus s : EnumSet.complementOf(EnumSet.of(BookingStatus.AWAITING_PAYMENT,
                BookingStatus.PAYMENT_UNKNOWN, BookingStatus.CONFIRMED))) {
            assertThat(BookingMachine.decide(s, Trigger.SHOW_CANCELLED, Facts.NONE).kind()).as(s.name())
                    .isEqualTo(Kind.STALE);
        }
    }

    @Test
    void thereIsNoGenericFailedState() {
        assertThat(Stream.of(BookingStatus.values()).map(Enum::name)).doesNotContain("FAILED");
    }
}
