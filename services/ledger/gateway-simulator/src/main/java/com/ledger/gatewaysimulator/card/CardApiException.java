package com.ledger.gatewaysimulator.card;

/**
 * An error answer that is not the stored result of an operation: a request refused without becoming
 * one (nothing is stored under its key), or an answer lost on purpose by a failure scenario (see
 * {@link ScenarioResolver}, which may do so after the commit). A business refusal (the card
 * network's answer) is not this; it is a stored {@link OperationStore.Outcome}.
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
