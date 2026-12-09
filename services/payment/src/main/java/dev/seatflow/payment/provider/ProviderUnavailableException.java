package dev.seatflow.payment.provider;

/** A 5xx answer: counts against the {@code provider} circuit breaker, then becomes the call's uncertain answer. */
public class ProviderUnavailableException extends RuntimeException {

    private final transient Object answer;

    public ProviderUnavailableException(Object answer) {
        super("provider unavailable", null, false, false);
        this.answer = answer;
    }

    @SuppressWarnings("unchecked")
    <T> T answer() {
        return (T) answer;
    }
}
