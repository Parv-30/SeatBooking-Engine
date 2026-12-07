package com.ledger.gatewaysimulator.domain;

import java.util.Set;

/** Currencies Ledger Service has an {@code external-clearing-{ccy}} account seeded for. */
public final class SupportedCurrencies {

    public static final Set<String> ALL = Set.of("USD", "EUR", "GBP", "INR");
    /** Regex form for bean-validation {@code @Pattern}. */
    public static final String PATTERN = "USD|EUR|GBP|INR";

    private SupportedCurrencies() {
    }

    public static boolean isSupported(String currency) {
        return currency != null && ALL.contains(currency);
    }
}
