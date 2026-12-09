package dev.seatflow.payment.provider;

/** A 5xx answer: counts against the {@code provider} circuit breaker, then becomes {@link ProviderAnswer.Uncertain}. */
public class ProviderUnavailableException extends RuntimeException {

    private final transient ProviderAnswer answer;

    public ProviderUnavailableException(ProviderAnswer answer) {
        super("provider unavailable", null, false, false);
        this.answer = answer;
    }

    public ProviderAnswer answer() {
        return answer;
    }
}
