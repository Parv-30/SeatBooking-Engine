package com.ledger.ledgerservice.provider;

import java.util.UUID;

/**
 * Named points of the card step where a test makes the process "die", by throwing. Production uses
 * {@link NoCrashHooks}.
 */
interface CrashHooks {

    void at(String point, UUID paymentId);
}
