package com.ledger.ledgerservice.provider;

import com.ledger.ledgerservice.provider.ProviderPaymentMachine.IllegalTransition;
import com.ledger.ledgerservice.provider.ProviderPaymentMachine.Status;
import com.ledger.ledgerservice.provider.ProviderPaymentMachine.Trigger;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** RFC 0002 section 5.5, cell by cell. "-" is no change; "!" must never happen (or is a 409). */
class ProviderPaymentTransitionTableTest {

    private static final String TABLE = """
            # trigger                 PROCESSING    CAPTURED      SUCCEEDED  FAILED        VOID_PENDING    VOID_ESCALATED
            CARD_CAPTURED             CAPTURED      -             -          VOID_PENDING  -               -
            CARD_NEVER_CAPTURED       FAILED        !             !          -             FAILED          FAILED
            CARD_UNKNOWN              -             -             -          -             -               -
            POSTING_COMMITTED         !             SUCCEEDED     -          !             !               !
            POSTING_IMPOSSIBLE        -             VOID_PENDING  -          -             -               -
            POSTING_CONFLICT_OURS     !             SUCCEEDED     -          -             -               -
            POSTING_CONFLICT_OTHER    !             -             -          -             -               -
            VOID_CONFIRMED            !             !             !          -             FAILED          FAILED
            VOID_NOT_CONFIRMED        !             !             !          -             -               -
            VOID_ATTEMPTS_EXHAUSTED   !             !             !          -             VOID_ESCALATED  -
            RETRY_VOID                !             !             !          !             !               VOID_PENDING
            RESOLVE_TOMBSTONED        FAILED        -             -          -             -               -
            RESOLVE_CAPTURED          CAPTURED      -             -          -             -               -
            RESOLVE_NO_ANSWER         VOID_PENDING  -             -          -             -               -
            """;

    @Test
    void everyStateAndTriggerMatchesTheTable() {
        assertThat(Status.values()).extracting(Enum::name).containsExactly(
                "PROCESSING", "CAPTURED", "SUCCEEDED", "FAILED", "VOID_PENDING", "VOID_ESCALATED");
        List<Trigger> seen = new ArrayList<>();
        for (String line : TABLE.lines().filter(l -> !l.startsWith("#")).toList()) {
            String[] cells = line.trim().split("\\s+");
            Trigger trigger = Trigger.valueOf(cells[0]);
            seen.add(trigger);
            assertThat(cells).as(line).hasSize(1 + Status.values().length);
            for (Status status : Status.values()) {
                assertThat(evaluate(status, trigger)).as("%s in %s", trigger, status)
                        .isEqualTo(cells[1 + status.ordinal()]);
            }
        }
        assertThat(seen).containsExactlyInAnyOrderElementsOf(EnumSet.allOf(Trigger.class));
    }

    private static String evaluate(Status status, Trigger trigger) {
        try {
            return ProviderPaymentMachine.next(status, trigger).map(Enum::name).orElse("-");
        } catch (IllegalTransition e) {
            return "!";
        }
    }
}
