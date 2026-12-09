package dev.seatflow.payment.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.seatflow.events.Actor;
import dev.seatflow.platform.outbox.EventDraft;
import dev.seatflow.payment.store.PaymentRow;
import java.util.UUID;

/** Drafts of the payment.events this service publishes for create and booking closure. Payloads never carry card data. */
final class PaymentEvents {

    static final String TOPIC = "payment.events";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Actor SYSTEM = new Actor("payment-service", "system");

    private PaymentEvents() {
    }

    static EventDraft initiated(PaymentRow row, String currency) {
        var payload = JSON.createObjectNode().put("paymentId", row.paymentId().toString())
                .put("bookingId", row.bookingId().toString()).put("amountPaise", row.amountPaise())
                .put("currency", currency);
        return new EventDraft("PaymentInitiated", row.paymentId().toString(), SYSTEM, null, payload.toString());
    }

    static EventDraft failed(UUID paymentId, UUID bookingId, String failureCode, String causationId) {
        var payload = JSON.createObjectNode().put("paymentId", paymentId.toString())
                .put("bookingId", bookingId.toString()).put("failureCode", failureCode);
        return new EventDraft("PaymentFailed", paymentId.toString(), SYSTEM, causationId, payload.toString());
    }

    static EventDraft refundCreated(UUID refundId, PaymentRow row, long amountPaise, String causationId) {
        var payload = JSON.createObjectNode().put("refundId", refundId.toString())
                .put("paymentId", row.paymentId().toString()).put("bookingId", row.bookingId().toString())
                .put("amountPaise", amountPaise);
        return new EventDraft("RefundCreated", row.paymentId().toString(), SYSTEM, causationId, payload.toString());
    }

    static EventDraft refundRejected(UUID refundId, PaymentRow row, String reason, long amountPaise,
                                     Long requestedPaise, String causationId) {
        var payload = JSON.createObjectNode().put("refundId", refundId.toString())
                .put("paymentId", row.paymentId().toString()).put("bookingId", row.bookingId().toString())
                .put("reason", reason).put("amountPaise", amountPaise);
        if (requestedPaise != null) {
            payload.put("requestedPaise", requestedPaise);
        }
        return new EventDraft("RefundRejected", row.paymentId().toString(), SYSTEM, causationId, payload.toString());
    }

    static EventDraft captured(PaymentRow row, String causationId) {
        var payload = JSON.createObjectNode().put("paymentId", row.paymentId().toString())
                .put("bookingId", row.bookingId().toString()).put("amountPaise", row.amountPaise());
        return new EventDraft("PaymentCaptured", row.paymentId().toString(), SYSTEM, causationId, payload.toString());
    }

    static EventDraft outcomeUnknown(UUID paymentId, UUID bookingId, String causationId) {
        var payload = JSON.createObjectNode().put("paymentId", paymentId.toString())
                .put("bookingId", bookingId.toString());
        return new EventDraft("PaymentOutcomeUnknown", paymentId.toString(), SYSTEM, causationId, payload.toString());
    }

    /** The SeatFlow record of the provider's matched confirmation (project-rules.md invariant 2). */
    static EventDraft ledgerPosted(PaymentRow row, UUID ledgerTransactionId, String via, String causationId) {
        var payload = JSON.createObjectNode().put("ledgerTransactionId", ledgerTransactionId.toString())
                .put("reference", row.bookingId().toString()).put("transactionType", "CHARGE")
                .put("amountPaise", row.amountPaise()).put("currency", "INR").put("via", via)
                .put("paymentId", row.paymentId().toString()).put("bookingId", row.bookingId().toString());
        return new EventDraft("LedgerTransactionPosted", row.paymentId().toString(), SYSTEM, causationId,
                payload.toString());
    }

    static EventDraft settled(PaymentRow row, UUID ledgerTransactionId, boolean refundForced, String causationId) {
        var payload = JSON.createObjectNode().put("paymentId", row.paymentId().toString())
                .put("bookingId", row.bookingId().toString()).put("amountPaise", row.amountPaise())
                .put("currency", "INR").put("ledgerTransactionId", ledgerTransactionId.toString())
                .put("refundForced", refundForced);
        return new EventDraft("PaymentSettled", row.paymentId().toString(), SYSTEM, causationId, payload.toString());
    }

