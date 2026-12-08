package com.ledger.ledgerservice.provider;

import com.ledger.ledgerservice.merchant.ProviderError;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class ProviderCreateVsResolveIT extends ProviderITBase {

    @Test
    void createAndResolveOfOneReferenceNeverBothWin() {
        for (int round = 0; round < 100; round++) {
            String reference = "ref-" + round;

            List<Object> results = race(List.of(
                    () -> payments.insertOrReplay("seatflow", "key-" + reference, request(reference, 45000)),
                    () -> payments.resolve("seatflow", reference)));

            int paymentRows = count("SELECT COUNT(*) FROM provider_payment WHERE reference = ?", reference);
            int tombstones = count("SELECT COUNT(*) FROM reference_tombstone WHERE reference = ?", reference);
            assertThat(paymentRows + tombstones).as("%s: %s", reference, results).isEqualTo(1);
            if (paymentRows == 1) {
                assertThat(results.get(0)).isInstanceOf(PaymentService.Created.class);
                assertThat((Optional<?>) results.get(1)).isPresent();
            } else {
                assertThat(results.get(0)).isInstanceOfSatisfying(ProviderError.class,
                        e -> assertThat(e.code()).isEqualTo("REFERENCE_TOMBSTONED"));
                assertThat((Optional<?>) results.get(1)).isEmpty();
            }
        }
    }
}
