package com.ledger.ledgerservice.provider;

import com.ledger.ledgerservice.provider.PaymentPostingService.PostOutcome;
import com.ledger.ledgerservice.service.IdempotencyHasher;
import com.ledger.ledgerservice.service.PostingOptions;
import com.ledger.ledgerservice.service.TransactionPoster;
import com.ledger.ledgerservice.testsupport.ProviderPostingFixture;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProviderPostingIT extends ProviderITBase {

    @Autowired TransactionPoster poster;
    @Autowired IdempotencyHasher hasher;

    private ProviderPostingFixture ledger() {
        return new ProviderPostingFixture(poster, hasher, jdbc);
    }

    @Test
    void postsCharge() {
        UUID id = capturedPayment(REFERENCE);
        long clearing = ledger().balance(CLEARING);
        long revenue = ledger().balance(REVENUE);

        assertThat(posting.post(id)).isEqualTo(PostOutcome.POSTED);

        assertThat(status(id)).isEqualTo("SUCCEEDED");
        assertThat(ledger().balance(CLEARING)).isEqualTo(clearing - 45000);
        assertThat(ledger().balance(REVENUE)).isEqualTo(revenue + 45000);
        Map<String, Object> charge = jdbc.queryForMap("""
                SELECT id, transaction_type, reference, charged_minor, metadata->>'bookingId' AS booking, description
                  FROM transactions WHERE idempotency_key = ?""", "pay:" + id);
        assertThat(charge).containsEntry("transaction_type", "CHARGE").containsEntry("reference", REFERENCE)
                .containsEntry("charged_minor", 45000L).containsEntry("booking", REFERENCE)
                .containsEntry("description", "payment " + id);
        assertThat(jdbc.queryForObject("SELECT ledger_transaction_id FROM provider_payment", UUID.class))
                .isEqualTo(charge.get("id"));
        assertThat(jdbc.queryForObject("SELECT type FROM webhook_event", String.class)).isEqualTo("payment.succeeded");
        assertThat(jdbc.queryForObject("SELECT body FROM webhook_event", String.class)).contains(
                "\"data\":{\"objectId\":\"" + id + "\",\"paymentId\":\"" + id + "\",\"reference\":\"" + REFERENCE
                        + "\",\"status\":\"succeeded\",\"attention\":false,\"amountMinor\":45000,\"currency\":\"INR\","
                        + "\"method\":\"CARD\",\"ledgerTransactionId\":\"" + charge.get("id")
                        + "\",\"metadata\":{\"bookingId\":\"" + REFERENCE + "\"}}");

        assertThat(posting.post(id)).isEqualTo(PostOutcome.NOT_ALLOWED);
        assertThat(payments.postingExhausted(id)).isFalse();
        assertThat(postingsUnder(id)).isEqualTo(1);
        assertThat(webhooksFor(id)).isEqualTo(1);
    }

    @Test
    void twoReplicasPostOnce() {
        for (int round = 0; round < 20; round++) {
            UUID id = capturedPayment("ref-" + round);

            List<Object> results = race(List.of(() -> posting.post(id), () -> posting.post(id)));

            assertThat(results).containsExactlyInAnyOrder(PostOutcome.POSTED, PostOutcome.NOT_ALLOWED);
            assertThat(postingsUnder(id)).isEqualTo(1);
            assertThat(webhooksFor(id)).isEqualTo(1);
        }
    }

    @Test
    void onlyACapturedPaymentIsPosted() {
        UUID id = capturedPayment(REFERENCE);
        for (String other : List.of("PROCESSING", "FAILED", "VOID_PENDING", "VOID_ESCALATED")) {
            setStatus(id, other);

            assertThat(posting.post(id)).as(other).isEqualTo(PostOutcome.NOT_ALLOWED);
            assertThat(payments.postingExhausted(id)).as(other).isFalse();
            assertThat(status(id)).isEqualTo(other);
        }
        assertThat(postingsUnder(id)).isZero();
        assertThat(webhooksFor(id)).isZero();
    }

    /** A crash between the steps: whichever step fails, nothing of the posting remains. */
    @Test
    void aFailureAnywhereInThePostingLeavesNothingAndItCanBeRetried() {
        UUID id = capturedPayment(REFERENCE);
        long revenue = ledger().balance(REVENUE);
        jdbc.execute("CREATE OR REPLACE FUNCTION test_crash() RETURNS trigger LANGUAGE plpgsql AS "
                + "$$ BEGIN RAISE EXCEPTION 'crash'; END $$");
        Map<String, String> points = Map.of("provider_payment", "AFTER UPDATE", "webhook_event", "AFTER INSERT");
        points.forEach((table, event) -> {
            jdbc.execute("CREATE TRIGGER test_crash " + event + " ON " + table
                    + " FOR EACH ROW EXECUTE FUNCTION test_crash()");
            try {
                assertThatThrownBy(() -> posting.post(id)).as(table).hasMessageContaining("crash");
            } finally {
                jdbc.execute("DROP TRIGGER test_crash ON " + table);
            }
            assertThat(status(id)).isEqualTo("CAPTURED");
            assertThat(postingsUnder(id)).isZero();
            assertThat(webhooksFor(id)).isZero();
            assertThat(ledger().balance(REVENUE)).isEqualTo(revenue);
        });

        assertThat(posting.post(id)).isEqualTo(PostOutcome.POSTED);
        assertThat(postingsUnder(id)).isEqualTo(1);
        assertThat(webhooksFor(id)).isEqualTo(1);
    }

    @Test
    void aFrozenAccountMakesThePostingImpossibleAndThePaymentIsVoided() {
        UUID id = capturedPayment(REFERENCE);
        jdbc.update("UPDATE accounts SET status = 'FROZEN' WHERE account_ref = ?", REVENUE);

        assertThat(posting.post(id)).isEqualTo(PostOutcome.IMPOSSIBLE);

        assertThat(status(id)).isEqualTo("VOID_PENDING");
        assertThat(postingsUnder(id)).isZero();
        assertThat(webhooksFor(id)).isZero();
    }

    /** Another reference under the key: the poster replays it (same amount) or refuses it. */
    @Test
    void conflictNeverVoids() {
        for (long amount : new long[]{45000, 999}) {
            UUID id = capturedPayment("ref-" + amount);
            ledger().post(CLEARING, REVENUE, amount, "CHARGE", "pay:" + id,
                    PostingOptions.charging("someone-else", "{}"));
            double alerts = alerts("LEDGER_KEY_CONFLICT");

            assertThat(posting.post(id)).as("%d", amount).isEqualTo(PostOutcome.CONFLICT);

            assertThat(status(id)).isEqualTo("CAPTURED");
            assertThat(alerts("LEDGER_KEY_CONFLICT")).isEqualTo(alerts + 1);
            assertThat(payments.postingExhausted(id)).isFalse();
            assertThat(status(id)).isEqualTo("CAPTURED");
            assertThat(webhooksFor(id)).isZero();
            assertThat(postingsUnder(id)).isEqualTo(1);
        }
    }

    /** Our own reference with another amount is not our posting either. */
    @Test
    void aPostingOfAnotherAmountIsNotOurs() {
        UUID id = capturedPayment(REFERENCE);
        ledger().post(CLEARING, REVENUE, 999, "CHARGE", "pay:" + id, PostingOptions.charging(REFERENCE, "{}"));

        assertThat(posting.post(id)).isEqualTo(PostOutcome.CONFLICT);

        assertThat(status(id)).isEqualTo("CAPTURED");
        assertThat(webhooksFor(id)).isZero();
    }

    @Test
    void ourOwnPostingFoundUnderTheKeyCompletesThePaymentOnce() {
        UUID id = capturedPayment(REFERENCE);
        UUID transaction = ledger().post(CLEARING, REVENUE, 45000, "CHARGE", "pay:" + id,
                PostingOptions.charging(REFERENCE, "{}"));
        long revenue = ledger().balance(REVENUE);

        assertThat(posting.post(id)).isEqualTo(PostOutcome.POSTED);

        assertThat(status(id)).isEqualTo("SUCCEEDED");
        assertThat(jdbc.queryForObject("SELECT ledger_transaction_id FROM provider_payment", UUID.class))
                .isEqualTo(transaction);
        assertThat(ledger().balance(REVENUE)).isEqualTo(revenue);
        assertThat(webhooksFor(id)).isEqualTo(1);
    }
}
