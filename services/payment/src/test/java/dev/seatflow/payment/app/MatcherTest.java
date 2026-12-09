package dev.seatflow.payment.app;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.payment.app.Matcher.Match;
import dev.seatflow.payment.domain.PaymentStatus;
import dev.seatflow.payment.provider.ProviderModels.ProviderPayment;
import dev.seatflow.payment.store.PaymentRow;
import dev.seatflow.payment.store.PaymentWork;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** RFC 0002 5.2 match: reference, ids and ledger transaction decide "ours"; then amount and currency. */
class MatcherTest {

    private static final UUID BOOKING = UUID.randomUUID();
    private static final UUID PROVIDER = UUID.randomUUID();
    private static final UUID TXN = UUID.randomUUID();

    private static PaymentWork work(UUID providerPaymentId, UUID ledgerTxn) {
        PaymentRow row = new PaymentRow(UUID.randomUUID(), BOOKING, "u", PaymentStatus.CAPTURE_PENDING, 45000,
                Instant.now(), null, ledgerTxn, null, null, false, null, 0, 0);
        return new PaymentWork(row, 0, providerPaymentId, null, 0, "c", "t");
    }

    private static ProviderPayment record(String reference, UUID paymentId, long amount, String currency, UUID txn) {
        return new ProviderPayment(paymentId, reference, "succeeded", amount, currency, txn, null, false);
    }

    private static final String REF = BOOKING.toString();

    @Test
    void aRecordOfTheRightReferenceAmountCurrencyAndTransactionMatches() {
        assertThat(Matcher.match(work(null, null), record(REF, PROVIDER, 45000, "INR", TXN))).isEqualTo(Match.MATCHED);
        assertThat(Matcher.match(work(PROVIDER, TXN), record(REF, PROVIDER, 45000, "INR", TXN))).isEqualTo(Match.MATCHED);
    }

    @Test
    void anotherReferencePaymentIdOrTransactionIsAnotherRecord() {
        assertThat(Matcher.match(work(null, null), record(UUID.randomUUID().toString(), PROVIDER, 45000, "INR", TXN)))
                .isEqualTo(Match.OTHER);
        assertThat(Matcher.match(work(PROVIDER, null), record(REF, UUID.randomUUID(), 45000, "INR", TXN)))
                .isEqualTo(Match.OTHER);
        assertThat(Matcher.match(work(PROVIDER, TXN), record(REF, PROVIDER, 45000, "INR", UUID.randomUUID())))
                .isEqualTo(Match.OTHER);
        assertThat(Matcher.match(work(null, null), record(REF, PROVIDER, 45000, "INR", null))).isEqualTo(Match.OTHER);
        assertThat(Matcher.match(work(null, null), record(REF, null, 45000, "INR", TXN))).isEqualTo(Match.OTHER);
    }

    @Test
    void anotherAmountOrCurrencyOfOurRecordIsAWrongAmountNeverAMatch() {
        assertThat(Matcher.match(work(null, null), record(REF, PROVIDER, 44999, "INR", TXN))).isEqualTo(Match.WRONG_AMOUNT);
        assertThat(Matcher.match(work(null, null), record(REF, PROVIDER, 50000, "INR", TXN))).isEqualTo(Match.WRONG_AMOUNT);
        assertThat(Matcher.match(work(null, null), record(REF, PROVIDER, 45000, "USD", TXN))).isEqualTo(Match.WRONG_AMOUNT);
        assertThat(Matcher.match(work(null, null), record(REF, PROVIDER, 45000, null, TXN))).isEqualTo(Match.WRONG_AMOUNT);
    }

    @Test
    void identityIsJudgedBeforeTheAmount() {
        // another payment's record with another amount is not "wrong amount of ours": it is not ours
        assertThat(Matcher.match(work(null, null), record(UUID.randomUUID().toString(), PROVIDER, 1, "USD", TXN)))
                .isEqualTo(Match.OTHER);
    }
}
