package com.ledger.ledgerservice.provider;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class ProviderResolveVsPostingIT extends ProviderITBase {

    @Test
    void aCapturedPaymentIsPostedOrGivenUpNeverBoth() {
        for (int round = 0; round < 100; round++) {
            String reference = "ref-" + round;
            UUID id = capturedPayment(reference);

            List<Object> results = race(List.of(
                    () -> posting.post(id),
                    () -> payments.postingExhausted(id),
                    () -> payments.resolve("seatflow", reference)));

            assertThat(results).as(reference).noneMatch(r -> r instanceof Exception);
            if (status(id).equals("SUCCEEDED")) {
                assertThat(results.get(0)).isEqualTo(PaymentPostingService.PostOutcome.POSTED);
                assertThat(results.get(1)).isEqualTo(false);
                assertThat(postingsUnder(id)).isEqualTo(1);
                assertThat(webhooksFor(id)).isEqualTo(1);
            } else {
                assertThat(status(id)).isEqualTo("VOID_PENDING");
                assertThat(results.get(0)).isEqualTo(PaymentPostingService.PostOutcome.NOT_ALLOWED);
                assertThat(results.get(1)).isEqualTo(true);
                assertThat(postingsUnder(id)).isZero();
                assertThat(webhooksFor(id)).isZero();
            }
        }
    }
}
