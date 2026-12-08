package com.ledger.ledgerservice.provider;

import com.ledger.ledgerservice.gateway.CardGatewayClient;
import com.ledger.ledgerservice.gateway.GatewayResult;
import com.ledger.ledgerservice.provider.PaymentStore.Card;
import com.ledger.ledgerservice.provider.PaymentStore.ProviderPayment;
import com.ledger.ledgerservice.provider.ProviderPaymentMachine.Status;
import com.ledger.ledgerservice.provider.ProviderPaymentMachine.Trigger;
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
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Takes a card payment from {@code PROCESSING} to its end: authorize, capture, post (RFC 0002
 * sections 5.5 and 9.6). Any number of callers may drive one payment at the same time, because
 * <ul>
 * <li>every gateway call carries the key {@code {paymentId}:{operation}:{attemptNo}}, which the
 * gateway applies at most once;
 * <li>no transaction or row lock is held during a gateway call;
 * <li>an answer is recorded in a transaction that locks the row again and changes it only if its
 * state still allows that.
 * </ul>
 * An unknown outcome changes nothing but the time of the next try. Attempt numbers stay as they
 * are: a refused authorize or capture ends the payment, so there is never a second one.
 */
@Component
@ConditionalOnProperty(name = "ledger.merchant.enabled", havingValue = "true")
public class CardPaymentDriver {

    private enum Operation { AUTHORIZE, CAPTURE }

    private static final Logger log = LoggerFactory.getLogger(CardPaymentDriver.class);
    private static final Duration CREATE_BUDGET = Duration.ofSeconds(5);
    private static final Duration RETRY_CAP = Duration.ofSeconds(30);
    /** A conflicting ledger key needs a person: ask less often. */
    private static final Duration CONFLICT_CAP = Duration.ofMinutes(5);
    private static final int MAX_POSTING_ATTEMPTS = 20;
    /** The failure code of a payment whose card operation was ruled out for good. */
    private static final String NEVER_CAPTURED = "NEVER_CAPTURED";

    private final PaymentStore store;
    private final PaymentPostingService posting;
    private final CardGatewayClient gateway;
    private final WebhookOutbox webhooks;
    private final MeterRegistry meters;
    private final CrashHooks hooks;
    private final TransactionTemplate transaction;

