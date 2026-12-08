package com.ledger.ledgerservice.provider;

import com.ledger.ledgerservice.testsupport.StubCardGateway.Scenario;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A void (or the refund that replaces it) gets a new key only after a definitive refusal: after
 * anything else the same key is sent again, so the money cannot go back twice.
 */
class ProviderRetryAfterRefusalIT extends ProviderITBase {

    private UUID owed(String mode) {
        UUID id = voidPending(REFERENCE);
        jdbc.update("UPDATE provider_payment SET void_mode = ? WHERE payment_id = ?", mode, id);
        return id;
    }

    private static String operation(String mode) {
        return mode.equals("VOID") ? "void" : "refund";
    }

    private static String scope(UUID id, String mode) {
        return id + (mode.equals("VOID") ? ":void:" : ":void-refund:");
    }

    private void assertReturnedOnce(UUID id, String key) {
        assertThat(status(id)).isEqualTo("FAILED");
        assertThat(GATEWAY.performed()).filteredOn(k -> k.contains(":void")).containsExactly(key);
        assertThat(webhooksOfType(id, "payment.failed")).isEqualTo(1);
        assertThat(postingsUnder(id)).isZero();
    }

    @ParameterizedTest
    @CsvSource({"VOID", "REFUND"})
    void refusedThenAllowedUsesTheNextKey(String mode) {
        UUID id = owed(mode);
        GATEWAY.scenario(operation(mode), Scenario.DECLINE);
        sweepAgain();
        assertThat(column(id, "void_attempt")).isEqualTo("2");
        assertThat(column(id, "attempts")).isEqualTo("1");

        GATEWAY.scenario(operation(mode), Scenario.SUCCESS);
        sweepAgain();

        assertThat(sent(scope(id, mode) + 1)).hasSize(1);
        assertThat(sent(scope(id, mode) + 2)).hasSize(1);
        assertReturnedOnce(id, scope(id, mode) + 2);
    }

    @ParameterizedTest
    @CsvSource({"VOID", "REFUND"})
    void unknownThenAllowedSendsTheSameKeyAgain(String mode) {
        UUID id = owed(mode);
        GATEWAY.scenario(operation(mode), Scenario.ERROR_500_NOT_APPLIED);
        sweepAgain();
        assertThat(column(id, "void_attempt")).isEqualTo("1");
        assertThat(column(id, "attempts")).isEqualTo("1");

        GATEWAY.scenario(operation(mode), Scenario.SUCCESS);
        sweepAgain();

        assertThat(sent(scope(id, mode) + 1)).hasSize(2);
        assertReturnedOnce(id, scope(id, mode) + 1);
    }

    @ParameterizedTest
    @CsvSource({"409, KEY_TOMBSTONED, 0", "409, IDEMPOTENCY_CONFLICT, 1", "422, KEY_MISMATCH, 1"})
    void aTombstoneOrACallerErrorKeepsTheKey(int httpStatus, String code, int alerted) {
        UUID id = owed("VOID");
        GATEWAY.answer("void", httpStatus, Map.of("code", code));
        double alerts = alerts("GATEWAY_REQUEST_REJECTED");

        sweepAgain();
        sweepAgain();

        assertThat(status(id)).isEqualTo("VOID_PENDING");
        assertThat(column(id, "void_attempt")).isEqualTo("1");
        assertThat(column(id, "attempts")).isEqualTo("2");
        assertThat(sent(id + ":void:1")).hasSize(2);
        assertThat(alerts("GATEWAY_REQUEST_REJECTED")).isEqualTo(alerts + 2 * alerted);
    }

    /** Whatever happens to the first call, one operation succeeds. */
    @ParameterizedTest
    @EnumSource(Scenario.class)
    void neverTwoSuccessfulOperations(Scenario first) {
        for (String mode : new String[]{"VOID", "REFUND"}) {
            GATEWAY.reset();
            UUID id = voidPending(REFERENCE + "-" + mode);
            jdbc.update("UPDATE provider_payment SET void_mode = ? WHERE payment_id = ?", mode, id);
            GATEWAY.scenario(operation(mode), first);
            sweepAgain();
            GATEWAY.scenario(operation(mode), Scenario.SUCCESS);
            sweepAgain();
            sweepAgain();

            boolean refused = first == Scenario.DECLINE || first == Scenario.INSUFFICIENT_FUNDS;
            assertReturnedOnce(id, scope(id, mode) + (refused ? 2 : 1));
        }
    }

    @ParameterizedTest
    @CsvSource({"DECLINE, 21", "ERROR_500_NOT_APPLIED, 1"})
    void retryVoidMovesToANewKeyOnlyAfterARefusal(Scenario scenario, int next) {
        UUID id = owed("VOID");
        GATEWAY.scenario("void", scenario);
        IntStream.range(0, 20).forEach(i -> sweepAgain());
        assertThat(status(id)).isEqualTo("VOID_ESCALATED");
        GATEWAY.scenario("void", Scenario.SUCCESS);

        assertThat(retryVoid(id, "k", "{\"mode\":\"VOID\"}").statusCode()).isEqualTo(202);
        sweepAgain();

        assertReturnedOnce(id, id + ":void:" + next);
    }
}
