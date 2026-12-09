package dev.seatflow.payment.webhook;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.seatflow.payment.app.Matcher;
import dev.seatflow.payment.app.PaymentTransitions;
import dev.seatflow.payment.app.RefundTransitions;
import dev.seatflow.payment.provider.ProviderModels.ProviderRefund;
import dev.seatflow.payment.provider.RefundAnswer;
import dev.seatflow.payment.store.RefundStore;
import dev.seatflow.payment.store.RefundWork;
import dev.seatflow.payment.app.PaymentTransitions.Via;
import dev.seatflow.payment.domain.Decision;
import dev.seatflow.payment.provider.ProviderAnswer;
import dev.seatflow.payment.provider.ProviderAnswer.NoMoney;
import dev.seatflow.payment.provider.ProviderAnswer.Processing;
import dev.seatflow.payment.provider.ProviderAnswer.Succeeded;
import dev.seatflow.payment.provider.ProviderModels.ProviderPayment;
import dev.seatflow.payment.store.Locks;
import dev.seatflow.payment.store.PaymentStore;
import dev.seatflow.payment.store.PaymentWork;
import dev.seatflow.payment.store.WebhookStore;
import dev.seatflow.platform.inbox.InboxGuard;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Applies one authentic, fresh provider webhook (RFC 0002 9.7) in a single transaction, so the caller answers
 * {@code 2xx} only after commit and a crash anywhere means a redelivery that applies exactly once.
 *
 * <ol>
 *   <li>An event id already in {@code processed_event('payment-webhook')} is a duplicate: nothing happens.</li>
 *   <li>The payment is found by {@code reference} (the booking id) under the booking lock, then the row lock.
 *       Unknown reference, another payment's record, an impossible state or a wrong amount go to
 *       {@code webhook_quarantine} <em>without</em> an inbox row (a redelivery after a fix is processed
 *       normally), alerted, and answered {@code 200}: the answer never says whether the payment exists.</li>
 *   <li>Otherwise the inbox row and the change commit together: {@code payment.succeeded} settles (P6, P7, P9),
 *       {@code payment.failed} is the P5 row of the grid, {@code payment.attention} is P4 or an escalation.</li>
 * </ol>
 * {@code refund.*} types are quarantined as {@code UNHANDLED} until the refund path consumes them. A wrong amount
 * never settles; it schedules the verifying query ({@code MismatchVerifier}). Card data is never in a webhook and
 * the raw body is stored only in the quarantine.
 */
@Component
public class WebhookHandler {

    static final String CONSUMER = "payment-webhook";
    private static final Set<String> REFUND_TYPES = Set.of("refund.succeeded", "refund.failed", "refund.attention");
    private static final Set<String> PAYMENT_TYPES = Set.of("payment.succeeded", "payment.failed", "payment.attention");
    private static final Logger LOG = LoggerFactory.getLogger(WebhookHandler.class);
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private final InboxGuard inbox;
    private final Locks locks;
    private final PaymentStore payments;
    private final WebhookStore webhooks;
    private final PaymentTransitions transitions;
    private final MeterRegistry meters;
    private final RefundStore refunds;
    private final RefundTransitions refundTransitions;

    public WebhookHandler(InboxGuard inbox, Locks locks, PaymentStore payments, WebhookStore webhooks,
                          PaymentTransitions transitions, MeterRegistry meters, RefundStore refunds,
                          RefundTransitions refundTransitions) {
        this.refunds = refunds;
        this.refundTransitions = refundTransitions;
        this.inbox = inbox;
        this.locks = locks;
        this.payments = payments;
        this.webhooks = webhooks;
        this.transitions = transitions;
        this.meters = meters;
    }