    CardPaymentDriver(PaymentStore store, PaymentPostingService posting, CardGatewayClient gateway,
                      WebhookOutbox webhooks, MeterRegistry meters, CrashHooks hooks,
                      PlatformTransactionManager transactionManager) {
        this.store = store;
        this.posting = posting;
        this.gateway = gateway;
        this.webhooks = webhooks;
        this.meters = meters;
        this.hooks = hooks;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    /**
     * Drives a payment that was just created for as long as it advances, starting no step after five
     * seconds. Never throws: the payment is committed, and what is left over belongs to the sweep.
     */
    void driveNew(UUID paymentId) {
        try {
            hooks.at("created", paymentId);
            long end = System.nanoTime() + CREATE_BUDGET.toNanos();
            while (advance(paymentId)) {
                if (System.nanoTime() - end >= 0) {
                    store.makeDue(paymentId);
                    return;
                }
            }
        } catch (RuntimeException e) {
            log.error("Payment {} is left to the recovery sweep", paymentId, e);
        }
    }

    /**
     * Takes the next step of the payment, if it has one.
     *
     * @return true if there may be a further step to take now
     */
    public boolean advance(UUID paymentId) {
        Card card = store.card(paymentId);
        return switch (card.status()) {
            case PROCESSING -> card.chargeId() == null ? authorize(card) : capture(card);
            case CAPTURED -> post(paymentId);
            case SUCCEEDED, FAILED, VOID_PENDING, VOID_ESCALATED -> false;
        };
    }

    private boolean authorize(Card card) {
        String key = key(card, Operation.AUTHORIZE);
        // After the deadline a new hold could never be captured. The key is settled instead: it
        // yields the authorization that exists, or rules one out for good.
        GatewayResult result = store.now().isBefore(card.captureBy())
                ? gateway.authorize(key, card.token(), card.amountMinor(), card.currency(), card.captureBy())
                : gateway.resolve(key);
        hooks.at("after-authorize", card.paymentId());
        if (result instanceof GatewayResult.Ok ok) {
            authorized(card.paymentId(), ok.chargeId());
            return true;
        }
        if (result instanceof GatewayResult.Refused refused) {
            failed(card, Operation.AUTHORIZE, refused, Trigger.CARD_NEVER_CAPTURED, false);
        } else {
            retryLater(card.paymentId(), Status.PROCESSING, RETRY_CAP);
        }
        return false;
    }

    private boolean capture(Card card) {
        GatewayResult result = gateway.capture(key(card, Operation.CAPTURE), card.chargeId());
        hooks.at("after-capture", card.paymentId());
        if (result instanceof GatewayResult.Ok) {
            captured(card.paymentId(), Trigger.CARD_CAPTURED);
            return true;
        }
        if (result instanceof GatewayResult.Refused refused) {
            // The authorization is still there and has to be voided.
            failed(card, Operation.CAPTURE, refused, Trigger.CARD_NEVER_CAPTURED, true);
        } else {
            retryLater(card.paymentId(), Status.PROCESSING, RETRY_CAP);
        }
        return false;
    }

    private boolean post(UUID paymentId) {
        hooks.at("before-posting", paymentId);
        PaymentPostingService.PostOutcome outcome;
        try {
            outcome = posting.post(paymentId);
        } catch (RuntimeException e) {
            log.warn("Posting payment {} failed", paymentId, e);
            if (retryLater(paymentId, Status.CAPTURED, RETRY_CAP) >= MAX_POSTING_ATTEMPTS) {
                // Refused if the ledger does hold the charge after all.
                posting.giveUp(paymentId, MAX_POSTING_ATTEMPTS + " attempts");
            }
            return false;
        }
        if (outcome == PaymentPostingService.PostOutcome.CONFLICT) {
            retryLater(paymentId, Status.CAPTURED, CONFLICT_CAP);
        }
        return false;
    }

    /**
     * Forces a {@code PROCESSING} payment to an end, for the merchant (RFC 0002 section 5.5). Each
     * operation is settled at the gateway, which either reports what happened or rules it out for
     * good; only then is the payment failed. Without an answer it goes to {@code VOID_PENDING}.
     */
    void resolve(UUID paymentId) {
        Card card = store.card(paymentId);
        if (card.status() != Status.PROCESSING) {
            return;
        }
        if (card.chargeId() == null) {
            GatewayResult authorization = gateway.resolve(key(card, Operation.AUTHORIZE));
            if (authorization instanceof GatewayResult.Refused refused) {
                failed(card, Operation.AUTHORIZE, refused, Trigger.RESOLVE_TOMBSTONED, false);
                return;
            }
            if (!(authorization instanceof GatewayResult.Ok ok)) {
                noAnswer(paymentId);
                return;
            }
            authorized(paymentId, ok.chargeId());
            card = store.card(paymentId);
        }
        GatewayResult capture = gateway.resolve(key(card, Operation.CAPTURE));
        if (capture instanceof GatewayResult.Ok) {
            captured(paymentId, Trigger.RESOLVE_CAPTURED);
            // Nothing is driving it: the sweep posts it at once.
            store.makeDue(paymentId);
        } else if (capture instanceof GatewayResult.Refused refused) {
            failed(card, Operation.CAPTURE, refused, Trigger.RESOLVE_TOMBSTONED, true);
        } else {
            noAnswer(paymentId);
        }
    }

    private static String key(Card card, Operation operation) {
        return card.paymentId() + (operation == Operation.AUTHORIZE
                ? ":authorize:" + card.authorizeAttempt() : ":capture:" + card.captureAttempt());
    }

    private void authorized(UUID paymentId, UUID chargeId) {
        transaction.executeWithoutResult(tx -> {
            ProviderPayment payment = store.lock(paymentId);
            store.storeCharge(paymentId, chargeId);
            // A hold on the card of a payment that has already failed still has to be released.
            if (payment.status() == Status.FAILED && payment.authVoidStatus() == null) {
                store.authVoid(paymentId, "PENDING");
            }
        });
    }

    private void captured(UUID paymentId, Trigger trigger) {
        transaction.executeWithoutResult(tx -> {
            ProviderPayment payment = store.lock(paymentId);
            // The void settled this capture and gave the money back: this is its answer coming late.
            if (VoidDriver.UNRECOVERABLE.equals(payment.failureCode())) {
                // Expected from a slow answer. It is also all that would show a gateway capturing
                // what it had ruled out.
                log.warn("A capture of payment {} was reported after its void ended it; ignored", paymentId);
                return;
            }
            ProviderPaymentMachine.next(payment.status(), trigger).ifPresent(next -> {
                store.move(paymentId, payment.status(), next, null, null);
                if (payment.status() == Status.FAILED) {
                    store.authVoid(paymentId, null);
                    meters.counter("seatflow_alert_total", "code", "CAPTURED_AFTER_FAILED").increment();
                    log.error("alert=CAPTURED_AFTER_FAILED the card of the failed payment {} was charged; it will "
                            + "be voided", paymentId);
                }
            });
        });
    }

    /**
     * Records a definitive refusal. It is about one attempt of one operation, so it counts only if
     * the payment is still {@code PROCESSING} and that is still the latest attempt.
     */
    private void failed(Card asked, Operation operation, GatewayResult.Refused refused, Trigger trigger,
                        boolean voidOwed) {
        transaction.executeWithoutResult(tx -> {
            UUID paymentId = asked.paymentId();
            ProviderPayment payment = store.lock(paymentId);
            Card now = store.card(paymentId);
            boolean latest = operation == Operation.AUTHORIZE
                    ? now.chargeId() == null && now.authorizeAttempt() == asked.authorizeAttempt()
                    : now.captureAttempt() == asked.captureAttempt();
            if (payment.status() != Status.PROCESSING || !latest) {
                return;
            }
            Status next = ProviderPaymentMachine.next(payment.status(), trigger).orElseThrow();
            store.move(paymentId, payment.status(), next, refused.tombstoned() ? NEVER_CAPTURED : refused.code(), null);
            if (voidOwed) {
                store.authVoid(paymentId, "PENDING");
            }
            // Read again: the webhook carries the failure code just written.
            webhooks.enqueue(payment.merchantId(), "payment.failed",
                    WebhookData.of(store.lock(paymentId), "failed", null));
        });
    }

    private void noAnswer(UUID paymentId) {
        transaction.executeWithoutResult(tx -> {
            ProviderPayment payment = store.lock(paymentId);
            ProviderPaymentMachine.next(payment.status(), Trigger.RESOLVE_NO_ANSWER).ifPresent(next -> {
                store.move(paymentId, payment.status(), next, null, null);
                log.warn("Payment {} could not be resolved at the gateway; it is {}", paymentId, next);
            });
        });
    }

    private int retryLater(UUID paymentId, Status status, Duration cap) {
        return store.backOff(paymentId, status, cap, ThreadLocalRandom.current().nextDouble());
    }
}
