package dev.seatflow.payment.provider;

import dev.seatflow.payment.provider.ProviderModels.ProviderRefund;
import java.util.Locale;

/**
 * What the provider said about a refund (RFC 0002 5.3, 9.2), reduced to what the refund machine acts on. A create
 * answer of {@code succeeded} is still only {@link Succeeded}: the caller settles on it only when it came from a
 * status query or a webhook, never from the create itself. Everything that is not clean is {@link Uncertain},
 * never a failure; only the closed list of permanent answers is {@link Rejected}.
 */
public sealed interface RefundAnswer {

    record Succeeded(ProviderRefund r) implements RefundAnswer {
    }

    record Processing(ProviderRefund r) implements RefundAnswer {
    }

    /** {@code processing} with {@code attention}: the provider escalated the refund and needs a human. */
    record Attention(ProviderRefund r) implements RefundAnswer {
    }

    /** The provider says the card network refused it: nothing moved. */
    record Failed(ProviderRefund r) implements RefundAnswer {
    }

    /** A permanent answer: {@code 400}, {@code 404}, {@code 409} or {@code 422} that is not an idempotency problem. */
    record Rejected(String code) implements RefundAnswer {
    }

    /** Only from queries: the provider has no refund for the reference. Not a failure. */
    record NotFound() implements RefundAnswer {
    }

    /**
     * Timeouts, I/O errors, an open breaker, 5xx, {@code 401 403 408 429}, an idempotency conflict and everything
     * outside the lists. {@code answered} is true when the provider replied at all (a status code is in the code),
     * which is what counts toward the 20 attempts of R6.
     */
    record Uncertain(String code, boolean alert) implements RefundAnswer, Uncertainty {

        public boolean answered() {
            return code != null && !code.isEmpty() && Character.isDigit(code.charAt(0));
        }
    }

    /** A 2xx body that is a refund. */
    static RefundAnswer ofBody(ProviderRefund r, int status) {
        String word = r.status() == null ? "" : r.status().toLowerCase(Locale.ROOT);
        return switch (word) {
            case "succeeded" -> new Succeeded(r);
            case "failed" -> new Failed(r);
            case "processing" -> r.attention() ? new Attention(r) : new Processing(r);
            default -> new Uncertain(status + ":BAD_BODY", true);
        };
    }

    /** A non-2xx answer of a refund call. */
    static RefundAnswer ofError(int status, String code) {
        boolean idempotency = status == 409 && ("IDEMPOTENCY_CONFLICT".equals(code) || "KEY_MISMATCH".equals(code));
        boolean invalid = status == 400 && "INVALID_REQUEST".equals(code);
        if (idempotency || invalid) {
            return new Uncertain(status + ":" + code, true);        // a conflict is investigated, not paid or failed
        }
        if (status == 400 || status == 404 || status == 409 || status == 422) {
            return new Rejected(code == null ? String.valueOf(status) : code);
        }
        return new Uncertain(status + ":" + code, status < 500);
    }
}
