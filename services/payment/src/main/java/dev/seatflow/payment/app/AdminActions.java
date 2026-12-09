package dev.seatflow.payment.app;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.seatflow.events.Actor;
import dev.seatflow.payment.app.AdminIdempotency.Response;
import dev.seatflow.payment.app.PaymentTransitions.Via;
import dev.seatflow.payment.provider.ProviderAnswer;
import dev.seatflow.payment.provider.ProviderAnswer.Uncertain;
import dev.seatflow.payment.provider.ProviderClient;
import dev.seatflow.payment.store.PaymentStore;
import dev.seatflow.payment.store.PaymentWork;
import dev.seatflow.platform.admin.ApiException;
import dev.seatflow.platform.outbox.OutboxWriter;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * What the admin endpoints do (RFC 0002 5.3 R7, 5.5, 11). Every call is idempotent on the admin's own
 * {@code Idempotency-Key}. A retry changes state in one transaction with its {@code admin_request} row, then talks to
 * the provider after commit with the key {@code admin-retry:{key}}; a resend of the same request replays the stored
 * answer and repeats that provider call with the same key, which the provider answers by state, so nothing is done
 * twice. Input is validated here, inside the caller's {@code AdminGuard}, so a malformed request is audited as failed.
 * Reasons are codes, never free text.
 */
@Service
public class AdminActions {

