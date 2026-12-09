package dev.seatflow.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.seatflow.payment.domain.Decision.Action;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** The RFC 0002 section 5.3 grid, copied cell by cell. Column order: REQUESTED, PENDING, UNKNOWN, SETTLED,
 *  FAILED_ESCALATED. Notation as in PaymentTransitionTableTest, "409" is a rejected admin retry. */
class RefundTransitionTableTest {

    private static final List<RefundStatus> COLUMNS = List.of(RefundStatus.REQUESTED, RefundStatus.PENDING,
            RefundStatus.UNKNOWN, RefundStatus.SETTLED, RefundStatus.FAILED_ESCALATED);

    private record Row(RefundTrigger trigger, String... cells) { }

    private static final List<Row> RFC = List.of(
            new Row(RefundTrigger.WORKER_TICK, "R2", "flag:query", "flag:query", "-", "flag:query"),
            new Row(RefundTrigger.ANSWER_ACCEPTED, "!", "-", "R3", "-", "-"),
            new Row(RefundTrigger.ANSWER_TRANSIENT, "-", "R4", "-", "-", "-"),
            new Row(RefundTrigger.POSTED_MATCHED, "!", "R5", "R5", "-", "R5"),
            new Row(RefundTrigger.MISMATCH, "quarantine", "quarantine", "quarantine", "quarantine", "quarantine"),
            new Row(RefundTrigger.FAILED_OR_PERMANENT, "R6", "R6", "R6", "!", "-"),
            new Row(RefundTrigger.ADMIN_RETRY, "409", "409", "409", "409", "R7"),
            new Row(RefundTrigger.DUPLICATE_REQUEST, "-", "-", "-", "-", "-"));

    private record Cell(RefundStatus state, RefundTrigger trigger, String expected) {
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
            case "409" -> new Decision(Action.REJECT, "409");
            case "quarantine" -> new Decision(Action.QUARANTINE, "alert");
            default -> cell.startsWith("flag:")
                    ? new Decision(Action.FLAG, cell.substring("flag:".length()))
                    : new Decision(Action.MOVE, cell);
        };
    }

    @Test
    void theTableCoversEveryStateTriggerPairExactlyOnce() {
        assertThat(COLUMNS).containsExactly(RefundStatus.values());
        assertThat(cells().count()).isEqualTo((long) RefundStatus.values().length * RefundTrigger.values().length);
        Set<String> pairs = new LinkedHashSet<>();
        cells().forEach(c -> assertThat(pairs.add(c.state() + "," + c.trigger())).isTrue());
        assertThat(RFC.stream().map(Row::trigger)).containsExactlyInAnyOrder(RefundTrigger.values());
    }

    @ParameterizedTest
    @MethodSource("cells")
    void everyCellMatchesTheRfc(Cell cell) {
        assertThat(RefundMachine.decide(cell.state(), cell.trigger())).isEqualTo(parse(cell.expected()));
    }

    @Test
    void transitionTargetsMatchTheRfcIds() {
        assertThat(RefundMachine.target("R2")).isEqualTo(RefundStatus.PENDING);
        assertThat(RefundMachine.target("R3")).isEqualTo(RefundStatus.PENDING);
        assertThat(RefundMachine.target("R4")).isEqualTo(RefundStatus.UNKNOWN);
        assertThat(RefundMachine.target("R5")).isEqualTo(RefundStatus.SETTLED);
        assertThat(RefundMachine.target("R6")).isEqualTo(RefundStatus.FAILED_ESCALATED);
        assertThat(RefundMachine.target("R7")).isEqualTo(RefundStatus.PENDING);
        assertThatThrownBy(() -> RefundMachine.target("R9")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void settledIsTerminal() {
        for (RefundTrigger t : RefundTrigger.values()) {
            assertThat(RefundMachine.decide(RefundStatus.SETTLED, t).action()).isNotEqualTo(Action.MOVE);
        }
    }
}
