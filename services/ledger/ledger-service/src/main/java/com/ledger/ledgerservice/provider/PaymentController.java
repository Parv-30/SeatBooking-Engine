package com.ledger.ledgerservice.provider;

import com.ledger.ledgerservice.merchant.MerchantContext;
import com.ledger.ledgerservice.merchant.ProviderError;
import com.ledger.ledgerservice.provider.PaymentStore.ProviderPayment;
import com.ledger.ledgerservice.provider.ProviderPaymentMachine.Status;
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

/** The payments of the merchant API (RFC 0002 section 9.2). */
@RestController
@ConditionalOnProperty(name = "ledger.merchant.enabled", havingValue = "true")
public class PaymentController {

    private static final int MAX_KEY_LENGTH = 255;

    private final PaymentService payments;

    private final CardPaymentDriver driver;

    private final VoidDriver voids;

    public PaymentController(PaymentService payments, CardPaymentDriver driver, VoidDriver voids) {
        this.payments = payments;
        this.driver = driver;
        this.voids = voids;
    }

    @PostMapping("/v1/payments")
    public ResponseEntity<PaymentView> create(
            @RequestAttribute(MerchantContext.REQUEST_ATTRIBUTE) MerchantContext merchant,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) String body) {
        requireKey(idempotencyKey);
        PaymentService.Created created = payments.insertOrReplay(merchant.merchantId(), idempotencyKey,
                CreatePaymentRequest.parse(body));
        ProviderPayment payment = created.payment();
        if (!created.replayed()) {
            driver.driveNew(payment.paymentId());
            payment = payments.find(merchant.merchantId(), payment.paymentId()).orElseThrow();
        }
        PaymentView view = PaymentView.of(payment);
        return created.replayed()
                ? ResponseEntity.ok().header("X-Idempotent-Replay", "true").body(view)
                : ResponseEntity.status(HttpStatus.CREATED).body(view);
    }

    @GetMapping("/v1/payments/{paymentId}")
    public PaymentView byId(@RequestAttribute(MerchantContext.REQUEST_ATTRIBUTE) MerchantContext merchant,
                            @PathVariable("paymentId") String paymentId) {
        return view(payments.find(merchant.merchantId(), id(paymentId)));
    }

    @GetMapping("/v1/payments/by-reference/{reference}")
    public PaymentView byReference(@RequestAttribute(MerchantContext.REQUEST_ATTRIBUTE) MerchantContext merchant,
                                   @PathVariable("reference") String reference) {
        return view(payments.findByReference(merchant.merchantId(), reference));
    }

    /** The key is required like on every mutating call but not stored: resolve converges by state. */
    @PostMapping("/v1/payments/by-reference/{reference}/resolve")
    public PaymentView resolve(@RequestAttribute(MerchantContext.REQUEST_ATTRIBUTE) MerchantContext merchant,
                               @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
                               @PathVariable("reference") String reference) {
        requireKey(idempotencyKey);
        if (!CreatePaymentRequest.isReference(reference)) {
            throw CreatePaymentRequest.invalid();
        }
        // Thrown here, after the service's transaction, so that the tombstone is committed.
        ProviderPayment payment = payments.resolve(merchant.merchantId(), reference)
                .orElseThrow(() -> new ProviderError(409, "REFERENCE_TOMBSTONED"));
        if (payment.status() == Status.PROCESSING) {
            // The gateway is asked after that transaction, so no row is locked during the call.
            driver.resolve(payment.paymentId());
            payment = payments.find(merchant.merchantId(), payment.paymentId()).orElseThrow();
        }
        return PaymentView.of(payment);
    }

    /**
     * Reopens an escalated void, as a void or as a refund of the unposted capture. The key is
     * required but not stored: a repeat finds the payment no longer escalated.
     */
    @PostMapping("/v1/payments/{paymentId}/retry-void")
    public ResponseEntity<PaymentView> retryVoid(
            @RequestAttribute(MerchantContext.REQUEST_ATTRIBUTE) MerchantContext merchant,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @PathVariable("paymentId") String paymentId,
            @RequestBody(required = false) String body) {
        requireKey(idempotencyKey);
        UUID id = id(paymentId);
        String mode = RetryVoidRequest.mode(body);
        ProviderPayment payment = payments.find(merchant.merchantId(), id).orElseThrow(PaymentController::notFound);
        voids.retry(payment, mode);
        return ResponseEntity.accepted().body(view(payments.find(merchant.merchantId(), id)));
    }

    private static UUID id(String paymentId) {
        try {
            return UUID.fromString(paymentId);
        } catch (IllegalArgumentException e) {
            throw notFound();
        }
    }

    private static void requireKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new ProviderError(400, "IDEMPOTENCY_KEY_REQUIRED");
        }
        if (idempotencyKey.length() > MAX_KEY_LENGTH) {
            throw CreatePaymentRequest.invalid();
        }
    }

    private static PaymentView view(Optional<ProviderPayment> payment) {
        return PaymentView.of(payment.orElseThrow(PaymentController::notFound));
    }

    private static ProviderError notFound() {
        return new ProviderError(404, "NOT_FOUND");
    }
}
