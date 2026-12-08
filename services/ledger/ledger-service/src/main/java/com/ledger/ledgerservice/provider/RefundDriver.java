package com.ledger.ledgerservice.provider;

import com.ledger.ledgerservice.api.dto.CreateTransactionRequest;
import com.ledger.ledgerservice.api.dto.TransactionResponse;
import com.ledger.ledgerservice.gateway.CardGatewayClient;
import com.ledger.ledgerservice.gateway.GatewayResult;
import com.ledger.ledgerservice.provider.PaymentStore.Posting;
import com.ledger.ledgerservice.provider.PaymentStore.ProviderPayment;
import com.ledger.ledgerservice.provider.RefundStore.Entry;
import com.ledger.ledgerservice.provider.RefundStore.Refund;
import com.ledger.ledgerservice.provider.RefundStore.Status;
import com.ledger.ledgerservice.service.AccountNotActiveException;
import com.ledger.ledgerservice.service.AccountNotFoundException;
import com.ledger.ledgerservice.service.CurrencyMismatchException;
import com.ledger.ledgerservice.service.IdempotencyConflictException;
import com.ledger.ledgerservice.service.IdempotencyHasher;
import com.ledger.ledgerservice.service.PostingOptions;
import com.ledger.ledgerservice.service.RefundCapExceededException;
import com.ledger.ledgerservice.service.TransactionPoster;
import com.ledger.ledgerservice.webhook.WebhookData;
import com.ledger.ledgerservice.webhook.WebhookOutbox;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Takes a refund from {@code PROCESSING} to its end: return the money at the card network, then post
 * it (RFC 0002 section 5.6). As in {@link CardPaymentDriver}, any number of callers may drive one
 * refund: the gateway applies {@code {refundId}:refund:{attemptNo}} at most once, no transaction or
 * row lock is held during the call, and an answer is recorded under the row lock only if the state
 * still allows it.
 * <ul>
 * <li>A definitive refusal of the current key fails the refund and gives its room under the cap
 * back. Only then does a retry use the next attempt number.
 * <li>An unknown answer changes nothing but the time of the next try, under the same key.
 * <li>Once the card has the money back, the refund can only succeed or wait for a person
 * ({@code ESCALATED}, cap kept): the posting is never given up.
 * </ul>
 */
@Component
@ConditionalOnProperty(name = "ledger.merchant.enabled", havingValue = "true")
public class RefundDriver {

    /** The recorded charge of the payment cannot be mirrored; a person has to look. */
    private static final class SourceMismatch extends RuntimeException {
        private SourceMismatch(String what) {
            super(what);
        }
    }

    private static final Logger log = LoggerFactory.getLogger(RefundDriver.class);
    private static final Duration CREATE_BUDGET = Duration.ofSeconds(5);
    private static final Duration RETRY_CAP = Duration.ofMinutes(5);
    private static final int MAX_ATTEMPTS = 20;

    private final RefundStore refunds;
    private final PaymentStore payments;
    private final CardGatewayClient gateway;
    private final TransactionPoster poster;
    private final IdempotencyHasher hasher;
    private final WebhookOutbox webhooks;
    private final MeterRegistry meters;
    private final CrashHooks hooks;
    private final TransactionTemplate transaction;

