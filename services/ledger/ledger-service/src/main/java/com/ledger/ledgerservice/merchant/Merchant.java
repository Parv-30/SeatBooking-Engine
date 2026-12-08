package com.ledger.ledgerservice.merchant;

/** A row of {@code merchant}. There is one: SeatFlow. */
public record Merchant(String merchantId, String webhookUrl) {

    public static final String SEATFLOW_ID = "seatflow";
}
