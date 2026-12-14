package dev.seatflow.payment.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.seatflow.payment.app.AdminActions;
import dev.seatflow.payment.app.AdminIdempotency.Response;
import dev.seatflow.payment.app.BookingMoney;
import dev.seatflow.payment.app.PolicyService;
import dev.seatflow.payment.store.RefundStore;
import dev.seatflow.platform.admin.AdminGuard;
import dev.seatflow.platform.admin.ApiException;
import dev.seatflow.platform.admin.RecentLogin;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The admin endpoints of Payment (RFC 0002 11). The platform requires the {@code admin} role on {@code /admin/**} and
 * audits a refused caller as {@code AdminActionDenied}. Everything else runs inside {@link AdminGuard}, so a refusal
 * or failure is audited as {@code AdminActionFailed}; a success is audited by its business event, a read by
 * {@code AdminViewed} before it is answered. Path ids and the body are read as text and parsed inside the guard, so
 * even a malformed request is audited. Every write requires {@code Idempotency-Key} and a recent sign-in
 * ({@link RecentLogin}).
 */
@RestController
@RequestMapping("/admin/v1")
public class AdminController {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final AdminGuard guard;
    private final AdminActions actions;

    private final RefundStore refunds;

    private final PolicyService policies;

    private final BookingMoney money;

    public AdminController(AdminGuard guard, AdminActions actions, RefundStore refunds, PolicyService policies,
                           BookingMoney money) {
        this.money = money;
        this.guard = guard;
        this.actions = actions;
        this.refunds = refunds;
        this.policies = policies;
    }

    public record EscalatedList(java.util.List<RefundStore.Escalated> items) {
    }

    /** The refunds that wait for a person, oldest first. */
    @GetMapping("/refunds/escalated")
    public EscalatedList escalated(Authentication auth) {
        return guard.run(auth, "ListEscalatedRefunds", "escalated-refunds", null, () -> {
            EscalatedList list = new EscalatedList(refunds.escalated(100));
            guard.viewed(auth, "ListEscalatedRefunds", "escalated-refunds");
            return list;
        });
    }

    public record RefundList(java.util.List<RefundStore.Listed> items, int page, boolean hasMore) {
    }

    /** Every refund, stuck ones first then newest, a page at a time. */
    @GetMapping("/refunds")
    public RefundList refunds(@RequestParam(name = "page", defaultValue = "0") String page,
                              @RequestParam(name = "limit", defaultValue = "50") String limit, Authentication auth) {
        return guard.run(auth, "ListRefunds", "refunds", null, () -> {
            int at = number(page, 0, 10_000);
            int size = number(limit, 1, 100);
            var rows = refunds.recent(size + 1, (long) at * size);          // one more says there is a next page
            RefundList list = new RefundList(rows.subList(0, Math.min(size, rows.size())), at, rows.size() > size);
            guard.viewed(auth, "ListRefunds", "refunds");
            return list;
        });
    }

    private static int number(String text, int min, int max) {
        try {
            int value = Integer.parseInt(text);
            if (value >= min && value <= max) {
                return value;
            }
        } catch (NumberFormatException e) {
            // refused below, without quoting what was sent
        }
        throw new ApiException(400, "BAD_PAGE");
    }

    /** One booking's payment and refund beside the provider's records of them. */
    @GetMapping("/payments/by-booking/{id}")
    public BookingMoney.View money(@PathVariable("id") String id, Authentication auth) {
        return guard.run(auth, "ViewBookingMoney", target(id), null, () -> {
            if ("invalid-id".equals(target(id))) {
                throw new ApiException(400, "BAD_BOOKING_ID");
            }
            BookingMoney.View view = money.read(java.util.UUID.fromString(id));
            guard.viewed(auth, "ViewBookingMoney", target(id));
            return view;
        });
    }

    /** The refund rules new bookings are sold with. */
    @GetMapping("/refund-policies/active")
    public PolicyService.Policy activePolicy(Authentication auth) {
        return guard.run(auth, "ViewRefundPolicy", "refund-policies", null, () -> {
            PolicyService.Policy policy = policies.active();
            guard.viewed(auth, "ViewRefundPolicy", "refund-policies");
            return policy;
        });
    }

    @PostMapping("/refunds/{id}/retry")
    public ResponseEntity<String> retryRefund(@PathVariable("id") String id,
                                                @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                                @RequestBody(required = false) String body, Authentication auth) {
        return respond(guard.run(auth, "RetryRefund", target(id), reasonOf(body),
                () -> {
                    RecentLogin.require(auth);
                    return actions.retryRefund(auth.getName(), key, id, body);
                }));
    }

    @PostMapping("/payments/{id}/retry-void")
    public ResponseEntity<String> retryVoid(@PathVariable("id") String id,
                                              @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                              @RequestBody(required = false) String body, Authentication auth) {
        return respond(guard.run(auth, "RetryVoid", target(id), reasonOf(body),
                () -> {
                    RecentLogin.require(auth);
                    return actions.retryVoid(auth.getName(), key, id, body);
                }));
    }

    @PostMapping("/refund-policies")
    public ResponseEntity<String> publishPolicy(@RequestHeader(value = "Idempotency-Key", required = false) String key,
                                                  @RequestBody(required = false) String body, Authentication auth) {
        return respond(guard.run(auth, "PublishRefundPolicy", "refund-policies", null,
                () -> {
                    RecentLogin.require(auth);
                    return actions.publishPolicy(auth.getName(), key, body);
                }));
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
