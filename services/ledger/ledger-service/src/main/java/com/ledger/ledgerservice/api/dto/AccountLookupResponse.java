package com.ledger.ledgerservice.api.dto;

/** Public, minimal view of an account: enough to address a transfer, nothing else (no owner, balance, status). */
public record AccountLookupResponse(String accountRef, String currency) {
}
