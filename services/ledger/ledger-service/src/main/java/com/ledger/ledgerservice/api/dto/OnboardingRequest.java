package com.ledger.ledgerservice.api.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

public record OnboardingRequest(@NotBlank @Pattern(regexp = "[A-Z]{3}") String currency) {
}
