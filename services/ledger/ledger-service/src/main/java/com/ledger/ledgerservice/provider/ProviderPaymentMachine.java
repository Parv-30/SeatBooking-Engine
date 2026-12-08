package com.ledger.ledgerservice.provider;

import java.util.Optional;

/**
 * RFC 0002 section 5.5 as a pure table. A caller decides here and then writes the result under the
 * payment's row lock, conditional on the status it decided from.
 */
public final class ProviderPaymentMachine {

    public enum Status { PROCESSING, CAPTURED, SUCCEEDED, FAILED, VOID_PENDING, VOID_ESCALATED }

    public enum Trigger {
        CARD_CAPTURED,
        /** Declined, or the gateway confirmed that the capture key can never be applied. */
        CARD_NEVER_CAPTURED,
        CARD_UNKNOWN,
        POSTING_COMMITTED,
        /** Permanently impossible, or attempts exhausted with no posting. */
        POSTING_IMPOSSIBLE,
        POSTING_CONFLICT_OURS,
        POSTING_CONFLICT_OTHER,
        VOID_CONFIRMED,
        VOID_NOT_CONFIRMED,
        VOID_ATTEMPTS_EXHAUSTED,
        RETRY_VOID,
        RESOLVE_TOMBSTONED,
        RESOLVE_CAPTURED,
        RESOLVE_NO_ANSWER
    }

    /** The trigger must not happen in this status. */
    public static final class IllegalTransition extends IllegalStateException {
        private IllegalTransition(Status status, Trigger trigger) {
            super(trigger + " is not possible for a " + status + " payment");
        }
    }

    private ProviderPaymentMachine() {
    }

    /**
     * @return the new status, or empty if nothing changes
     * @throws IllegalTransition for a combination that must never happen
     */
    public static Optional<Status> next(Status status, Trigger trigger) {
        return switch (trigger) {
            case CARD_CAPTURED -> switch (status) {
                case PROCESSING -> to(Status.CAPTURED);
                // Money was taken for a payment already reported as failed: give it back.
                case FAILED -> to(Status.VOID_PENDING);
                default -> unchanged();
            };
            case CARD_NEVER_CAPTURED -> switch (status) {
                case PROCESSING, VOID_PENDING, VOID_ESCALATED -> to(Status.FAILED);
                case FAILED -> unchanged();
                case CAPTURED, SUCCEEDED -> throw new IllegalTransition(status, trigger);
            };
            case CARD_UNKNOWN -> unchanged();
            case POSTING_COMMITTED -> switch (status) {
                case CAPTURED -> to(Status.SUCCEEDED);
                case SUCCEEDED -> unchanged();
                default -> throw new IllegalTransition(status, trigger);
            };
            case POSTING_IMPOSSIBLE -> status == Status.CAPTURED ? to(Status.VOID_PENDING) : unchanged();
            case POSTING_CONFLICT_OURS, POSTING_CONFLICT_OTHER -> {
                if (status == Status.PROCESSING) {
                    throw new IllegalTransition(status, trigger);
                }
                yield status == Status.CAPTURED && trigger == Trigger.POSTING_CONFLICT_OURS
                        ? to(Status.SUCCEEDED) : unchanged();
            }
            case VOID_CONFIRMED -> switch (status) {
                case VOID_PENDING, VOID_ESCALATED -> to(Status.FAILED);
                case FAILED -> unchanged();
                default -> throw new IllegalTransition(status, trigger);
            };
            case VOID_NOT_CONFIRMED -> switch (status) {
                case FAILED, VOID_PENDING, VOID_ESCALATED -> unchanged();
                default -> throw new IllegalTransition(status, trigger);
            };
            case VOID_ATTEMPTS_EXHAUSTED -> switch (status) {
                case VOID_PENDING -> to(Status.VOID_ESCALATED);
                case FAILED, VOID_ESCALATED -> unchanged();
                default -> throw new IllegalTransition(status, trigger);
            };
            case RETRY_VOID -> {
                if (status != Status.VOID_ESCALATED) {
                    throw new IllegalTransition(status, trigger);
                }
                yield to(Status.VOID_PENDING);
            }
            case RESOLVE_TOMBSTONED -> status == Status.PROCESSING ? to(Status.FAILED) : unchanged();
            case RESOLVE_CAPTURED -> status == Status.PROCESSING ? to(Status.CAPTURED) : unchanged();
            case RESOLVE_NO_ANSWER -> status == Status.PROCESSING ? to(Status.VOID_PENDING) : unchanged();
        };
    }

    private static Optional<Status> to(Status status) {
        return Optional.of(status);
    }

    private static Optional<Status> unchanged() {
        return Optional.empty();
    }
}
