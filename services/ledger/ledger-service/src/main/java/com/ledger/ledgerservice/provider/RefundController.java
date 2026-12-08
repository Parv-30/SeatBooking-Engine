package com.ledger.ledgerservice.provider;

import com.ledger.ledgerservice.merchant.MerchantContext;
import com.ledger.ledgerservice.provider.RefundStore.Refund;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.util.Optional;
import java.util.UUID;

/** The refunds of the merchant API (RFC 0002 section 9.2). */
@RestController
@ConditionalOnProperty(name = "ledger.merchant.enabled", havingValue = "true")
public class RefundController {

    private final RefundService refunds;
    private final RefundDriver driver;

    public RefundController(RefundService refunds, RefundDriver driver) {
        this.refunds = refunds;
        this.driver = driver;
    }

    @PostMapping("/v1/payments/{paymentId}/refunds")
    public ResponseEntity<RefundView> create(
            @RequestAttribute(MerchantContext.REQUEST_ATTRIBUTE) MerchantContext merchant,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @PathVariable("paymentId") String paymentId,
            @RequestBody(required = false) String body) {
        PaymentController.requireKey(idempotencyKey);
        RefundService.Created created = refunds.insertOrReplay(merchant.merchantId(), idempotencyKey,
                PaymentController.id(paymentId), CreateRefundRequest.parse(body));
        Refund refund = created.refund();
        if (created.replayed()) {
            return ResponseEntity.ok().header("X-Idempotent-Replay", "true").body(RefundView.of(refund));
        }
        driver.driveNew(refund.refundId());
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(view(refunds.find(merchant.merchantId(), refund.refundId())));
    }

    @GetMapping("/v1/refunds/{refundId}")
    public RefundView byId(@RequestAttribute(MerchantContext.REQUEST_ATTRIBUTE) MerchantContext merchant,
                           @PathVariable("refundId") String refundId) {
        return view(refunds.find(merchant.merchantId(), PaymentController.id(refundId)));
    }

    @GetMapping("/v1/refunds/by-reference/{reference}")
    public RefundView byReference(@RequestAttribute(MerchantContext.REQUEST_ATTRIBUTE) MerchantContext merchant,
                                  @PathVariable("reference") String reference) {
        return view(refunds.findByReference(merchant.merchantId(), reference));
    }

    /** The key is required but not stored: retry converges by state. The sweep does the work. */
    @PostMapping("/v1/refunds/{refundId}/retry")
    public ResponseEntity<RefundView> retry(
            @RequestAttribute(MerchantContext.REQUEST_ATTRIBUTE) MerchantContext merchant,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @PathVariable("refundId") String refundId) {
        PaymentController.requireKey(idempotencyKey);
        UUID id = PaymentController.id(refundId);
        view(refunds.find(merchant.merchantId(), id));
        refunds.retry(id);
        return ResponseEntity.accepted().body(view(refunds.find(merchant.merchantId(), id)));
    }

    private static RefundView view(Optional<Refund> refund) {
        return RefundView.of(refund.orElseThrow(PaymentController::notFound));
    }
}
