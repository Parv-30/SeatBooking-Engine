package com.ledger.ledgerservice.provider;

import com.ledger.ledgerservice.api.dto.CreateTransactionRequest;
import com.ledger.ledgerservice.api.dto.TransactionResponse;
import com.ledger.ledgerservice.provider.PaymentStore.Posting;
import com.ledger.ledgerservice.provider.PaymentStore.ProviderPayment;
import com.ledger.ledgerservice.provider.ProviderPaymentMachine.Status;
import com.ledger.ledgerservice.provider.ProviderPaymentMachine.Trigger;
import com.ledger.ledgerservice.service.AccountNotActiveException;
import com.ledger.ledgerservice.service.CurrencyMismatchException;
import com.ledger.ledgerservice.service.IdempotencyConflictException;
import com.ledger.ledgerservice.service.IdempotencyHasher;
import com.ledger.ledgerservice.service.PostingOptions;
import com.ledger.ledgerservice.service.TransactionPoster;
import com.ledger.ledgerservice.webhook.WebhookData;
import com.ledger.ledgerservice.webhook.WebhookOutbox;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Optional;
import java.util.UUID;

/**
 * Posts the charge of a captured payment. The posting, the payment's {@code SUCCEEDED} status and
 * the webhook row are one transaction, which locks the payment row first and then, through the
 * poster, the accounts.
 */
@Service
@ConditionalOnProperty(name = "ledger.merchant.enabled", havingValue = "true")
public class PaymentPostingService {

    public enum PostOutcome {
        /** The payment is {@code SUCCEEDED} and its charge is in the ledger. */
        POSTED,
        /** The payment is not in a state that may be posted; nothing changed. */
        NOT_ALLOWED,
        /** The ledger can never take this charge; the payment is now {@code VOID_PENDING}. */
        IMPOSSIBLE,
        /** The payment's ledger key holds something else; nothing changed and nothing may be voided. */
        CONFLICT
    }

    private static final Logger log = LoggerFactory.getLogger(PaymentPostingService.class);
    private static final String CLEARING = "external-clearing-INR";
    private static final String REVENUE = "merchant-seatflow-revenue-INR";

    private final PaymentStore store;
    private final PaymentService payments;
    private final TransactionPoster poster;
    private final IdempotencyHasher hasher;
    private final WebhookOutbox webhooks;
    private final MeterRegistry meters;
    private final TransactionTemplate transaction;

    public PaymentPostingService(PaymentStore store, PaymentService payments, TransactionPoster poster,
                                 IdempotencyHasher hasher, WebhookOutbox webhooks, MeterRegistry meters,
                                 PlatformTransactionManager transactionManager) {
        this.store = store;
        this.payments = payments;
        this.poster = poster;
        this.hasher = hasher;
        this.webhooks = webhooks;
        this.meters = meters;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    /**
     * Call outside a transaction: a poster exception has to roll back before it can be handled in a
     * second one. Any other failure is thrown with nothing changed, to be tried again.
     */
    public PostOutcome post(UUID paymentId) {
        try {
            return transaction.execute(tx -> postLocked(paymentId));
        } catch (AccountNotActiveException | CurrencyMismatchException impossible) {
            return giveUp(paymentId, impossible.getClass().getSimpleName())
                    ? PostOutcome.IMPOSSIBLE : PostOutcome.NOT_ALLOWED;
        } catch (DataIntegrityViolationException | IdempotencyConflictException taken) {
            return transaction.execute(tx -> {
                ProviderPayment payment = store.lock(paymentId);
                if (payment.status() != Status.CAPTURED) {
                    return PostOutcome.NOT_ALLOWED;
                }
                Optional<Posting> posting = store.postedUnder(PaymentService.ledgerKey(paymentId));
                if (posting.isEmpty()) {
                    throw taken; // some other constraint: not a question of who owns the key
                }
                return settle(payment, posting.get());
            });
        }
    }

    /**
     * {@link PaymentService#postingExhausted} with the alert: money was taken and will be given back,
     * and a cause such as a frozen account would do the same to every payment.
     */
    boolean giveUp(UUID paymentId, String cause) {
        boolean moved = payments.postingExhausted(paymentId);
        if (moved) {
            meters.counter("seatflow_alert_total", "code", "CAPTURE_GIVEN_UP").increment();
            log.error("alert=CAPTURE_GIVEN_UP the captured payment {} cannot be posted ({}); it will be voided",
                    paymentId, cause);
        }
        return moved;
    }

    private PostOutcome postLocked(UUID paymentId) {
        ProviderPayment payment = store.lock(paymentId);
        if (payment.status() != Status.CAPTURED) {
            return PostOutcome.NOT_ALLOWED;
        }
        CreateTransactionRequest request = new CreateTransactionRequest(CLEARING, REVENUE, payment.amountMinor(),
                payment.currency(), "payment " + paymentId, "CHARGE");
        TransactionResponse posted = poster.postInTransaction(request, PaymentService.ledgerKey(paymentId),
                hasher.hash(request.debitAccountRef(), request.creditAccountRef(), request.amountMinor(),
                        request.currency(), request.transactionType()),
                PostingOptions.charging(payment.reference(), payment.metadataJson()));
        if (posted.replay()) {
            // The key was there already; the poster does not compare the reference.
            return settle(payment, store.postedUnder(PaymentService.ledgerKey(paymentId)).orElseThrow());
        }
        succeed(payment, Trigger.POSTING_COMMITTED, posted.transactionId());
        return PostOutcome.POSTED;
    }

    /** A transaction found under the payment's key completes the payment only if it is its charge. */
    private PostOutcome settle(ProviderPayment payment, Posting found) {
        if (payment.reference().equals(found.reference()) && "POSTED".equals(found.status())
                && found.chargedMinor() != null && found.chargedMinor() == payment.amountMinor()) {
            succeed(payment, Trigger.POSTING_CONFLICT_OURS, found.transactionId());
            return PostOutcome.POSTED;
        }
        meters.counter("seatflow_alert_total", "code", "LEDGER_KEY_CONFLICT").increment();
        log.error("alert=LEDGER_KEY_CONFLICT transaction {} under the key of payment {} is not its charge; the "
                + "payment stays CAPTURED and must not be voided", found.transactionId(), payment.paymentId());
        return PostOutcome.CONFLICT;
    }

    private void succeed(ProviderPayment payment, Trigger trigger, UUID transactionId) {
        Status next = ProviderPaymentMachine.next(payment.status(), trigger).orElseThrow();
        if (!store.move(payment.paymentId(), payment.status(), next, null, transactionId)) {
            throw new IllegalStateException("payment " + payment.paymentId() + " changed under its row lock");
        }
        webhooks.enqueue(payment.merchantId(), "payment.succeeded",
                WebhookData.of(payment, "succeeded", transactionId));
    }
}
