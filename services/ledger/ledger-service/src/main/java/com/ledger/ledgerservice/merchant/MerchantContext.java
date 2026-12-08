package com.ledger.ledgerservice.merchant;

/**
 * The merchant whose API key authenticated the request. Present on every {@code /v1/**} request as
 * the request attribute {@value #REQUEST_ATTRIBUTE}; every object is scoped to it.
 */
public record MerchantContext(String merchantId) {

    public static final String REQUEST_ATTRIBUTE = "merchant";
}
