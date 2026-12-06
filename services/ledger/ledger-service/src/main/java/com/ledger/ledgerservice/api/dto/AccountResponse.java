package com.ledger.ledgerservice.api.dto;

import java.util.UUID;

/**
 * {@code ownerUsername} is the Keycloak {@code preferred_username} of the owning user, or
 * {@code null} for accounts owned by nobody (clearing / legacy accounts). Other services
 * (holds-service) read it from {@code GET /accounts/{ref}}.
 */
public record AccountResponse(String accountRef, String currency, long balanceMinor,
                               String status, UUID accountGroupId, String ownerUsername) {
}
