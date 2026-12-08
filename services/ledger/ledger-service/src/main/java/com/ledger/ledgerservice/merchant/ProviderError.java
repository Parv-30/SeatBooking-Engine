package com.ledger.ledgerservice.merchant;

import java.util.LinkedHashMap;
import java.util.Map;

/** A refusal of the merchant API, answered as {@code {code, message, ...extra}} with this status. */
public class ProviderError extends RuntimeException {

    private final int status;
    private final String code;
    private final Map<String, Object> extra = new LinkedHashMap<>();

    public ProviderError(int status, String code) {
        super(code);
        this.status = status;
        this.code = code;
    }

    /** Adds a field to the body. */
    public ProviderError with(String field, Object value) {
        extra.put(field, value);
        return this;
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }

    public Map<String, Object> extra() {
        return extra;
    }
}
