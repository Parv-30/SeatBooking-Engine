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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.api.Test;

/** The RFC 0002 section 5.2 grid, copied cell by cell. Column order: INITIATED, CAPTURE_PENDING, UNKNOWN,
 *  CAPTURED, SETTLED, FAILED. Notation: Pn transition, "-" ignore, "!" impossible, "quarantine" (alert),
 *  "quarantine/VERIFY_P10", "flag:x" no state change plus side effect x. */
class PaymentTransitionTableTest {

    private static final List<PaymentStatus> COLUMNS = List.of(PaymentStatus.INITIATED,
            PaymentStatus.CAPTURE_PENDING, PaymentStatus.UNKNOWN, PaymentStatus.CAPTURED, PaymentStatus.SETTLED,
            PaymentStatus.FAILED);

    /** The context in which every conditional tick cell of the RFC grid is active. */
    private static final PaymentContext ACTIVE = new PaymentContext(false, false, false, true, true);

    private record Row(PaymentTrigger trigger, String... cells) { }

    private static final List<Row> RFC = List.of(
            new Row(PaymentTrigger.WORKER_TICK, "P2", "P4", "flag:QUERY", "flag:QUERY", "-", "-"),
            new Row(PaymentTrigger.ANSWER_SUCCEEDED, "!", "P3", "P3", "-", "-", "!"),
            new Row(PaymentTrigger.ANSWER_PROCESSING, "!", "P4", "-", "-", "-", "!"),
            new Row(PaymentTrigger.ANSWER_UNCERTAIN, "-", "P4", "-", "-", "-", "-"),
            new Row(PaymentTrigger.ANSWER_NO_MONEY, "P5", "P5", "P5", "!", "!", "-"),
            new Row(PaymentTrigger.POSTED_MATCHED, "!", "P6", "P6", "P7", "-", "P9"),
            new Row(PaymentTrigger.POSTED_WRONG_AMOUNT, "quarantine", "quarantine/VERIFY_P10",
                    "quarantine/VERIFY_P10", "quarantine/VERIFY_P10", "quarantine", "quarantine/VERIFY_P10"),
            new Row(PaymentTrigger.POSTED_OTHER_MISMATCH, "quarantine", "quarantine", "quarantine", "quarantine",
                    "quarantine", "quarantine"),
            new Row(PaymentTrigger.ATTENTION, "!", "P4", "flag:ESCALATE", "flag:ESCALATE", "!", "flag:ESCALATE"),
            new Row(PaymentTrigger.BOOKING_COMPENSATING, "P8", "flag:SET_REFUND_ON_SETTLE",
                    "flag:SET_REFUND_ON_SETTLE_AND_RESOLVE", "flag:SET_REFUND_ON_SETTLE", "flag:CREATE_REFUND_R1", "-"),
            new Row(PaymentTrigger.BOOKING_ENDED, "P8", "flag:SET_REFUND_ON_SETTLE", "flag:SET_REFUND_ON_SETTLE_AND_RESOLVE",
                    "flag:SET_REFUND_ON_SETTLE", "-", "-"),
            new Row(PaymentTrigger.REFUND_REQUESTED, "!", "!", "!", "!", "flag:CREATE_REFUND_R1", "!"));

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
            case "-" -> new Decision(Action.STALE, "", Effect.NONE);
            case "!" -> new Decision(Action.IMPOSSIBLE, "", Effect.NONE);
            case "quarantine" -> new Decision(Action.QUARANTINE, "", Effect.ALERT);
            default -> {
                if (cell.startsWith("quarantine/")) {
                    yield new Decision(Action.QUARANTINE, "", Effect.valueOf(cell.substring("quarantine/".length())));
                } else if (cell.startsWith("flag:")) {
                    yield new Decision(Action.FLAG, "", Effect.valueOf(cell.substring("flag:".length())));
                }
                yield new Decision(Action.MOVE, cell, Effect.NONE);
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
        assertThat(PaymentMachine.decide(cell.state(), cell.trigger(), ACTIVE)).isEqualTo(parse(cell.expected()));
    }