    static final String PROVIDER_KEY_PREFIX = "admin-retry:";
    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9_.:-]{1,128}");
    private static final Pattern REASON = Pattern.compile("[A-Za-z0-9_.:-]{1,64}");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Logger LOG = LoggerFactory.getLogger(AdminActions.class);

    private final AdminIdempotency idempotency;
    private final RefundTransitions refunds;
    private final RefundWorker refundWorker;
    private final ProviderClient provider;
    private final PaymentTransitions paymentTransitions;
    private final PaymentStore payments;
    private final PolicyService policies;
    private final OutboxWriter outbox;

    public AdminActions(AdminIdempotency idempotency, RefundTransitions refunds, RefundWorker refundWorker,
                        ProviderClient provider, PaymentTransitions paymentTransitions, PaymentStore payments,
                        PolicyService policies, OutboxWriter outbox) {
        this.idempotency = idempotency;
        this.refunds = refunds;
        this.refundWorker = refundWorker;
        this.provider = provider;
        this.paymentTransitions = paymentTransitions;
        this.payments = payments;
        this.policies = policies;
        this.outbox = outbox;
    }

    /** {@code POST /admin/v1/refunds/{id}/retry}: R7, then the provider's retry (or a create) with the admin's key. */
    public Response retryRefund(String adminId, String key, String id, String rawBody) {
        String idempotencyKey = key(key);
        UUID refundId = uuid(id);
        String reason = reasonCode(parse(rawBody));
        String providerKey = PROVIDER_KEY_PREFIX + idempotencyKey;
        Response response = idempotency.run(adminId, idempotencyKey,
                AdminIdempotency.hash("retry-refund", refundId.toString(), reason), () -> {
                    refunds.adminRetry(refundId, new Actor(adminId, "admin"), reason, providerKey);
                    return new Response(202, body().put("refundId", refundId.toString()).put("status", "PENDING")
                            .put("providerKey", providerKey));
                });
        refundWorker.dispatchAdminRetry(refundId, providerKey);          // after commit; repeated on a resend
        return response;
    }

    /**
     * {@code POST /admin/v1/payments/{id}/retry-void}: asks the provider to reopen an escalated void as VOID or
     * REFUND, then reads the payment back and applies what it shows. The request is audited by
     * {@code PaymentVoidRetried}, written in the same transaction as the idempotency row (so once per key, never on a
     * replay). {@code 409 NOT_ESCALATED} from the provider is what a repeat after a lost response gets, or an admin
     * who retried a payment that is not escalated: the payment is read and applied all the same and the answer says
     * {@code ALREADY_DONE}, not that anything was retried. The answer is the live one: it is never stored, a replay
     * runs the call again with the same key and gets a fresh, honest answer.
     */
    public Response retryVoid(String adminId, String key, String id, String rawBody) {
        String idempotencyKey = key(key);
        UUID paymentId = uuid(id);
        JsonNode request = parse(rawBody);
        String reason = reasonCode(request);
        String mode = request.path("mode").isTextual() ? request.path("mode").asText() : "";
        if (!mode.equals("VOID") && !mode.equals("REFUND")) {
            throw new ApiException(400, "INVALID_MODE");
        }
        String providerKey = PROVIDER_KEY_PREFIX + idempotencyKey;
        Response response = idempotency.run(adminId, idempotencyKey,
                AdminIdempotency.hash("retry-void", paymentId.toString(), mode, reason), () -> {
                    PaymentWork w = payments.work(paymentId).orElseThrow(() -> new ApiException(404, "PAYMENT_NOT_FOUND"));
                    if (w.providerPaymentId() == null) {
                        throw new ApiException(409, "PROVIDER_PAYMENT_UNKNOWN");
                    }
                    outbox.add(PaymentEvents.paymentVoidRetried(paymentId, w.bookingId(), mode,
                            new Actor(adminId, "admin"), reason), PaymentEvents.TOPIC, paymentId.toString());
                    return new Response(202, body().put("paymentId", paymentId.toString()).put("mode", mode));
                });
        return dispatchVoid(adminId, paymentId, mode, providerKey, reason);
    }

    private Response dispatchVoid(String adminId, UUID paymentId, String mode, String providerKey, String reason) {
        PaymentWork w = payments.work(paymentId).orElseThrow(() -> new ApiException(404, "PAYMENT_NOT_FOUND"));
        ProviderAnswer answer = provider.retryVoid(w.providerPaymentId(), mode, providerKey);
        boolean notEscalated = answer instanceof Uncertain u && "409:NOT_ESCALATED".equals(u.code());
        if (answer instanceof Uncertain u && !notEscalated) {
            throw new ApiException(502, "PROVIDER_UNAVAILABLE");         // repeat with the same key to try again
        }
        // accepted, or already done by an earlier attempt: either way the provider's own record decides
        ProviderAnswer shown = provider.byReference(w.bookingId().toString());
        paymentTransitions.apply(paymentId, shown, Via.STATUS_QUERY);
        var log = notEscalated ? LOG.atWarn() : LOG.atInfo();
        log.addKeyValue("alert", false).addKeyValue("action", "RetryVoid")
                .addKeyValue("adminId", adminId).addKeyValue("paymentId", paymentId).addKeyValue("mode", mode)
                .addKeyValue("reasonCode", reason).addKeyValue("notEscalated", notEscalated)
                .log(notEscalated ? "admin retry-void: the payment was not escalated, nothing was retried"
                        : "admin retried an escalated void");
        String status = payments.work(paymentId).map(p -> p.status().name()).orElse("UNKNOWN");
        return new Response(200, body().put("paymentId", paymentId.toString()).put("mode", mode)
                .put("status", notEscalated ? "ALREADY_DONE" : "APPLIED").put("paymentStatus", status));
    }

    /** {@code POST /admin/v1/refund-policies}: a new version, the previous one deactivated. */
    public Response publishPolicy(String adminId, String key, String rawBody) {
        String idempotencyKey = key(key);
        JsonNode request = parse(rawBody);
        List<PolicyService.Slab> slabs = PolicyService.parseSlabs(request.path("slabs"));
        String canonical;
        try {
            canonical = JSON.writeValueAsString(slabs);
        } catch (JsonProcessingException e) {
            throw new ApiException(400, "INVALID_SLABS");
        }
        return idempotency.run(adminId, idempotencyKey, AdminIdempotency.hash("publish-policy", canonical), () -> {
            PolicyService.Policy policy = policies.publish(adminId, slabs);
            return new Response(201, body().put("policyId", policy.policyId().toString())
                    .put("version", policy.version()));
        });
    }

    // ---- input ----------------------------------------------------------------------------------------------

    private static String key(String key) {
        if (key == null || key.isBlank()) {
            throw new ApiException(400, "IDEMPOTENCY_KEY_REQUIRED");
        }
        if (!KEY.matcher(key).matches()) {
            throw new ApiException(400, "INVALID_IDEMPOTENCY_KEY");
        }
        return key;
    }

    private static UUID uuid(String id) {
        try {
            return UUID.fromString(id);
        } catch (IllegalArgumentException e) {
            throw new ApiException(404, "NOT_FOUND");
        }
    }

    private static JsonNode parse(String raw) {
        try {
            JsonNode node = raw == null || raw.isBlank() ? null : JSON.readTree(raw);
            if (node == null || !node.isObject()) {
                throw new ApiException(400, "INVALID_REQUEST");
            }
            return node;
        } catch (JsonProcessingException e) {
            throw new ApiException(400, "INVALID_REQUEST");        // never the parser's message: it quotes the input
        }
    }

    private static String reasonCode(JsonNode body) {
        JsonNode reason = body.path("reasonCode");
        if (!reason.isTextual() || !REASON.matcher(reason.asText()).matches()) {
            throw new ApiException(400, "INVALID_REASON_CODE");
        }
        return reason.asText();
    }

    private static ObjectNode body() {
        return JSON.createObjectNode();
    }
}
