package com.ledger.ledgerservice.provider;

import com.ledger.ledgerservice.merchant.MerchantContext;
import com.ledger.ledgerservice.merchant.ProviderError;
import com.ledger.ledgerservice.reconciliation.ReconciliationService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** {@code fresh=true} runs at most once at a time per instance, and a refused caller touches no database. */
class ReportFreshRunGuardTest {

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final ReconciliationService reconciliation = mock(ReconciliationService.class);
    private final ReportController controller = new ReportController(jdbc, reconciliation);
    private final MerchantContext merchant = mock(MerchantContext.class);

    @Test
    void aSecondFreshCallWhileOneRunsIsRefusedBeforeAnyDatabaseWork() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(reconciliation.runReconciliation()).thenAnswer(call -> {
            started.countDown();
            release.await(10, TimeUnit.SECONDS);
            throw new IllegalStateException("stop after the run");
        });
        CompletableFuture<Object> first = CompletableFuture.supplyAsync(() -> {
            try {
                return controller.integrity(merchant, "true");
            } catch (IllegalStateException e) {
                return e;
            }
        });
        assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();

        assertThatThrownBy(() -> controller.integrity(merchant, "true"))
                .isInstanceOfSatisfying(ProviderError.class, e -> {
                    assertThat(e.status()).isEqualTo(429);
                    assertThat(e.code()).isEqualTo("RECONCILIATION_RUNNING");
                });
        verify(reconciliation, times(1)).runReconciliation();
        verifyNoInteractions(jdbc);

        release.countDown();
        assertThat(first.get(10, TimeUnit.SECONDS)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void theGuardIsFreedWhenARunFailsSoTheNextCallRuns() {
        when(reconciliation.runReconciliation()).thenThrow(new IllegalStateException("boom"));

        for (int i = 0; i < 2; i++) {
            assertThatThrownBy(() -> controller.integrity(merchant, "true"))
                    .isInstanceOf(IllegalStateException.class);
        }
        verify(reconciliation, times(2)).runReconciliation();
    }
}