    RefundDriver(RefundStore refunds, PaymentStore payments, CardGatewayClient gateway, TransactionPoster poster,
                 IdempotencyHasher hasher, WebhookOutbox webhooks, MeterRegistry meters, CrashHooks hooks,
                 PlatformTransactionManager transactionManager) {
        this.refunds = refunds;
        this.payments = payments;
        this.gateway = gateway;
        this.poster = poster;
        this.hasher = hasher;
        this.webhooks = webhooks;
        this.meters = meters;
        this.hooks = hooks;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    /** The ledger idempotency key of a refund's posting. */
    private static String ledgerKey(UUID refundId) {
        return "rfnd:" + refundId;
    }

    /**
     * Drives a refund that was just created, starting no step after five seconds. Never throws: the
     * refund is committed, and what is left over belongs to the sweep.
     */
    void driveNew(UUID refundId) {
        try {
            hooks.at("refund-created", refundId);
            long end = System.nanoTime() + CREATE_BUDGET.toNanos();
            while (advance(refundId)) {
                if (System.nanoTime() - end >= 0) {
                    refunds.makeDue(refundId);
                    return;
                }
            }
        } catch (RuntimeException e) {
            log.error("Refund {} is left to the recovery sweep", refundId, e);
        }
    }

    /**
     * Takes the next step of the refund, if it has one.
     *
     * @return true if there may be a further step to take now
     */
    public boolean advance(UUID refundId) {
        Refund refund = refunds.get(refundId);
        if (refund.status() != Status.PROCESSING) {
            return false;
        }
        if (refund.cardRefunded()) {
            post(refundId);
            return false;
        }
        if (refund.cardAttemptRefused()) {
            // Reopened after a refusal: that key can only repeat it.
            refunds.nextCardAttempt(refundId);
            refund = refunds.get(refundId);
            if (refund.status() != Status.PROCESSING || refund.cardRefunded() || refund.cardAttemptRefused()) {
                return false;
            }
        }
        return refundCard(refund);
    }

    private boolean refundCard(Refund refund) {
        UUID refundId = refund.refundId();
        GatewayResult result = gateway.refund(refundId + ":refund:" + refund.cardAttempt(),
                payments.card(refund.paymentId()).chargeId(), refund.amountMinor());
        hooks.at("after-card-refund", refundId);
        if (result instanceof GatewayResult.Ok) {
            cardRefunded(refundId);
            return true;
        }
        transaction.executeWithoutResult(tx -> {
            Refund now = refunds.lock(refundId);
            // The answer is about one key: it counts only while that is still the key in use.
            if (now.status() != Status.PROCESSING || now.cardRefunded() || now.cardAttemptRefused()
                    || now.cardAttempt() != refund.cardAttempt()) {
                return;
            }
            if (result instanceof GatewayResult.Refused refused) {
                // A tombstoned key rules out every attempt number, so the number stays.
                refunds.failed(refundId, refused.code(), !refused.tombstoned());
                refunds.release(now.paymentId(), now.amountMinor());
                webhook(refundId, "refund.failed");
            } else if (refunds.backOff(refundId, RETRY_CAP, random()) >= MAX_ATTEMPTS) {
                escalate(refundId, MAX_ATTEMPTS + " unanswered card calls");
            }
        });
        return false;
    }

    /** A fact about the money, recorded whatever the status has become. */
    private void cardRefunded(UUID refundId) {
        transaction.executeWithoutResult(tx -> {
            Refund now = refunds.lock(refundId);
            if (now.cardRefunded()) {
                return;
            }
            refunds.cardRefunded(refundId);
            if (now.status() == Status.FAILED) {
                meters.counter("seatflow_alert_total", "code", "CARD_REFUNDED_AFTER_FAILED").increment();
                log.error("alert=CARD_REFUNDED_AFTER_FAILED the card of the failed refund {} has the money; a retry "
                        + "posts it", refundId);
            }
        });
    }

    /**
     * Posts the refund. The posting, the refund's {@code SUCCEEDED} status, the payment's cap and the
     * webhook are one transaction; an exception rolls all of it back before it is handled here.
     */
    private void post(UUID refundId) {
        hooks.at("before-refund-posting", refundId);
        try {
            transaction.executeWithoutResult(tx -> postLocked(refundId));
        } catch (IdempotencyConflictException e) {
            meters.counter("seatflow_alert_total", "code", "LEDGER_KEY_CONFLICT").increment();
            log.error("alert=LEDGER_KEY_CONFLICT the ledger key of refund {} holds something else", refundId);
            transaction.executeWithoutResult(tx -> escalateRunning(refundId, "ledger key conflict"));
        } catch (AccountNotActiveException | AccountNotFoundException | CurrencyMismatchException
                 | RefundCapExceededException | SourceMismatch e) {
            log.warn("Refund {} cannot be posted: {}", refundId, e.getMessage());
            transaction.executeWithoutResult(tx -> escalateRunning(refundId, e.getClass().getSimpleName()));
        } catch (RuntimeException e) {
            log.warn("Posting refund {} failed", refundId, e);
            transaction.executeWithoutResult(tx -> {
                refunds.lock(refundId);
                if (refunds.backOff(refundId, RETRY_CAP, random()) >= MAX_ATTEMPTS) {
                    escalate(refundId, MAX_ATTEMPTS + " posting attempts");
                }
            });
        }
    }

    /** Lock order: the refund row, then the accounts and the charge (the poster), then the payment. */
    private void postLocked(UUID refundId) {
        Refund refund = refunds.lock(refundId);
        if (refund.status() != Status.PROCESSING || !refund.cardRefunded()) {
            return;
        }
        ProviderPayment payment = payments.find(refund.merchantId(), refund.paymentId()).orElseThrow();
        CreateTransactionRequest request = mirrorOfCharge(payment, refund);
        TransactionResponse posted = poster.postInTransaction(request, ledgerKey(refundId),
                hasher.hash(request.debitAccountRef(), request.creditAccountRef(), request.amountMinor(),
                        request.currency(), request.transactionType()),
                PostingOptions.refunding(payment.ledgerTransactionId(), refund.reference(), refund.metadataJson()));
        // The poster compares accounts, amount, type and the refunded charge, but not the reference.
        if (posted.replay() && !payments.postedUnder(ledgerKey(refundId))
                .map(p -> refund.reference().equals(p.reference()) && "POSTED".equals(p.status())).orElse(false)) {
            throw new IdempotencyConflictException(ledgerKey(refundId));
        }
        refunds.settle(refund.paymentId(), refund.amountMinor());
        refunds.succeeded(refundId, posted.transactionId());
        webhook(refundId, "refund.succeeded");
    }

    /**
     * The charge of the payment with its two accounts swapped. The poster checks the amount against
     * the charge but not the accounts or the currency, so they are taken from the charge itself.
     */
    private CreateTransactionRequest mirrorOfCharge(ProviderPayment payment, Refund refund) {
        Posting charge = payments.postedUnder(PaymentService.ledgerKey(payment.paymentId())).orElse(null);
        if (charge == null || !charge.transactionId().equals(payment.ledgerTransactionId())
                || !payment.reference().equals(charge.reference())
                || charge.chargedMinor() == null || charge.chargedMinor() != payment.amountMinor()) {
            throw new SourceMismatch("the recorded charge is not the payment's own");
        }
        List<Entry> entries = refunds.entries(charge.transactionId());
        Entry debit = entries.stream().filter(e -> "DEBIT".equals(e.direction())).findFirst().orElse(null);
        Entry credit = entries.stream().filter(e -> "CREDIT".equals(e.direction())).findFirst().orElse(null);
        if (entries.size() != 2 || debit == null || credit == null
                || debit.amountMinor() != payment.amountMinor() || credit.amountMinor() != payment.amountMinor()
                || !debit.currency().equals(payment.currency()) || !credit.currency().equals(payment.currency())) {
            throw new SourceMismatch("the entries of the charge do not match the payment");
        }
        return new CreateTransactionRequest(credit.accountRef(), debit.accountRef(), refund.amountMinor(),
                debit.currency(), "refund " + refund.refundId(), "REFUND");
    }

    private void escalateRunning(UUID refundId, String cause) {
        if (refunds.lock(refundId).status() == Status.PROCESSING) {
            escalate(refundId, cause);
        }
    }

    /** In the caller's transaction, which holds the lock of a {@code PROCESSING} refund. */
    private void escalate(UUID refundId, String cause) {
        refunds.escalated(refundId);
        webhook(refundId, "refund.attention");
        meters.counter("seatflow_alert_total", "code", "REFUND_ESCALATED").increment();
        log.error("alert=REFUND_ESCALATED refund {} stopped ({}); its amount stays reserved and a person has to act",
                refundId, cause);
    }

    /** In the caller's transaction, from the row as it is after the change. */
    private void webhook(UUID refundId, String type) {
        Refund refund = refunds.get(refundId);
        webhooks.enqueue(refund.merchantId(), type, WebhookData.of(refund.refundId(), refund.paymentId(),
                refund.reference(), RefundView.status(refund.status()), refund.status() == Status.ESCALATED,
                refund.amountMinor(), refund.currency(), refund.ledgerTransactionId(), refund.failureCode(),
                refund.metadataJson()));
    }

    private static double random() {
        return ThreadLocalRandom.current().nextDouble();
    }
}
