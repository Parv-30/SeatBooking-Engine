package dev.seatflow.payment.provider;

/** What a read of the provider's records gave: the record, its absence, or no clean answer. */
public sealed interface ProviderRead<T> {

    record Found<T>(T value) implements ProviderRead<T> {
    }

    record Missing<T>() implements ProviderRead<T> {
    }

    record Unavailable<T>(String code, boolean alert) implements ProviderRead<T>, Uncertainty {
    }
}