    @Transactional
    public void handle(byte[] rawBody) {
        String raw = new String(rawBody, UTF_8);
        JsonNode root = parse(raw);
        UUID eventId = root == null ? null : uuid(root.path("id"));
        String type = root != null && root.path("type").isTextual() ? root.path("type").asText() : null;
        if (eventId == null || type == null) {
            quarantine(eventId, type, "MALFORMED", raw);
            return;
        }
        if (webhooks.processed(CONSUMER, eventId)) {
            return;                                            // a redelivery of what was applied
        }
        if (REFUND_TYPES.contains(type)) {
            refund(eventId, type, root.path("data"), raw);
            return;
        }
        if (!PAYMENT_TYPES.contains(type)) {
            quarantine(eventId, type, "UNHANDLED", raw);       // anything new
            return;
        }
        ProviderPayment p = payment(root.path("data"));
        if (p == null) {
            quarantine(eventId, type, "MALFORMED", raw);
            return;
        }
        UUID bookingId = uuid(root.path("data").path("reference"));
        Optional<PaymentWork> found = Optional.empty();
        if (bookingId != null) {
            locks.booking(bookingId);                          // always first, then the row
            found = payments.lockWorkByBooking(bookingId);
        }
        if (found.isEmpty()) {
            quarantine(eventId, type, "UNKNOWN_REFERENCE", raw);
            return;
        }
        PaymentWork w = found.get();
        ProviderAnswer answer = answer(type, p);
        if (answer == null) {
            quarantine(eventId, type, "BAD_BODY", raw);        // a type that contradicts its own status
            return;
        }
        // Decided on the row as it is now, under its lock: never on what the sender, or an earlier read, assumed.
        Decision decision = transitions.decisionFor(w, answer, Via.WEBHOOK);
        switch (decision.action()) {
            case IMPOSSIBLE -> quarantine(eventId, type, "IMPOSSIBLE_STATE", raw);
            case QUARANTINE -> {
                // Wrong amount or currency, or not this payment's record: never matched. A wrong amount also
                // schedules the verifying query (the effect of the decision).
                transitions.applyLocked(w, answer, Via.WEBHOOK);
                boolean wrongAmount = answer instanceof Succeeded s && Matcher.match(w, s.p()) == Matcher.Match.WRONG_AMOUNT;
                quarantine(eventId, type, wrongAmount ? "WRONG_AMOUNT" : "MISMATCH_OTHER", raw);
            }
            default -> inbox.once(CONSUMER, eventId, () -> transitions.applyLocked(w, answer, Via.WEBHOOK));
        }
    }

    /**
     * A refund notification: found by its reference ({@code refund:{bookingId}}) under the booking lock, the payment
     * row lock and the refund row lock, decided on the row as it is, applied together with the inbox row.
     */
    private void refund(UUID eventId, String type, JsonNode data, String raw) {
        ProviderRefund r = refundBody(data);
        String reference = r == null ? null : r.reference();
        UUID bookingId = reference != null && reference.startsWith("refund:")
                ? uuid(new com.fasterxml.jackson.databind.node.TextNode(reference.substring("refund:".length()))) : null;
        if (r == null) {
            quarantine(eventId, type, "MALFORMED", raw);
            return;
        }
        Optional<RefundWork> found = Optional.empty();
        if (bookingId != null) {
            locks.booking(bookingId);                          // booking, then payment, then refund
            payments.lockByBooking(bookingId);
            found = refunds.lockWorkByBooking(bookingId);
        }
        if (found.isEmpty()) {
            quarantine(eventId, type, "UNKNOWN_REFERENCE", raw);
            return;
        }
        RefundWork w = found.get();
        String status = r.status().toLowerCase(Locale.ROOT);
        RefundAnswer answer = switch (type) {
            case "refund.succeeded" -> "succeeded".equals(status) ? new RefundAnswer.Succeeded(r) : null;
            case "refund.failed" -> "failed".equals(status) ? new RefundAnswer.Failed(r) : null;
            default -> new RefundAnswer.Attention(new ProviderRefund(r.refundId(), r.paymentId(), r.reference(),
                    r.status(), r.amountMinor(), r.currency(), r.ledgerTransactionId(), r.failureCode(), true));
        };
        if (answer == null) {
            quarantine(eventId, type, "BAD_BODY", raw);
            return;
        }
        Decision decision = refundTransitions.decisionFor(w, answer, Via.WEBHOOK);
        switch (decision.action()) {
            case IMPOSSIBLE -> quarantine(eventId, type, "IMPOSSIBLE_STATE", raw);
            case QUARANTINE -> {
                refundTransitions.applyLocked(w, answer, Via.WEBHOOK);   // alerts, changes nothing
                boolean wrongAmount = r.paymentId() != null && r.paymentId().equals(w.providerPaymentId())
                        && (r.amountMinor() != w.amountPaise() || !"INR".equals(r.currency()));
                quarantine(eventId, type, wrongAmount ? "WRONG_AMOUNT" : "MISMATCH_OTHER", raw);
            }
            default -> inbox.once(CONSUMER, eventId, () -> refundTransitions.applyLocked(w, answer, Via.WEBHOOK));
        }
    }

