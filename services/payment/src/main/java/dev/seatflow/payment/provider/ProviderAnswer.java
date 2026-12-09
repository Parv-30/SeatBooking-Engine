package dev.seatflow.payment.provider;

import dev.seatflow.payment.provider.ProviderModels.ProviderPayment;
import java.util.Locale;
import java.util.Objects;

/**
 * What the provider said, reduced to what the payment machine can act on. Only the closed list of RFC 0002 9.2
 * is {@link NoMoney}; everything else that is not a clean answer is {@link Uncertain}, never a failure.
 */
public sealed interface ProviderAnswer {

    record Succeeded(ProviderPayment p) implements ProviderAnswer {
    }

    /** {@code p.attention()} may be true (the provider escalated a stuck void). */
    record Processing(ProviderPayment p) implements ProviderAnswer {
    }

    /** Closed list only: a declined or failed payment, an expired capture deadline, an invalid token, a tombstone. */
    record NoMoney(String code, ProviderPayment source) implements ProviderAnswer {

        public NoMoney(String code) {
            this(code, null);
        }

        /** Equal by code: the source object only lets the caller check the answer is about its own payment. */
        @Override
        public boolean equals(Object other) {
            return other instanceof NoMoney n && Objects.equals(code, n.code);
        }

        @Override
        public int hashCode() {
            return Objects.hashCode(code);
        }
    }

    /** Only from by-reference queries: the provider has no payment for the reference. Not a failure. */
    record NotFound() implements ProviderAnswer {
    }

    /** Timeouts, I/O errors, an open breaker, 5xx and every answer outside the closed lists. */
    record Uncertain(String code, boolean alert) implements ProviderAnswer, Uncertainty {
    }

    static ProviderAnswer classify(int status, String code, ProviderPayment body) {
        if (status / 100 == 2 && body != null) {
            String word = body.status() == null ? "" : body.status().toLowerCase(Locale.ROOT);
            return switch (word) {
                case "succeeded" -> new Succeeded(body);
                case "failed", "declined" -> new NoMoney(Objects.toString(body.failureCode(),
                        "declined".equals(word) ? "DECLINED" : "FAILED"), body);
                case "processing" -> new Processing(body);
                default -> new Uncertain("BAD_BODY", true);
            };
        }
        if (status == 422 && ("CAPTURE_DEADLINE_PASSED".equals(code) || "INVALID_TOKEN".equals(code))) {
            return new NoMoney(code);
        }
        if (status == 409 && "REFERENCE_TOMBSTONED".equals(code)) {
            return new NoMoney(code);
        }
        return new Uncertain(status + ":" + code, status < 500);
    }
}
