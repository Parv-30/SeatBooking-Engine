package com.ledger.gatewaysimulator.api.dto;

import com.ledger.gatewaysimulator.domain.SupportedCurrencies;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

public record DepositWebhookRequest(
        @NotBlank @Size(max = 255) String externalReference,
        @NotBlank @Size(max = 128)
        @Pattern(regexp = "^(?!external-clearing-|fx-clearing-).*$",
                message = "must not be a clearing account") String accountRef,
        @Positive long amountMinor,
        @NotNull @Pattern(regexp = SupportedCurrencies.PATTERN, message = "must be one of USD, EUR, GBP, INR") String currency) {
}