    private static ProviderRefund refundBody(JsonNode data) {
        if (!data.isObject() || !data.path("reference").isTextual() || !data.path("status").isTextual()
                || !data.path("amountMinor").isIntegralNumber() || !data.path("amountMinor").canConvertToLong()) {
            return null;
        }
        UUID refundId = uuid(data.path("objectId"));
        UUID paymentId = uuid(data.path("paymentId"));
        JsonNode currency = data.path("currency");
        JsonNode failure = data.path("failureCode");
        return new ProviderRefund(refundId, paymentId, data.path("reference").asText(), data.path("status").asText(),
                data.path("amountMinor").asLong(), currency.isTextual() ? currency.asText() : null,
                uuid(data.path("ledgerTransactionId")), failure.isTextual() ? failure.asText() : null,
                data.path("attention").asBoolean(false));
    }

    /** The provider's notification as the answer the payment machine understands; null when type and status disagree. */
    private static ProviderAnswer answer(String type, ProviderPayment p) {
        String status = p.status().toLowerCase(Locale.ROOT);
        return switch (type) {
            case "payment.succeeded" -> "succeeded".equals(status) ? new Succeeded(p) : null;
            case "payment.failed" -> "failed".equals(status) || "declined".equals(status)
                    ? new NoMoney(p.failureCode() != null ? p.failureCode() : "declined".equals(status) ? "DECLINED" : "FAILED", p)
                    : null;
            // an escalated void: the object may say failed or processing, the notification itself is the signal
            default -> new Processing(new ProviderPayment(p.paymentId(), p.reference(), p.status(), p.amountMinor(),
                    p.currency(), p.ledgerTransactionId(), p.failureCode(), true));
        };
    }

    private void quarantine(UUID eventId, String type, String reason, String raw) {
        boolean added = webhooks.quarantine(eventId, reason, raw);
        if (added) {
            meters.counter("payment_webhook_quarantined_total", "reason", reason).increment();
        }
        LOG.atError().addKeyValue("alert", "WEBHOOK_QUARANTINED").addKeyValue("eventId", eventId)
                .addKeyValue("type", type == null ? null : type.length() > 48 ? type.substring(0, 48) : type)
                .addKeyValue("reason", reason).log("authentic webhook not applied: kept for manual action");
    }

    private static JsonNode parse(String raw) {
        try {
            JsonNode node = JSON.readTree(raw);
            return node != null && node.isObject() ? node : null;
        } catch (java.io.IOException e) {
            return null;
        }
    }

    /** {@code data} as the provider's payment object, or null when it lacks what matching needs. */
    private static ProviderPayment payment(JsonNode data) {
        if (!data.isObject() || !data.path("reference").isTextual() || !data.path("status").isTextual()
                || !data.path("amountMinor").isIntegralNumber() || !data.path("amountMinor").canConvertToLong()) {
            return null;
        }
        try {
            UUID paymentId = uuid(data.path("paymentId"));
            if (paymentId == null) {
                paymentId = uuid(data.path("objectId"));
            }
            JsonNode currency = data.path("currency");
            JsonNode failure = data.path("failureCode");
            return new ProviderPayment(paymentId, data.path("reference").asText(), data.path("status").asText(),
                    data.path("amountMinor").asLong(), currency.isTextual() ? currency.asText() : null,
                    uuid(data.path("ledgerTransactionId")), failure.isTextual() ? failure.asText() : null,
                    data.path("attention").asBoolean(false));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static UUID uuid(JsonNode node) {
        if (!node.isTextual()) {
            return null;
        }
        try {
            return UUID.fromString(node.asText());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
