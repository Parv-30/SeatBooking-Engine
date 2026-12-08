package com.ledger.ledgerservice.provider;

import com.ledger.ledgerservice.testsupport.StubCardGateway.Scenario;
import org.junit.jupiter.api.Test;

import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;

import static org.assertj.core.api.Assertions.assertThat;

/** The cap and the one-refund-per-key rule under concurrent callers. */
class ProviderRefundCapConcurrencyIT extends ProviderITBase {

    @SuppressWarnings("unchecked")
    private static List<HttpResponse<String>> responses(List<Object> results) {
        assertThat(results).allMatch(r -> r instanceof HttpResponse<?>);
        return results.stream().map(r -> (HttpResponse<String>) r).toList();
    }

    @Test
    void tenConcurrentRefundsOfAFifthEachAcceptExactlyFive() {
        UUID payment = succeededPayment(REFERENCE);
        List<Callable<?>> tasks = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            String reference = "refund-" + i;
            tasks.add(() -> refund(payment, reference, refundBody(reference, 9000)));
        }

        List<HttpResponse<String>> responses = responses(race(tasks));

        assertThat(responses).filteredOn(r -> r.statusCode() == 201).hasSize(5);
        assertThat(responses).filteredOn(r -> r.statusCode() == 422).hasSize(5).allSatisfy(r ->
                assertThat(r.body()).contains("\"code\":\"REFUND_EXCEEDS_PAYMENT\"", "\"remainingMinor\":0"));
        sweepAgain();
        assertThat(cap(payment)).isEqualTo("0/45000");
        assertThat(chargeRefundedMinor(payment)).isEqualTo(45000);
        assertThat(refundPostings(payment)).isEqualTo(5);
        assertThat(GATEWAY.refundedMinor(payment)).isEqualTo(45000);
        assertThat(count("SELECT COUNT(*) FROM provider_refund")).isEqualTo(5);
    }

    @Test
    void concurrentCreatesWithOneKeyMakeOneRefund() {
        UUID payment = succeededPayment(REFERENCE);
        List<Callable<?>> tasks = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            tasks.add(() -> refund(payment, "r1", refundBody("r1", 45000)));
        }

        List<HttpResponse<String>> responses = responses(race(tasks));

        assertThat(responses).filteredOn(r -> r.statusCode() == 201).hasSize(1);
        assertThat(responses).filteredOn(r -> r.statusCode() == 200).hasSize(7);
        assertThat(responses.stream().map(r -> field(r, "refundId")).distinct()).hasSize(1);
        assertThat(cap(payment)).isEqualTo("0/45000");
        assertThat(refundPostings(payment)).isEqualTo(1);
        assertThat(GATEWAY.performed("refund")).isEqualTo(1);
    }

    @Test
    void oneKeyUsedForTwoReferencesAtOnceReservesOnce() {
        UUID payment = succeededPayment(REFERENCE);
        GATEWAY.scenario("refund", Scenario.ERROR_500_NOT_APPLIED);
        for (int round = 0; round < 10; round++) {
            String key = "shared-" + round;
            String first = "a-" + round;
            String second = "b-" + round;

            List<HttpResponse<String>> responses = responses(race(List.of(
                    () -> refund(payment, key, refundBody(first, 100)),
                    () -> refund(payment, key, refundBody(second, 100)))));

            assertThat(responses).extracting(HttpResponse::statusCode).containsExactlyInAnyOrder(201, 409);
        }
        assertThat(cap(payment)).isEqualTo("1000/0");
    }

    @Test
    void concurrentSweepsAndRetriesRefundTheCardOnceAndPostOnce() {
        UUID payment = succeededPayment(REFERENCE);
        GATEWAY.scenario("refund", Scenario.ERROR_500_NOT_APPLIED);
        UUID refund = newRefund(payment, "r1", 9000);
        GATEWAY.scenario("refund", Scenario.SUCCESS);
        List<Callable<?>> tasks = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            tasks.add(() -> {
                makeAllDue();
                return sweep.sweepDue();
            });
            String key = "retry-" + i;
            tasks.add(() -> retryRefund(refund, key).statusCode());
        }

        assertThat(race(tasks)).noneMatch(r -> r instanceof Exception);
        sweepAgain();

        assertThat(refundColumn(refund, "status")).isEqualTo("SUCCEEDED");
        assertThat(GATEWAY.performed("refund")).isEqualTo(1);
        assertThat(refundPostings(payment)).isEqualTo(1);
        assertThat(cap(payment)).isEqualTo("0/9000");
        assertThat(count("SELECT COUNT(*) FROM webhook_event WHERE type = 'refund.succeeded'")).isEqualTo(1);
    }

    @Test
    void concurrentRetriesOfAFailedRefundReserveTheCapOnce() {
        UUID payment = succeededPayment(REFERENCE);
        GATEWAY.scenario("refund", Scenario.DECLINE);
        UUID refund = newRefund(payment, "r1", 9000);
        assertThat(cap(payment)).isEqualTo("0/0");
        List<Callable<?>> tasks = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            String key = "retry-" + i;
            tasks.add(() -> retryRefund(refund, key));
        }

        assertThat(responses(race(tasks))).allSatisfy(r -> assertThat(r.statusCode()).as(r.body()).isEqualTo(202));

        assertThat(cap(payment)).isEqualTo("9000/0");
    }

    @Test
    void aFailedRefundCannotBeReopenedOnceAnotherHasTakenTheRoom() {
        UUID payment = succeededPayment(REFERENCE);
        GATEWAY.scenario("refund", Scenario.DECLINE);
        UUID refused = newRefund(payment, "r1", 30000);
        GATEWAY.scenario("refund", Scenario.SUCCESS);
        newRefund(payment, "r2", 20000);

        HttpResponse<String> retry = retryRefund(refused, "k");

        assertThat(retry.statusCode()).isEqualTo(422);
        assertThat(retry.body()).contains("\"code\":\"REFUND_EXCEEDS_PAYMENT\"", "\"remainingMinor\":25000");
        assertThat(refundColumn(refused, "status")).isEqualTo("FAILED");
        assertThat(cap(payment)).isEqualTo("0/20000");
    }
}
