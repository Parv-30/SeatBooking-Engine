package com.ledger.gatewaysimulator.card;

/** How the card network behaves for one call. {@code SLOW} is written {@code SLOW:<ms>}. */
enum Scenario {
    SUCCESS,
    DECLINE,
    INSUFFICIENT_FUNDS,
    TIMEOUT_APPLIED,
    TIMEOUT_NOT_APPLIED,
    ERROR_500_APPLIED,
    ERROR_500_NOT_APPLIED,
    SLOW,
    UNKNOWN_THEN_SUCCESS
}