    /** P10: a posted record whose amount or currency is not the expected one (RFC 0002 5.2, D15). */
    static EventDraft mismatched(PaymentRow row, UUID ledgerTransactionId, long postedPaise, String postedCurrency,
                                 String causationId) {
        var payload = JSON.createObjectNode().put("paymentId", row.paymentId().toString())
                .put("bookingId", row.bookingId().toString()).put("expectedPaise", row.amountPaise())
                .put("expectedCurrency", "INR").put("postedPaise", postedPaise).put("postedCurrency", postedCurrency)
                .put("ledgerTransactionId", ledgerTransactionId.toString());
        return new EventDraft("PaymentMismatched", row.paymentId().toString(), SYSTEM, causationId, payload.toString());
    }

    /** A refund that is created already needing a human (nothing can be sent to the provider for it). */
    static EventDraft refundFailedEscalated(UUID refundId, PaymentRow row, String reason, String causationId) {
        var payload = JSON.createObjectNode().put("refundId", refundId.toString())
                .put("paymentId", row.paymentId().toString()).put("bookingId", row.bookingId().toString())
                .put("reason", reason);
        return new EventDraft("RefundFailedEscalated", row.paymentId().toString(), SYSTEM, causationId,
                payload.toString());
    }

    // ---- refund execution (RFC 0002 5.3) -----------------------------------------------------------------------

    private static EventDraft refundEvent(String type, UUID refundId, UUID paymentId, UUID bookingId, long amountPaise,
                                          Actor actor, String causationId, java.util.function.Consumer<
                                          com.fasterxml.jackson.databind.node.ObjectNode> extra) {
        var payload = JSON.createObjectNode().put("refundId", refundId.toString())
                .put("paymentId", paymentId.toString()).put("bookingId", bookingId.toString())
                .put("amountPaise", amountPaise);
        extra.accept(payload);
        return new EventDraft(type, paymentId.toString(), actor, causationId, payload.toString());
    }

    /** R4. */
    static EventDraft refundUnknown(UUID refundId, UUID paymentId, UUID bookingId, long amountPaise) {
        return refundEvent("RefundUnknown", refundId, paymentId, bookingId, amountPaise, SYSTEM, null, p -> { });
    }

    /** R5: the refund as the ledger posted it. */
    static EventDraft refundSettled(UUID refundId, UUID paymentId, UUID bookingId, long amountPaise,
                                    UUID ledgerTransactionId) {
        return refundEvent("RefundSettled", refundId, paymentId, bookingId, amountPaise, SYSTEM, null,
                p -> p.put("ledgerTransactionId", ledgerTransactionId.toString()));
    }

    /** R5: the SeatFlow record of the provider's matched refund posting. */
    static EventDraft refundLedgerPosted(String reference, UUID paymentId, UUID bookingId, long amountPaise,
                                         UUID ledgerTransactionId, String via) {
        var payload = JSON.createObjectNode().put("ledgerTransactionId", ledgerTransactionId.toString())
                .put("reference", reference).put("transactionType", "REFUND").put("amountPaise", amountPaise)
                .put("currency", "INR").put("via", via).put("paymentId", paymentId.toString())
                .put("bookingId", bookingId.toString());
        return new EventDraft("LedgerTransactionPosted", paymentId.toString(), SYSTEM, null, payload.toString());
    }

    /** R6. */
    static EventDraft refundEscalated(UUID refundId, UUID paymentId, UUID bookingId, String reason) {
        var payload = JSON.createObjectNode().put("refundId", refundId.toString())
                .put("paymentId", paymentId.toString()).put("bookingId", bookingId.toString()).put("reason", reason);
        return new EventDraft("RefundFailedEscalated", paymentId.toString(), SYSTEM, null, payload.toString());
    }

    /** R7: the admin who retried is the actor. */
    static EventDraft refundRetried(UUID refundId, UUID paymentId, UUID bookingId, long amountPaise, Actor admin,
                                    String reasonCode) {
        return refundEvent("RefundRetried", refundId, paymentId, bookingId, amountPaise, admin, null, p -> {
            if (reasonCode != null) {
                p.put("reasonCode", reasonCode);
            }
        });
    }

    /** An admin asked the provider to reopen an escalated void; the admin is the actor. */
    static EventDraft paymentVoidRetried(UUID paymentId, UUID bookingId, String mode, Actor admin, String reasonCode) {
        var payload = JSON.createObjectNode().put("paymentId", paymentId.toString())
                .put("bookingId", bookingId.toString()).put("mode", mode).put("reasonCode", reasonCode);
        return new EventDraft("PaymentVoidRetried", paymentId.toString(), admin, null, payload.toString());
    }

    /** A new refund policy version became the active one. */
    static EventDraft policyPublished(UUID policyId, int version, Actor admin) {
        var payload = JSON.createObjectNode().put("policyId", policyId.toString()).put("policyVersion", version);
        return new EventDraft("RefundPolicyPublished", policyId.toString(), admin, null, payload.toString());
    }
}
