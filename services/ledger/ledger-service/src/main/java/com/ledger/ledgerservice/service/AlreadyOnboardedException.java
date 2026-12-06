package com.ledger.ledgerservice.service;

public class AlreadyOnboardedException extends RuntimeException {
    public AlreadyOnboardedException() {
        super("Already onboarded");
    }
}
