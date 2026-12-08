package com.ledger.ledgerservice.provider;

import org.springframework.stereotype.Component;

import java.util.UUID;

@Component
class NoCrashHooks implements CrashHooks {

    @Override
    public void at(String point, UUID paymentId) {
    }
}