    @Test
    void uncertainIsNeverFailed() {
        assertThat(PaymentMachine.target("P4")).isEqualTo(PaymentStatus.UNKNOWN);
        assertThat(PaymentMachine.target("P5")).isEqualTo(PaymentStatus.FAILED);
        // an uncertain answer never reaches FAILED from any state
        for (PaymentStatus state : PaymentStatus.values()) {
            for (PaymentTrigger t : List.of(PaymentTrigger.ANSWER_UNCERTAIN, PaymentTrigger.ANSWER_PROCESSING)) {
                Decision d = PaymentMachine.decide(state, t, ACTIVE);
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
        assertThatThrownBy(() -> PaymentMachine.target("P1")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void settledIsTerminalAndFailedLeavesOnlyThroughP9() {
        for (PaymentTrigger t : PaymentTrigger.values()) {
            assertThat(PaymentMachine.decide(PaymentStatus.SETTLED, t, ACTIVE).action()).isNotEqualTo(Action.MOVE);
            Decision failed = PaymentMachine.decide(PaymentStatus.FAILED, t, ACTIVE);
            if (failed.action() == Action.MOVE) {
                assertThat(failed.id()).isEqualTo("P9");
            }
        }
    }

    private static List<PaymentContext> allContexts() {
        List<PaymentContext> all = new ArrayList<>();
        for (int bits = 0; bits < 32; bits++) {
            all.add(new PaymentContext((bits & 1) != 0, (bits & 2) != 0, (bits & 4) != 0, (bits & 8) != 0,
                    (bits & 16) != 0));
        }
        return all;
    }

    @Test
    void initiatedTickNeverChargesAfterPayByOrOnAFlaggedBooking() {
        for (PaymentContext ctx : allContexts()) {
            Decision d = PaymentMachine.decide(PaymentStatus.INITIATED, PaymentTrigger.WORKER_TICK, ctx);
            if (ctx.mismatched()) {
                assertThat(d.action()).isEqualTo(Action.STALE);
            } else if (ctx.payByPassed() || ctx.bookingFlagged()) {
                assertThat(d).isEqualTo(parse("P8"));
            } else {
                assertThat(d).isEqualTo(parse("P2"));
            }
        }
    }

    @Test
    void conditionalTickCellsFollowTheirGuards() {
        PaymentContext off = PaymentContext.NORMAL;
        assertThat(PaymentMachine.decide(PaymentStatus.CAPTURE_PENDING, PaymentTrigger.WORKER_TICK, off))
                .isEqualTo(parse("-"));
        assertThat(PaymentMachine.decide(PaymentStatus.CAPTURE_PENDING, PaymentTrigger.WORKER_TICK,
                new PaymentContext(false, false, false, true, false))).isEqualTo(parse("P4"));
        assertThat(PaymentMachine.decide(PaymentStatus.CAPTURED, PaymentTrigger.WORKER_TICK, off))
                .isEqualTo(parse("-"));
        assertThat(PaymentMachine.decide(PaymentStatus.CAPTURED, PaymentTrigger.WORKER_TICK,
                new PaymentContext(false, false, false, false, true))).isEqualTo(parse("flag:QUERY"));
        assertThat(PaymentMachine.decide(PaymentStatus.UNKNOWN, PaymentTrigger.WORKER_TICK, off))
                .isEqualTo(parse("flag:QUERY"));
    }

    @Test
    void aMismatchedPaymentIgnoresEveryTrigger() {
        PaymentContext mismatched = new PaymentContext(true, false, false, true, true);
        for (PaymentStatus state : PaymentStatus.values()) {
            for (PaymentTrigger trigger : PaymentTrigger.values()) {
                assertThat(PaymentMachine.decide(state, trigger, mismatched)).isEqualTo(parse("-"));
            }
        }
    }

    @Test
    void settledIsReachableOnlyThroughAMatchedPostingWithACleanContext() {
        for (PaymentContext ctx : allContexts()) {
            for (PaymentStatus state : PaymentStatus.values()) {
                for (PaymentTrigger trigger : PaymentTrigger.values()) {
                    Decision d = PaymentMachine.decide(state, trigger, ctx);
                    if (d.action() == Action.MOVE && PaymentMachine.target(d.id()) == PaymentStatus.SETTLED) {
                        assertThat(trigger).isEqualTo(PaymentTrigger.POSTED_MATCHED);
                        assertThat(ctx.mismatched()).isFalse();
                    }
                    if (d.action() == Action.MOVE && trigger == PaymentTrigger.ANSWER_NO_MONEY) {
                        assertThat(PaymentMachine.target(d.id())).isEqualTo(PaymentStatus.FAILED);
                    }
                }
            }
        }
    }
}
