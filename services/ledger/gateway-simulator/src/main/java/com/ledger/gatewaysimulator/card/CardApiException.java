package com.ledger.gatewaysimulator.card;

/**
 * A request refused without becoming an operation: nothing is stored under its key. A business
 * refusal (the card network's answer) is not this; it is a stored {@link OperationStore.Outcome}.
 */
class CardApiException extends RuntimeException {

    private final int status;
    private final String code;

    CardApiException(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    int status() {
        return status;
    }

    String code() {
        return code;
    }
}
