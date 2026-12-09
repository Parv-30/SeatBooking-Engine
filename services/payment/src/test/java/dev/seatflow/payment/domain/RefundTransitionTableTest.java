package dev.seatflow.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.seatflow.payment.domain.Decision.Action;
import dev.seatflow.payment.domain.Decision.Effect;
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

    private static final RefundContext ACTIVE = new RefundContext(true);

    private record Row(RefundTrigger trigger, String... cells) { }

    private static final List<Row> RFC = List.of(
            new Row(RefundTrigger.WORKER_TICK, "R2", "flag:QUERY", "flag:QUERY", "-", "flag:QUERY"),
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
            case "-" -> new Decision(Action.STALE, "", Effect.NONE);
            case "!" -> new Decision(Action.IMPOSSIBLE, "", Effect.NONE);
            case "409" -> new Decision(Action.REJECT, "", Effect.NONE);
            case "quarantine" -> new Decision(Action.QUARANTINE, "", Effect.ALERT);
            default -> cell.startsWith("flag:")
                    ? new Decision(Action.FLAG, "", Effect.valueOf(cell.substring("flag:".length())))
                    : new Decision(Action.MOVE, cell, Effect.NONE);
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
        assertThat(RefundMachine.decide(cell.state(), cell.trigger(), ACTIVE)).isEqualTo(parse(cell.expected()));
    }

    @Test
    void transitionTargetsMatchTheRfcIds() {
        assertThat(RefundMachine.target("R1")).isEqualTo(RefundStatus.REQUESTED);
        assertThat(RefundMachine.target("R8")).isEqualTo(RefundStatus.FAILED_ESCALATED);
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
            assertThat(RefundMachine.decide(RefundStatus.SETTLED, t, ACTIVE).action()).isNotEqualTo(Action.MOVE);
        }
    }

    @Test
    void pendingTickWaitsForTheGrace() {
        assertThat(RefundMachine.decide(RefundStatus.PENDING, RefundTrigger.WORKER_TICK, RefundContext.NORMAL))
                .isEqualTo(parse("-"));
        assertThat(RefundMachine.decide(RefundStatus.PENDING, RefundTrigger.WORKER_TICK, ACTIVE))
                .isEqualTo(parse("flag:QUERY"));
    }

    @Test
    void settledIsReachableOnlyThroughAMatchedPostingAndFailureOnlyEscalates() {
        for (RefundContext ctx : List.of(RefundContext.NORMAL, ACTIVE)) {
            for (RefundStatus state : RefundStatus.values()) {
                for (RefundTrigger trigger : RefundTrigger.values()) {
                    Decision d = RefundMachine.decide(state, trigger, ctx);
                    if (d.action() != Action.MOVE) {
                        continue;
                    }
                    if (RefundMachine.target(d.id()) == RefundStatus.SETTLED) {
                        assertThat(trigger).isEqualTo(RefundTrigger.POSTED_MATCHED);
                    }
                    if (trigger == RefundTrigger.FAILED_OR_PERMANENT) {
                        assertThat(RefundMachine.target(d.id())).isEqualTo(RefundStatus.FAILED_ESCALATED);
                    }
                }
            }
        }
    }

    /**
     * RFC 0002 5.3, the paragraph under the grid: a query that finds no provider refund is not a grid trigger. It
     * is the transient answer in PENDING (R4, "as good as unknown") and the resend in UNKNOWN (R2), and nothing in
     * the other states. The worker's mapping is exercised end to end by RefundCrashIT and RefundEscalationIT.
     */
    @Test
    void aQueryThatFindsNoProviderRefundIsR4InPendingAndAResendInUnknown() {
        assertThat(RefundMachine.decide(RefundStatus.PENDING, RefundTrigger.ANSWER_TRANSIENT, ACTIVE))
                .isEqualTo(parse("R4"));
        assertThat(RefundMachine.resend(RefundStatus.UNKNOWN)).isEqualTo(parse("R2"));
        for (RefundStatus state : List.of(RefundStatus.REQUESTED, RefundStatus.SETTLED, RefundStatus.FAILED_ESCALATED)) {
            assertThat(RefundMachine.decide(state, RefundTrigger.ANSWER_TRANSIENT, ACTIVE)).isEqualTo(parse("-"));
        }
    }

    @Test
    void aRefundTheProviderDoesNotKnowIsResentOnlyFromUnknown() {
        assertThat(RefundMachine.resend(RefundStatus.UNKNOWN)).isEqualTo(parse("R2"));
        for (RefundStatus state : RefundStatus.values()) {
            if (state != RefundStatus.UNKNOWN) {
                assertThat(RefundMachine.resend(state)).isEqualTo(parse("-"));
            }
        }
    }
}
