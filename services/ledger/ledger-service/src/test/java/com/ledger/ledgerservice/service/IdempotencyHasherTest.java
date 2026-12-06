package com.ledger.ledgerservice.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class IdempotencyHasherTest {

    private final IdempotencyHasher hasher = new IdempotencyHasher();

    @Test
    void sameInputsProduceSameHash() {
        String h1 = hasher.hash("acct-a", "acct-b", 500L, "USD", "TRANSFER");
        String h2 = hasher.hash("acct-a", "acct-b", 500L, "USD", "TRANSFER");
        assertThat(h1).isEqualTo(h2);
    }

    @Test
    void differentAmountsProduceDifferentHashes() {
        String h1 = hasher.hash("acct-a", "acct-b", 500L, "USD", "TRANSFER");
        String h2 = hasher.hash("acct-a", "acct-b", 600L, "USD", "TRANSFER");
        assertThat(h1).isNotEqualTo(h2);
    }

    @Test
    void differentTransactionTypesProduceDifferentHashes() {
        String h1 = hasher.hash("acct-a", "acct-b", 500L, "USD", "TRANSFER");
        String h2 = hasher.hash("acct-a", "acct-b", 500L, "USD", "WITHDRAWAL_EXTERNAL");
        assertThat(h1).isNotEqualTo(h2);
    }

    @Test
    void separatorCharactersInsideFieldsCannotMakeDifferentRequestsCollide() {
        // With the legacy "|" join both of these normalized to "a|b|c|500|USD".
        assertThat(hasher.legacyHash("a|b", "c", 500L, "USD"))
                .isEqualTo(hasher.legacyHash("a", "b|c", 500L, "USD"));

        String h1 = hasher.hash("a|b", "c", 500L, "USD", "TRANSFER");
        String h2 = hasher.hash("a", "b|c", 500L, "USD", "TRANSFER");
        assertThat(h1).isNotEqualTo(h2);
    }

    @Test
    void nullAndTheLiteralStringNullHashDifferently() {
        assertThat(hasher.hash("acct-a", "acct-b", 500L, "USD", null))
                .isNotEqualTo(hasher.hash("acct-a", "acct-b", 500L, "USD", "null"));
    }

    @Test
    void currentHashDiffersFromTheLegacyHashOfTheSameRequest() {
        assertThat(hasher.hash("acct-a", "acct-b", 500L, "USD", "TRANSFER"))
                .isNotEqualTo(hasher.legacyHash("acct-a", "acct-b", 500L, "USD"));
    }

    @Test
    void hashIsSixtyFourHexCharacters() {
        String hash = hasher.hash("acct-a", "acct-b", 500L, "USD", "TRANSFER");
        assertThat(hash).hasSize(64).matches("[0-9a-f]{64}");
        assertThat(hasher.legacyHash("acct-a", "acct-b", 500L, "USD")).hasSize(64).matches("[0-9a-f]{64}");
    }
}
