package dev.seatflow.payment.api;

import dev.seatflow.payment.app.CreatePayment;
import dev.seatflow.payment.app.PaymentCreator;
import dev.seatflow.payment.store.PaymentRow;
import dev.seatflow.payment.store.PaymentStore;
import dev.seatflow.payment.store.RefundStore;
import dev.seatflow.platform.admin.ApiException;
import dev.seatflow.platform.security.AccessRule;
import java.time.Instant;
import java.util.UUID;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Service-to-service surface used by Booking only. The platform requires the {@code service} role on
 * {@code /internal/**} and validates the JWT itself (invariant 12); the rule below narrows it to the Booking client.
 */
@RestController
@RequestMapping("/internal/v1/payments")
public class InternalPaymentController {

    static final String CALLER = "seatflow-booking";
    static final String CURRENCY = "INR";
    static final long MAX_AMOUNT_PAISE = 1_000_000_000L;

    private final PaymentCreator creator;
    private final PaymentStore payments;
    private final RefundStore refunds;

    public InternalPaymentController(PaymentCreator creator, PaymentStore payments, RefundStore refunds) {
        this.creator = creator;
        this.payments = payments;
        this.refunds = refunds;
    }

    /** Only Booking may call {@code /internal/v1/payments}. */
    @Bean
    static AccessRule bookingOnly() {
        return AccessRule.callers(null, "/internal/v1/payments/**", CALLER);
    }

    public record CreateRequest(UUID bookingId, String userId, Long amountPaise, String currency, String cardToken,
                                Instant payBy) {
        @Override
        public String toString() {
            return "CreateRequest[bookingId=" + bookingId + "]";
        }
    }

    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    public PaymentSummary create(@RequestHeader(value = "Idempotency-Key", required = false) String key,
                                 @RequestBody CreateRequest body) {
        if (body.bookingId() == null || key == null || !key.equals("booking:" + body.bookingId() + ":charge")) {
            throw new ApiException(400, "IDEMPOTENCY_KEY_REQUIRED");
        }
        if (body.userId() == null || body.userId().isBlank() || body.amountPaise() == null || body.amountPaise() <= 0
                || !CURRENCY.equals(body.currency()) || body.cardToken() == null || body.cardToken().isBlank()
                || body.payBy() == null || body.amountPaise() > MAX_AMOUNT_PAISE || body.userId().length() > 128
                || body.cardToken().length() > 256) {
            throw new ApiException(400, "INVALID_REQUEST");
        }
        PaymentRow row = creator.create(new CreatePayment(body.bookingId(), body.userId(), body.amountPaise(),
                body.currency(), body.cardToken(), body.payBy()));
        return new PaymentSummary(row.paymentId(), row.bookingId(), row.status());
    }

    @GetMapping("/by-booking/{bookingId}")
    public PaymentDetail byBooking(@PathVariable UUID bookingId) {
        PaymentRow row = payments.findByBooking(bookingId)
                .orElseThrow(() -> new ApiException(404, "PAYMENT_NOT_FOUND"));
        var refund = refunds.findByBooking(bookingId)
                .map(r -> new PaymentDetail.RefundSummary(r.refundId(), r.status(), r.amountPaise())).orElse(null);
        return new PaymentDetail(row.paymentId(), row.bookingId(), row.status(), row.amountPaise(), CURRENCY,
                row.ledgerTxnId(), row.failureCode(), row.escalationReason(), row.postedPaise(), row.postedCurrency(),
                row.refundOnSettle(), refund);
    }
}
