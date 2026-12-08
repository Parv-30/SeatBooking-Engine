package com.ledger.ledgerservice.gateway;

import java.util.UUID;

/** What is known after a call to the card gateway. */
public sealed interface GatewayResult {

    /** The operation happened. */
    record Ok(UUID chargeId, String status) implements GatewayResult {
    }

    /**
     * Definitive: this attempt moved nothing. It says nothing about another attempt number, unless
     * {@link #tombstoned()}.
     */
    record Refused(String code) implements GatewayResult {

        /** Never applied under any attempt number, and none can be applied later. */
        public boolean tombstoned() {
            return "TOMBSTONED".equals(code) || "KEY_TOMBSTONED".equals(code);
        }
    }

    /** The outcome is not known: money may or may not have moved. */
    record Unknown(String cause) implements GatewayResult {
    }
}
