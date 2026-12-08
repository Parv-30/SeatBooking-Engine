package com.ledger.ledgerservice.provider;

import com.ledger.ledgerservice.testsupport.StubCardGateway.Scenario;
import org.junit.jupiter.api.Test;

import java.net.http.HttpResponse;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

/** A refund posting is the mirror of its own payment's charge: same accounts swapped, same currency. */
class RefundMirrorsSourceIT extends ProviderITBase {

    private static final String REFUND = "refund:" + REFERENCE;

    private List<String> entries(String ledgerKey) {
        return jdbc.queryForList("SELECT e.direction || ' ' || a.account_ref || ' ' || e.amount_minor || ' ' "
                + "|| e.currency FROM entries e JOIN accounts a ON a.id = e.account_id "
                + "JOIN transactions t ON t.id = e.transaction_id WHERE t.idempotency_key = ? ORDER BY e.direction",
                String.class, ledgerKey);
    }

    @Test
    void aRefundDebitsRevenueAndCreditsClearingAfterExactlyOneCardRefund() {
        UUID payment = succeededPayment(REFERENCE);

        HttpResponse<String> response = refund(payment, REFUND, refundBody(REFUND, 33750));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        assertThat(field(response, "status")).isEqualTo("succeeded");
        UUID refund = UUID.fromString(field(response, "refundId"));
        assertThat(entries("pay:" + payment)).containsExactly(
                "CREDIT " + REVENUE + " 45000 INR", "DEBIT " + CLEARING + " 45000 INR");
        assertThat(entries("rfnd:" + refund)).containsExactly(
                "CREDIT " + CLEARING + " 33750 INR", "DEBIT " + REVENUE + " 33750 INR");
        assertThat(jdbc.queryForObject("SELECT t.id::text || ' ' || t.transaction_type || ' ' || t.reference || ' ' "
                        + "|| (t.metadata ->> 'correlationId') || ' ' || (t.refund_of_transaction_id = c.id) "
                        + "FROM transactions t, transactions c WHERE t.idempotency_key = ? AND c.idempotency_key = ?",
                String.class, "rfnd:" + refund, "pay:" + payment))
                .isEqualTo(field(response, "ledgerTransactionId") + " REFUND " + REFUND + " c1 true");
        assertThat(GATEWAY.performed("refund")).isEqualTo(1);
        assertThat(sent(refund + ":refund:1")).hasSize(1);
        assertThat(GATEWAY.refundedMinor(payment)).isEqualTo(33750);
        assertThat(cap(payment)).isEqualTo("0/33750");
        assertThat(chargeRefundedMinor(payment)).isEqualTo(33750);
        assertThat(get("/v1/payments/" + payment).body()).contains("\"amountRefundedMinor\":33750");
        assertThat(jdbc.queryForObject("SELECT body FROM webhook_event WHERE type = 'refund.succeeded'", String.class))
                .contains("\"objectId\":\"" + refund + "\"", "\"paymentId\":\"" + payment + "\"",
                        "\"reference\":\"" + REFUND + "\"", "\"amountMinor\":33750",
                        "\"ledgerTransactionId\":\"" + field(response, "ledgerTransactionId") + "\"");
    }

    /** A card refund done, the posting still to come. */
    private UUID cardRefunded(UUID payment) {
        doThrow(new IllegalStateException("crash")).when(crashHooks).at(eq("before-refund-posting"), any());
        UUID refund = newRefund(payment, REFUND, 9000);
        reset(crashHooks);
        assertThat(refundColumn(refund, "card_refunded")).isEqualTo("true");
        assertThat(refundColumn(refund, "status")).isEqualTo("PROCESSING");
        return refund;
    }

    @Test
    void aRecordedChargeThatIsNotThePaymentsOwnIsNeverRefundedInTheLedger() {
        UUID other = succeededPayment("b-other");
        UUID payment = succeededPayment(REFERENCE);
        UUID refund = cardRefunded(payment);
        jdbc.update("UPDATE provider_payment SET ledger_transaction_id = "
                + "(SELECT ledger_transaction_id FROM provider_payment WHERE payment_id = ?) WHERE payment_id = ?",
                other, payment);
        double before = alerts("REFUND_ESCALATED");

        sweepAgain();

        assertThat(refundColumn(refund, "status")).isEqualTo("ESCALATED");
        assertThat(chargeRefundedMinor(other)).isZero();
        assertThat(refundPostings(payment) + refundPostings(other)).isZero();
        assertThat(cap(payment)).isEqualTo("9000/0");
        assertThat(alerts("REFUND_ESCALATED")).isEqualTo(before + 1);
    }

    @Test
    void anotherTransactionUnderTheRefundsLedgerKeyEscalatesAndSettlesNothing() {
        UUID payment = succeededPayment(REFERENCE);
        UUID refund = cardRefunded(payment);
        jdbc.update("INSERT INTO transactions (id, idempotency_key, request_payload_hash) VALUES (?, ?, ?)",
                UUID.randomUUID(), "rfnd:" + refund, "0".repeat(64));
        double before = alerts("LEDGER_KEY_CONFLICT");

        sweepAgain();

        assertThat(refundColumn(refund, "status")).isEqualTo("ESCALATED");
        assertThat(refundColumn(refund, "ledger_transaction_id")).isNull();
        assertThat(cap(payment)).isEqualTo("9000/0");
        assertThat(alerts("LEDGER_KEY_CONFLICT")).isEqualTo(before + 1);
    }

    @Test
    void aShortRevenueBalanceIsTriedAgainAndNotEscalatedAtOnce() {
        UUID payment = succeededPayment(REFERENCE);
        GATEWAY.scenario("refund", Scenario.SUCCESS);
        long balance = jdbc.queryForObject("SELECT balance_minor FROM accounts WHERE account_ref = ?", Long.class,
                REVENUE);
        jdbc.update("UPDATE accounts SET balance_minor = 0 WHERE account_ref = ?", REVENUE);
        UUID refund;
        try {
            refund = newRefund(payment, REFUND, 9000);
            assertThat(refundColumn(refund, "status")).isEqualTo("PROCESSING");
            assertThat(refundColumn(refund, "attempts")).isEqualTo("1");
        } finally {
            jdbc.update("UPDATE accounts SET balance_minor = ? WHERE account_ref = ?", balance, REVENUE);
        }

        sweepAgain();

        assertThat(refundColumn(refund, "status")).isEqualTo("SUCCEEDED");
        assertThat(GATEWAY.performed("refund")).isEqualTo(1);
    }
}
