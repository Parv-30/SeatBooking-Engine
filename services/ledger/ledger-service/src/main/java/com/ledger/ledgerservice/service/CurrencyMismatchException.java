package com.ledger.ledgerservice.service;

/**
 * Thrown when a transaction's currency differs from the currency of its debit or credit
 * account. Posting it anyway would move value 1:1 across currencies with no FX conversion
 * (e.g. 100 USD in, 100 GBP out). Cross-currency movement must go through the FX saga, which
 * posts two same-currency legs against the FX clearing accounts.
 */
public class CurrencyMismatchException extends RuntimeException {
    public CurrencyMismatchException(String requestCurrency, String accountRef, String accountCurrency) {
        super("Transaction currency " + requestCurrency + " does not match currency " + accountCurrency
                + " of account: " + accountRef);
    }
}
