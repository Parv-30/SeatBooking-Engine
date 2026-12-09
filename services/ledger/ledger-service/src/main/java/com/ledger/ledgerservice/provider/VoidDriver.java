package com.ledger.ledgerservice.provider;

import com.ledger.ledgerservice.gateway.CardGatewayClient;
import com.ledger.ledgerservice.gateway.GatewayResult;
import com.ledger.ledgerservice.merchant.ProviderError;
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
 * Gives back what the card network holds for a payment that will not be posted (RFC 0002 sections
 * 5.5 and 9.6). Two kinds of payment owe this:
 * <ul>
 * <li>{@code VOID_PENDING}: money may have been taken. The capture key is settled first; a capture
 * is then voided, or refunded in full if a person chose that. The payment is {@code FAILED} only
 * once that is confirmed, or the capture is ruled out.
 * <li>{@code FAILED} with {@code auth_void_status} {@code PENDING} or {@code ESCALATED}: nothing was
 * taken but the authorization is still held. It is voided; the payment stays {@code FAILED}.
 * </ul>
 * Nothing is posted to the ledger. As in {@link CardPaymentDriver}, any number of callers may work
 * on one payment: gateway calls are idempotent by key and made without a transaction, and every
 * answer is recorded under the row lock only if the state still allows it. A new key is used only
 * after the last one was definitively refused. After twenty calls that got nowhere the void is
 * escalated to a person. A held authorization is still tried about once an hour after that, because
 * no API can ask for it and an outage of the gateway alone must not leave it on the card.
 */
@Component
@ConditionalOnProperty(name = "ledger.merchant.enabled", havingValue = "true")
public class VoidDriver {

    /** The failure code of a payment that was ended by a void. */
    static final String UNRECOVERABLE = "LEDGER_UNRECOVERABLE";

    private static final Logger log = LoggerFactory.getLogger(VoidDriver.class);
    private static final int MAX_ATTEMPTS = 20;
    private static final Duration RETRY_CAP = Duration.ofMinutes(5);
    private static final Duration ESCALATED_RETRY_CAP = Duration.ofHours(1);

    private final PaymentStore store;
    private final CardGatewayClient gateway;
    private final WebhookOutbox webhooks;
    private final MeterRegistry meters;
    private final CrashHooks hooks;
    private final TransactionTemplate transaction;

