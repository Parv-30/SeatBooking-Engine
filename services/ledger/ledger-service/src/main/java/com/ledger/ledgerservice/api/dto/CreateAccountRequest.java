package com.ledger.ledgerservice.api.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.util.UUID;

/**
 * Body of {@code POST /accounts}, validated with {@code @Valid} in AccountController (400 on
 * violation). accountRef mirrors accounts.account_ref VARCHAR(128).
 *
 * <p>{@code ownerUsername} (nullable) is honoured only for ADMIN and internal callers; for an
 * ordinary user AccountController ignores it and makes the caller the owner. An ordinary user
 * may also only pass an {@code accountGroupId} of a wallet group they already own an account in
 * (or a fresh, unused one).
 */
public record CreateAccountRequest(
        @NotBlank @Size(max = 128) String accountRef,
        @NotBlank @Pattern(regexp = "[A-Z]{3}") String currency,
        UUID accountGroupId,
        @Size(max = 128) String ownerUsername) {

    public CreateAccountRequest(String accountRef, String currency, UUID accountGroupId) {
        this(accountRef, currency, accountGroupId, null);
    }
}
