package dev.seatflow.payment.app;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.payment.app.BookingMoney.Check;
import dev.seatflow.payment.app.BookingMoney.Entries;
import dev.seatflow.payment.app.BookingMoney.Side;
import dev.seatflow.payment.provider.ProviderModels.PaymentReport;
import dev.seatflow.payment.provider.ProviderModels.Posting;
import dev.seatflow.payment.provider.ProviderModels.ProviderRefund;
import dev.seatflow.payment.store.PaymentStore;
import dev.seatflow.payment.store.RefundStore;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class MoneyChecksTest {

    private static final UUID TXN = UUID.randomUUID();

    private static PaymentStore.Money ours(String status) {
        return new PaymentStore.Money(UUID.randomUUID(), status, 45000, null, 0, UUID.randomUUID(),
                "SETTLED".equals(status) ? TXN : null, null, null);
    }

    private static RefundStore.Money oursRefund(String status) {
        return new RefundStore.Money(UUID.randomUUID(), "refund:x", status, 33750, 11250, 75, "CUSTOMER", null, null);
    }

    private static Side<PaymentReport> payment(String status, long amount) {
        return Side.found(new PaymentReport(UUID.randomUUID(), status, amount, "INR", 0, TXN, null, false));
    }

    private static Side<ProviderRefund> refund(String status, long amount) {
        return Side.found(new ProviderRefund(UUID.randomUUID(), UUID.randomUUID(), "refund:x", status, amount, "INR",
                UUID.randomUUID(), null, false));
    }

    private static Posting charge() {
        return new Posting(TXN, "CHARGE", 45000, "INR", "2026-12-07T10:00:00Z");
    }

    private static Posting back(long amount) {
        return new Posting(UUID.randomUUID(), "REFUND", amount, "INR", "2026-12-07T11:00:00Z");
    }

    private static Entries all(Posting... items) {
        return new Entries("COMPLETE", List.of(items));
    }

    private static List<String> results(List<Check> checks) {
        return checks.stream().map(c -> c.subject() + "=" + c.result()).toList();
    }

    @Test
    void aSettledPaymentAndRefundMatchTheProvider() {
        var checks = MoneyChecks.of(ours("SETTLED"), oursRefund("SETTLED"), payment("succeeded", 45000),
                refund("succeeded", 33750), all(charge(), back(33750)));
        assertThat(results(checks)).containsExactly("CHARGE=MATCH", "REFUND=MATCH", "CHARGE_ENTRY=MATCH",
                "REFUND_ENTRY=MATCH");
        assertThat(checks.get(1).seatflowPaise()).isEqualTo(33750);
        assertThat(checks.get(1).providerPaise()).isEqualTo(33750);
    }

    @Test
    void anotherAmountOrASecondRefundEntryIsAMismatch() {
        assertThat(results(MoneyChecks.of(ours("SETTLED"), null, payment("succeeded", 44000), Side.none(),
                all(charge())))).containsExactly("CHARGE=MISMATCH", "CHARGE_ENTRY=MATCH");
        assertThat(results(MoneyChecks.of(ours("SETTLED"), oursRefund("SETTLED"), payment("succeeded", 45000),
                refund("succeeded", 33750), all(charge(), back(33750), back(33750)))))
                .contains("REFUND_ENTRY=MISMATCH");
    }

    @Test
    void aSettledPaymentWithoutItsEntryIsAMismatch() {
        assertThat(results(MoneyChecks.of(ours("SETTLED"), null, payment("succeeded", 45000), Side.none(), all())))
                .containsExactly("CHARGE=MATCH", "CHARGE_ENTRY=MISMATCH");
    }

    @Test
    void workStillInProgressIsNotSettledRatherThanWrong() {
        assertThat(results(MoneyChecks.of(ours("UNKNOWN"), null, payment("processing", 45000), Side.none(), all())))
                .containsExactly("CHARGE=PENDING", "CHARGE_ENTRY=PENDING");
        assertThat(results(MoneyChecks.of(ours("SETTLED"), oursRefund("PENDING"), payment("succeeded", 45000),
                refund("succeeded", 33750), all(charge(), back(33750)))))
                .contains("REFUND=PENDING", "REFUND_ENTRY=PENDING");
    }

    @Test
    void moneyTheProviderHoldsForAFailedOrUnknownPaymentIsAMismatch() {
        assertThat(results(MoneyChecks.of(ours("FAILED"), null, payment("succeeded", 45000), Side.none(),
                all(charge())))).containsExactly("CHARGE=MISMATCH", "CHARGE_ENTRY=MISMATCH");
        assertThat(results(MoneyChecks.of(null, null, payment("succeeded", 45000), Side.none(), all(charge()))))
                .containsExactly("CHARGE=MISMATCH", "CHARGE_ENTRY=MISMATCH");
        assertThat(results(MoneyChecks.of(ours("FAILED"), null, Side.none(), Side.none(), all())))
                .containsExactly("CHARGE=MATCH", "CHARGE_ENTRY=MATCH");
    }

    @Test
    void nothingIsGuessedWhenTheProviderDidNotAnswer() {
        var checks = MoneyChecks.of(ours("SETTLED"), oursRefund("SETTLED"), Side.unavailable(), Side.unavailable(),
                new Entries("UNAVAILABLE", List.of()));
        assertThat(results(checks)).containsExactly("CHARGE=UNKNOWN", "REFUND=UNKNOWN", "CHARGE_ENTRY=UNKNOWN",
                "REFUND_ENTRY=UNKNOWN");
        assertThat(checks).allSatisfy(c -> assertThat(c.providerPaise()).isNull());
        assertThat(results(MoneyChecks.of(ours("SETTLED"), null, payment("succeeded", 45000), Side.none(),
                new Entries("PARTIAL", List.of())))).containsExactly("CHARGE=MATCH", "CHARGE_ENTRY=UNKNOWN");
    }

    @Test
    void noRecordsOnEitherSideMeansNothingToCompare() {
        assertThat(MoneyChecks.of(null, null, Side.none(), Side.none(), all())).isEmpty();
    }
}
