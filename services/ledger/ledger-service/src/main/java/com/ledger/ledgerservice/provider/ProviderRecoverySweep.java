package com.ledger.ledgerservice.provider;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Finishes card payments and refunds that no request is driving: an unknown outcome, a crash, a
 * failed posting, an owed void.
 * Runs in any number of replicas; an object is claimed for 30 seconds (see {@link PaymentStore}).
 */
@Component
@ConditionalOnProperty(name = "ledger.merchant.enabled", havingValue = "true")
public class ProviderRecoverySweep {

    private static final Logger log = LoggerFactory.getLogger(ProviderRecoverySweep.class);
    private static final int BATCH = 20;

    private final PaymentStore store;
    private final CardPaymentDriver driver;
    private final VoidDriver voids;
    private final RefundStore refundStore;
    private final RefundDriver refunds;
    private final boolean scheduleEnabled;

    public ProviderRecoverySweep(PaymentStore store, CardPaymentDriver driver, VoidDriver voids,
                                 RefundStore refundStore, RefundDriver refunds,
                                 @Value("${ledger.provider.sweep.enabled:true}") boolean scheduleEnabled) {
        this.store = store;
        this.driver = driver;
        this.voids = voids;
        this.refundStore = refundStore;
        this.refunds = refunds;
        this.scheduleEnabled = scheduleEnabled;
    }

    @Scheduled(fixedDelayString = "${ledger.provider.sweep.interval-ms:1000}")
    void tick() {
        if (scheduleEnabled) {
            sweepDue();
        }
    }

    /**
     * Claims one batch of payments and one of refunds and drives them. They run concurrently, so the
     * batch ends well inside the claim even if every gateway call times out.
     *
     * @return the number of payments and refunds claimed
     */
    public int sweepDue() {
        List<UUID> claimed = store.claimDue(BATCH);
        List<UUID> claimedRefunds = refundStore.claimDue(BATCH);
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            claimed.forEach(id -> executor.execute(() -> drive(id)));
            claimedRefunds.forEach(id -> executor.execute(() -> driveRefund(id)));
        }
        return claimed.size() + claimedRefunds.size();
    }

    private void driveRefund(UUID refundId) {
        try {
            while (refunds.advance(refundId)) {
                // card refund, post
            }
        } catch (RuntimeException e) {
            // The refund keeps its claim and is taken up again when it runs out.
            log.error("Recovering refund {} failed", refundId, e);
        }
    }

    private void drive(UUID paymentId) {
        try {
            // Only one of the two has work. A void that the card step now owes waits for its own claim.
            voids.advance(paymentId);
            while (driver.advance(paymentId)) {
                // authorize, capture, post
            }
        } catch (RuntimeException e) {
            // The payment keeps its claim and is taken up again when it runs out.
            log.error("Recovering payment {} failed", paymentId, e);
        }
    }
}
