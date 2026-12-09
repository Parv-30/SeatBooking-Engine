package dev.seatflow.payment.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.seatflow.payment.app.AdminActions;
import dev.seatflow.payment.app.AdminIdempotency.Response;
import dev.seatflow.platform.admin.AdminGuard;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The admin endpoints of Payment (RFC 0002 11). The platform requires the {@code admin} role on {@code /admin/**} and
 * audits a refused caller as {@code AdminActionDenied}. Everything else runs inside {@link AdminGuard}, so a refusal
 * or failure is audited as {@code AdminActionFailed}; a success is audited by its business event. Path ids and the
 * body are read as text and parsed inside the guard, so even a malformed request is audited. {@code Idempotency-Key}
 * is required on every endpoint.
 */
@RestController
@RequestMapping("/admin/v1")
public class AdminController {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final AdminGuard guard;
    private final AdminActions actions;

    public AdminController(AdminGuard guard, AdminActions actions) {
        this.guard = guard;
        this.actions = actions;
    }

    @PostMapping("/refunds/{id}/retry")
    public ResponseEntity<String> retryRefund(@PathVariable("id") String id,
                                                @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                                @RequestBody(required = false) String body, Authentication auth) {
        return respond(guard.run(auth, "RetryRefund", target(id), reasonOf(body),
                () -> actions.retryRefund(auth.getName(), key, id, body)));
    }

    @PostMapping("/payments/{id}/retry-void")
    public ResponseEntity<String> retryVoid(@PathVariable("id") String id,
                                              @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                              @RequestBody(required = false) String body, Authentication auth) {
        return respond(guard.run(auth, "RetryVoid", target(id), reasonOf(body),
                () -> actions.retryVoid(auth.getName(), key, id, body)));
    }

    @PostMapping("/refund-policies")
    public ResponseEntity<String> publishPolicy(@RequestHeader(value = "Idempotency-Key", required = false) String key,
                                                  @RequestBody(required = false) String body, Authentication auth) {
        return respond(guard.run(auth, "PublishRefundPolicy", "refund-policies", null,
                () -> actions.publishPolicy(auth.getName(), key, body)));
    }

    /** The audit target: the id when it is a UUID, else a constant, so admin-typed text never becomes a target. */
    private static String target(String id) {
        try {
            return java.util.UUID.fromString(id).toString();
        } catch (IllegalArgumentException e) {
            return "invalid-id";
        }
    }

    private static ResponseEntity<String> respond(Response response) {
        return ResponseEntity.status(response.status()).contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .body(canonical(response.body()));
    }

    /**
     * The body as text with its keys sorted: the body is a Jackson 2 tree, which the app's mapper would bean-serialize,
     * and a replay reads it back from jsonb in another key order than the first answer had.
     */
    private static String canonical(JsonNode body) {
        try {
            return JSON.writeValueAsString(new java.util.TreeMap<>(JSON.convertValue(body,
                    new com.fasterxml.jackson.core.type.TypeReference<java.util.Map<String, Object>>() { })));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("admin response is not serializable", e);
        }
    }

    /** The reason code as sent, only to label the audit record of a failure; the guard sanitises what it records. */
    private static String reasonOf(String raw) {
        try {
            JsonNode node = raw == null || raw.isBlank() ? null : JSON.readTree(raw);
            return node != null && node.path("reasonCode").isTextual() ? node.path("reasonCode").asText() : null;
        } catch (java.io.IOException e) {
            return null;
        }
    }
}
