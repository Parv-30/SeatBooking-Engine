package dev.seatflow.booking.policy;

/** Where the active policy comes from: Payment. */
public interface PolicySource {

    /** @throws RuntimeException when the policy cannot be had (Payment down, slow, or answering nonsense) */
    PolicySnapshot activePolicy();
}
