package com.ledger.ledgerservice.provider;

import com.ledger.ledgerservice.merchant.ProviderError;
import com.ledger.ledgerservice.provider.PaymentStore.ProviderPayment;
import com.ledger.ledgerservice.provider.RefundStore.Refund;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;
import java.util.UUID;

/**
 * The merchant's refunds: create and retry, which reserve room under the payment's cap. Nothing here
 * calls out of the process; see {@link RefundDriver}.
 */
@Service
@ConditionalOnProperty(name = "ledger.merchant.enabled", havingValue = "true")
public class RefundService {

    record Created(Refund refund, boolean replayed) {
    }

    private static final String KIND = "REFUND";

    private final RefundStore refunds;
    private final PaymentStore payments;

    public RefundService(RefundStore refunds, PaymentStore payments) {
        this.refunds = refunds;
        this.payments = payments;
    }

    /**
     * Returns the refund stored under the key, or creates one in {@code PROCESSING} with its amount
     * reserved. The replay is decided before any look at the payment.
     */
    @Transactional
    Created insertOrReplay(String merchant, String key, UUID paymentId, CreateRefundRequest r) {
        // Always the key first, so that two creates cannot wait for each other. With both held,
        // neither the key nor the reference can be taken before this transaction ends.
        payments.lockReference(merchant, KIND + "_KEY", key);
        payments.lockReference(merchant, KIND, r.reference());
        String hash = RequestHash.refund(r.reference(), r.amountMinor(), paymentId);
        Optional<Refund> prior = refunds.findByKey(merchant, key);
        if (prior.isPresent()) {
            if (!prior.get().requestHash().equals(hash)) {
                throw new ProviderError(409, "IDEMPOTENCY_CONFLICT");
            }
            return new Created(prior.get(), true);
        }
        ProviderPayment payment = payments.find(merchant, paymentId)
                .orElseThrow(() -> new ProviderError(404, "NOT_FOUND"));
        if (payment.status() != ProviderPaymentMachine.Status.SUCCEEDED) {
            throw new ProviderError(422, "PAYMENT_NOT_SUCCEEDED");
        }
        if (refunds.findByReference(merchant, r.reference()).isPresent()) {
            throw new ProviderError(409, "REFERENCE_ALREADY_USED");
        }
        if (r.metadata() == null || !PaymentService.storable(r.metadata())) {
            throw CreatePaymentRequest.invalid();
        }
        reserve(paymentId, r.amountMinor());
        UUID refundId = UUID.randomUUID();
        refunds.insert(refundId, merchant, paymentId, key, hash, r.reference(), r.amountMinor(), r.metadata());
        return new Created(refunds.get(refundId), false);
    }

    /**
     * Reopens a failed or escalated refund; a failed one has to fit under the cap again. A running
     * or succeeded one is left as it is, so repeats converge.
     */
    @Transactional
    void retry(UUID refundId) {
        Refund refund = refunds.lock(refundId);
        switch (refund.status()) {
            case FAILED -> {
                reserve(refund.paymentId(), refund.amountMinor());
                refunds.reopen(refundId);
            }
            case ESCALATED -> refunds.reopen(refundId);
            case PROCESSING, SUCCEEDED -> {
            }
        }
    }

    private void reserve(UUID paymentId, long amountMinor) {
        if (!refunds.reserve(paymentId, amountMinor)) {
            throw new ProviderError(422, "REFUND_EXCEEDS_PAYMENT").with("remainingMinor", refunds.remaining(paymentId));
        }
    }

    Optional<Refund> find(String merchant, UUID refundId) {
        return refunds.find(merchant, refundId);
    }

    Optional<Refund> findByReference(String merchant, String reference) {
        return refunds.findByReference(merchant, reference);
    }
}