    VoidDriver(PaymentStore store, CardGatewayClient gateway, WebhookOutbox webhooks, MeterRegistry meters,
               CrashHooks hooks, PlatformTransactionManager transactionManager) {
        this.store = store;
        this.gateway = gateway;
        this.webhooks = webhooks;
        this.meters = meters;
        this.hooks = hooks;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    /** Takes the owed void as far as the gateway lets it now. Does nothing if none is owed. */
    public void advance(UUID paymentId) {
        Card card = store.card(paymentId);
        if (!owed(card)) {
            return;
        }
        if (card.chargeId() == null) {
            GatewayResult authorization = gateway.resolve(paymentId + ":authorize:" + card.authorizeAttempt());
            if (authorization instanceof GatewayResult.Refused) {
                neverCaptured(paymentId);
                return;
            }
            if (!(authorization instanceof GatewayResult.Ok ok)) {
                gotNowhere(card, authorization);
                return;
            }
            transaction.executeWithoutResult(tx -> {
                store.lock(paymentId);
                store.storeCharge(paymentId, ok.chargeId());
            });
            card = store.card(paymentId);
            if (!owed(card)) {
                return;
            }
        }
        if (card.status() == Status.VOID_PENDING) {
            // resolve, not a lookup: it reports a success of any attempt and otherwise rules it out.
            GatewayResult capture = gateway.resolve(paymentId + ":capture:" + card.captureAttempt());
            if (capture instanceof GatewayResult.Refused) {
                neverCaptured(paymentId);
                return;
            }
            if (!(capture instanceof GatewayResult.Ok)) {
                gotNowhere(card, capture);
                return;
            }
        }
        // An authorization that was never captured can only be voided, whatever was chosen.
        boolean refund = card.status() == Status.VOID_PENDING && RetryVoidRequest.REFUND.equals(card.voidMode());
        GatewayResult result = refund
                ? gateway.refund(voidKey(card, RetryVoidRequest.REFUND), card.chargeId(), card.amountMinor())
                : gateway.voidCharge(voidKey(card, RetryVoidRequest.VOID), card.chargeId());
        hooks.at("after-void-call", paymentId);
        if (result instanceof GatewayResult.Ok) {
            returned(paymentId);
        } else {
            gotNowhere(card, result);
        }
    }

    /**
     * Reopens an escalated void with the chosen mode. Before the mode changes, the key of the old
     * one is looked up (never resolved: that would rule it out for good). If it succeeded, the money
     * has gone back and the payment ends here. Without an answer the mode still changes: the gateway
     * refuses to void a refunded charge and to refund a voided one.
     *
     * @throws ProviderError {@code 409 NOT_ESCALATED} if the payment is not {@code VOID_ESCALATED}
     */
    void retry(ProviderPayment payment, String mode) {
        UUID paymentId = payment.paymentId();
        Card card = store.card(paymentId);
        if (card.status() != Status.VOID_ESCALATED) {
            throw notEscalated();
        }
        if (!mode.equals(card.voidMode())
                && gateway.operation(voidKey(card, card.voidMode())) instanceof GatewayResult.Ok) {
            returned(paymentId);
            return;
        }
        transaction.executeWithoutResult(tx -> {
            Status status = store.lock(paymentId).status();
            if (status != Status.VOID_ESCALATED) {
                throw notEscalated();
            }
            // Starts the attempts again. The key number is already the right one: a refusal raised it.
            store.move(paymentId, status, ProviderPaymentMachine.next(status, Trigger.RETRY_VOID).orElseThrow(),
                    null, null);
            store.voidMode(paymentId, mode);
        });
    }

    private static boolean owed(Card card) {
        return card.status() == Status.VOID_PENDING
                || (card.status() == Status.FAILED
                && ("PENDING".equals(card.authVoidStatus()) || "ESCALATED".equals(card.authVoidStatus())));
    }

    private static String voidKey(Card card, String mode) {
        return card.paymentId() + (RetryVoidRequest.REFUND.equals(mode) ? ":void-refund:" : ":void:")
                + card.voidAttempt();
    }

    private static ProviderError notEscalated() {
        return new ProviderError(409, "NOT_ESCALATED");
    }

    /** The money, or the authorization, is back at the card. */
    private void returned(UUID paymentId) {
        transaction.executeWithoutResult(tx -> {
            ProviderPayment payment = store.lock(paymentId);
            ProviderPaymentMachine.next(payment.status(), Trigger.VOID_CONFIRMED).ifPresentOrElse(next -> {
                fail(payment, next);
                // Also keeps a late answer of the authorize from asking for another void.
                store.authVoid(paymentId, "DONE");
                webhook(paymentId, "payment.failed", "failed");
            }, () -> {
                if (payment.authVoidStatus() != null) {
                    store.authVoid(paymentId, "DONE");
                }
            });
        });
    }

    /** The gateway ruled out that money was taken, or will be. */
    private void neverCaptured(UUID paymentId) {
        transaction.executeWithoutResult(tx -> {
            ProviderPayment payment = store.lock(paymentId);
            boolean authorized = store.card(paymentId).chargeId() != null;
            ProviderPaymentMachine.next(payment.status(), Trigger.CARD_NEVER_CAPTURED).ifPresentOrElse(next -> {
                fail(payment, next);
                if (authorized) {
                    store.authVoid(paymentId, "PENDING");
                }
                webhook(paymentId, "payment.failed", "failed");
            }, () -> {
                // Already failed and nothing was ever authorized: there is nothing to void.
                if (!authorized) {
                    store.authVoid(paymentId, null);
                }
            });
        });
    }

    private void fail(ProviderPayment payment, Status next) {
        store.move(payment.paymentId(), payment.status(), next, UNRECOVERABLE, null);
    }

    /**
     * Counts a call that did not finish the void and escalates the twentieth. Nothing is counted if
     * the payment has moved on since the call was made, so one refused key counts once.
     */
    private void gotNowhere(Card asked, GatewayResult result) {
        UUID paymentId = asked.paymentId();
        transaction.executeWithoutResult(tx -> {
            ProviderPayment payment = store.lock(paymentId);
            Card now = store.card(paymentId);
            if (!owed(now) || now.status() != asked.status() || now.voidAttempt() != asked.voidAttempt()
                    || !now.voidMode().equals(asked.voidMode())) {
                return;
            }
            boolean escalated = "ESCALATED".equals(now.authVoidStatus());
            int attempts = store.backOff(paymentId, now.status(), escalated ? ESCALATED_RETRY_CAP : RETRY_CAP,
                    ThreadLocalRandom.current().nextDouble());
            // A refused authorize or capture does not come here, so this is a refused void or refund.
            if (result instanceof GatewayResult.Refused refused) {
                log.warn("The void of payment {} was refused: {}", paymentId, refused.code());
                if (!refused.tombstoned()) {
                    store.nextVoidAttempt(paymentId);
                }
            }
            // Once only: the later tries of an escalated authorization tell nobody anything new.
            if (attempts >= MAX_ATTEMPTS && !escalated) {
                escalate(payment);
            }
        });
    }

    private void escalate(ProviderPayment payment) {
        UUID paymentId = payment.paymentId();
        ProviderPaymentMachine.next(payment.status(), Trigger.VOID_ATTEMPTS_EXHAUSTED).ifPresentOrElse(
                next -> store.move(paymentId, payment.status(), next, null, null),
                () -> store.authVoid(paymentId, "ESCALATED"));
        webhook(paymentId, "payment.attention", payment.status() == Status.FAILED ? "failed" : "processing");
        meters.counter("seatflow_alert_total", "code", "VOID_ESCALATED").increment();
        log.error("alert=VOID_ESCALATED payment {} could not be voided in {} attempts; a person has to act",
                paymentId, MAX_ATTEMPTS);
    }

    /** In the caller's transaction, from the row as it is after the change. */
    private void webhook(UUID paymentId, String type, String status) {
        ProviderPayment payment = store.lock(paymentId);
        webhooks.enqueue(payment.merchantId(), type, WebhookData.of(payment, status, null));
    }
}
