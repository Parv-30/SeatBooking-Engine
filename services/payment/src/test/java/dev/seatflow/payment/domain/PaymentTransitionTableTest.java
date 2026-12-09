package dev.seatflow.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.seatflow.payment.domain.Decision.Action;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.api.Test;

/** The RFC 0002 section 5.2 grid, copied cell by cell. Column order: INITIATED, CAPTURE_PENDING, UNKNOWN,
 *  CAPTURED, SETTLED, FAILED. Notation: Pn transition, "-" ignore, "!" impossible, "quarantine" (alert),
 *  "quarantine/verify:P10", "flag:x" no state change plus side effect x. */
class PaymentTransitionTableTest {

    private static final List<PaymentStatus> COLUMNS = List.of(PaymentStatus.INITIATED,
            PaymentStatus.CAPTURE_PENDING, PaymentStatus.UNKNOWN, PaymentStatus.CAPTURED, PaymentStatus.SETTLED,
            PaymentStatus.FAILED);

    private record Row(PaymentTrigger trigger, String... cells) { }

    private static final List<Row> RFC = List.of(
            new Row(PaymentTrigger.WORKER_TICK, "P2|P8", "P4", "flag:query", "flag:query", "-", "-"),
            new Row(PaymentTrigger.ANSWER_SUCCEEDED, "!", "P3", "P3", "-", "-", "!"),
            new Row(PaymentTrigger.ANSWER_PROCESSING, "!", "P4", "-", "-", "-", "!"),
            new Row(PaymentTrigger.ANSWER_UNCERTAIN, "-", "P4", "-", "-", "-", "-"),
            new Row(PaymentTrigger.ANSWER_NO_MONEY, "P5", "P5", "P5", "!", "!", "-"),
            new Row(PaymentTrigger.POSTED_MATCHED, "!", "P6", "P6", "P7", "-", "P9"),
            new Row(PaymentTrigger.POSTED_WRONG_AMOUNT, "quarantine", "quarantine/verify:P10",
                    "quarantine/verify:P10", "quarantine/verify:P10", "quarantine", "quarantine/verify:P10"),
            new Row(PaymentTrigger.POSTED_OTHER_MISMATCH, "quarantine", "quarantine", "quarantine", "quarantine",
                    "quarantine", "quarantine"),
            new Row(PaymentTrigger.ATTENTION, "!", "P4", "flag:escalate", "flag:escalate", "!", "flag:escalate"),
            new Row(PaymentTrigger.BOOKING_COMPENSATING, "P8", "flag:refund_on_settle",
                    "flag:refund_on_settle+resolve", "flag:refund_on_settle", "flag:refund:R1", "-"),
            new Row(PaymentTrigger.BOOKING_ENDED, "P8", "flag:refund_on_settle", "flag:refund_on_settle+resolve",
                    "flag:refund_on_settle", "-", "-"),
            new Row(PaymentTrigger.REFUND_REQUESTED, "!", "!", "!", "!", "flag:refund:R1", "!"));

    private record Cell(PaymentStatus state, PaymentTrigger trigger, String expected) {
        @Override
        public String toString() {
            return state + "," + trigger + "," + expected;
        }
    }

    static Stream<Cell> cells() {
        List<Cell> all = new ArrayList<>();
        for (Row row : RFC) {
            assertThat(row.cells()).hasSize(COLUMNS.size());
            for (int i = 0; i < COLUMNS.size(); i++) {
                all.add(new Cell(COLUMNS.get(i), row.trigger(), row.cells()[i]));
            }
        }
        return all.stream();
    }

    static Decision parse(String cell) {
        return switch (cell) {
            case "-" -> new Decision(Action.STALE, "");
            case "!" -> new Decision(Action.IMPOSSIBLE, "");
            case "quarantine" -> new Decision(Action.QUARANTINE, "alert");
            default -> {
                if (cell.startsWith("quarantine/")) {
                    yield new Decision(Action.QUARANTINE, cell.substring("quarantine/".length()));
                } else if (cell.startsWith("flag:")) {
                    yield new Decision(Action.FLAG, cell.substring("flag:".length()));
                }
                yield new Decision(Action.MOVE, cell);
            }
        };
    }

    @Test
    void theTableCoversEveryStateTriggerPairExactlyOnce() {
        assertThat(COLUMNS).containsExactly(PaymentStatus.values());
        assertThat(cells().count()).isEqualTo((long) PaymentStatus.values().length * PaymentTrigger.values().length);
        Set<String> pairs = new LinkedHashSet<>();
        cells().forEach(c -> assertThat(pairs.add(c.state() + "," + c.trigger())).isTrue());
        assertThat(RFC.stream().map(Row::trigger)).containsExactlyInAnyOrder(PaymentTrigger.values());
    }

    @ParameterizedTest
    @MethodSource("cells")
    void everyCellMatchesTheRfc(Cell cell) {
        assertThat(PaymentMachine.decide(cell.state(), cell.trigger())).isEqualTo(parse(cell.expected()));
    }

    @Test
    void uncertainIsNeverFailed() {
        assertThat(PaymentMachine.target("P4")).isEqualTo(PaymentStatus.UNKNOWN);
        assertThat(PaymentMachine.target("P5")).isEqualTo(PaymentStatus.FAILED);
        // an uncertain answer never reaches FAILED from any state
        for (PaymentStatus state : PaymentStatus.values()) {
            for (PaymentTrigger t : List.of(PaymentTrigger.ANSWER_UNCERTAIN, PaymentTrigger.ANSWER_PROCESSING)) {
                Decision d = PaymentMachine.decide(state, t);
                if (d.action() == Action.MOVE) {
                    assertThat(PaymentMachine.target(d.id())).isEqualTo(PaymentStatus.UNKNOWN);
                }
            }
        }
    }

    @Test
    void transitionTargetsMatchTheRfcIds() {
        assertThat(PaymentMachine.target("P2")).isEqualTo(PaymentStatus.CAPTURE_PENDING);
        assertThat(PaymentMachine.target("P3")).isEqualTo(PaymentStatus.CAPTURED);
        assertThat(PaymentMachine.target("P6")).isEqualTo(PaymentStatus.SETTLED);
        assertThat(PaymentMachine.target("P7")).isEqualTo(PaymentStatus.SETTLED);
        assertThat(PaymentMachine.target("P8")).isEqualTo(PaymentStatus.FAILED);
        assertThat(PaymentMachine.target("P9")).isEqualTo(PaymentStatus.SETTLED);
        assertThat(PaymentMachine.target("P10")).isEqualTo(PaymentStatus.CAPTURED);
        assertThatThrownBy(() -> PaymentMachine.target("P2|P8")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void settledIsTerminalAndFailedLeavesOnlyThroughP9() {
        for (PaymentTrigger t : PaymentTrigger.values()) {
            assertThat(PaymentMachine.decide(PaymentStatus.SETTLED, t).action()).isNotEqualTo(Action.MOVE);
            Decision failed = PaymentMachine.decide(PaymentStatus.FAILED, t);
            if (failed.action() == Action.MOVE) {
                assertThat(failed.id()).isEqualTo("P9");
            }
        }
    }
}
