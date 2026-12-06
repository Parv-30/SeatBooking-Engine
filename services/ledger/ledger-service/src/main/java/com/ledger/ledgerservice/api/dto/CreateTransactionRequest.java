package com.ledger.ledgerservice.api.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/**
 * Body of {@code POST /transactions}. The Bean Validation constraints are enforced on the HTTP
 * path ({@code @Valid} in TransactionController, violations mapped to 400 by
 * ApiExceptionHandler); sizes mirror the DB columns (account_ref VARCHAR(128),
 * transaction_type VARCHAR(32)). Currency must be an ISO-4217-shaped code; whether it matches
 * the accounts' currency is checked by TransactionPoster under the account locks.
 */
public record CreateTransactionRequest(
        @NotBlank @Size(max = 128) String debitAccountRef,
        @NotBlank @Size(max = 128) String creditAccountRef,
        @Positive long amountMinor,
        @NotBlank @Pattern(regexp = "[A-Z]{3}") String currency,
        @Size(max = 1024) String description,
        @Size(max = 32) String transactionType
) {
    public CreateTransactionRequest {
        if (transactionType == null || transactionType.isBlank()) {
            transactionType = "TRANSFER";
        }
    }

    public CreateTransactionRequest(String debitAccountRef, String creditAccountRef, long amountMinor,
                                     String currency, String description) {
        this(debitAccountRef, creditAccountRef, amountMinor, currency, description, "TRANSFER");
    }
}
