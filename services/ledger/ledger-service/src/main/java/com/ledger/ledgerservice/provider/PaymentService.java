package com.ledger.ledgerservice.provider;

import com.ledger.ledgerservice.merchant.ProviderError;
import com.ledger.ledgerservice.provider.PaymentStore.ProviderPayment;
import com.ledger.ledgerservice.provider.ProviderPaymentMachine.Status;
import com.ledger.ledgerservice.provider.ProviderPaymentMachine.Trigger;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/** The merchant's payments. Nothing here calls out of the process; see {@link CardPaymentDriver}. */
@Service
@ConditionalOnProperty(name = "ledger.merchant.enabled", havingValue = "true")
public class PaymentService {

    public record Created(ProviderPayment payment, boolean replayed) {
    }

    private static final String KIND = "PAYMENT";
    private static final Pattern CARD_TOKEN = Pattern.compile("tok_[A-Za-z0-9]{8,64}");
    /** The metadata is copied into webhooks, whose receiver accepts at most 16 KB. */
    private static final int MAX_METADATA_BYTES = 4096;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final PaymentStore store;

    public PaymentService(PaymentStore store) {
        this.store = store;
    }

    /** The ledger idempotency key of a payment's charge. */
    static String ledgerKey(UUID paymentId) {
        return "pay:" + paymentId;
    }

    /**
     * Returns the payment stored under the key, or creates one in {@code PROCESSING}. The replay is
     * decided before any check of the deadline, the token or the state, so a resend of an applied
     * create is never refused.
     */
    @Transactional
    public Created insertOrReplay(String merchant, String key, CreatePaymentRequest r) {
        store.lockReference(merchant, KIND, r.reference());
        String hash = RequestHash.payment(r);
        Optional<ProviderPayment> prior = store.findByKey(merchant, key);
        if (prior.isPresent()) {
            return replay(prior.get(), hash);
        }
        if (store.tombstoned(merchant, KIND, r.reference())) {
            throw new ProviderError(409, "REFERENCE_TOMBSTONED");
        }
        if (store.findByReference(merchant, r.reference()).isPresent()) {
            throw new ProviderError(409, "REFERENCE_ALREADY_USED");
        }
        validate(r);
        Optional<ProviderPayment> inserted = store.insertProcessing(merchant, key, hash, r);
        if (inserted.isPresent()) {
            return new Created(inserted.get(), false);
        }
        // The reference is locked, so the same key was just taken by a create of another reference.
        return replay(store.findByKey(merchant, key).orElseThrow(), hash);
    }

    private static Created replay(ProviderPayment prior, String hash) {
        if (!prior.requestHash().equals(hash)) {
            throw new ProviderError(409, "IDEMPOTENCY_CONFLICT");
        }
        return new Created(prior, true);
    }

    private void validate(CreatePaymentRequest r) {
        if (r.captureBy() == null || r.metadata() == null || !storable(r.metadata())) {
            throw CreatePaymentRequest.invalid();
        }
        if (!store.now().isBefore(r.captureBy())) {
            throw new ProviderError(422, "CAPTURE_DEADLINE_PASSED");
        }
        if (r.method().cardToken() == null || !CARD_TOKEN.matcher(r.method().cardToken()).matches()) {
            throw new ProviderError(422, "INVALID_TOKEN");
        }
    }

    private static boolean storable(Map<String, String> metadata) {
        // jsonb cannot hold a NUL character.
        return JSON.writeValueAsBytes(metadata).length <= MAX_METADATA_BYTES
                && metadata.entrySet().stream()
                .noneMatch(e -> e.getKey().indexOf(0) >= 0 || e.getValue().indexOf(0) >= 0);
    }

    public Optional<ProviderPayment> find(String merchant, UUID paymentId) {
        return store.find(merchant, paymentId);
    }

    public Optional<ProviderPayment> findByReference(String merchant, String reference) {
        return store.findByReference(merchant, reference);
    }

    /**
     * Returns the payment of the reference. If there is none, the reference is tombstoned, so that
     * none can be created later: empty means exactly that, and the tombstone commits with it.
     * Under the same lock as create, so one of the two wins.
     */
    @Transactional
    public Optional<ProviderPayment> resolve(String merchant, String reference) {
        store.lockReference(merchant, KIND, reference);
        Optional<ProviderPayment> found = store.findByReference(merchant, reference);
        if (found.isEmpty()) {
            store.tombstone(merchant, KIND, reference);
            return Optional.empty();
        }
        // A PROCESSING payment is forced by the card driver, which has to ask the gateway first.
        return Optional.of(store.lock(found.get().paymentId()));
    }

    /**
     * Gives up posting a captured payment: it moves to {@code VOID_PENDING}, unless the ledger
     * already holds a transaction under the payment's key.
     *
     * @return true if it moved
     */
    @Transactional
    public boolean postingExhausted(UUID paymentId) {
        ProviderPayment payment = store.lock(paymentId);
        Optional<Status> next = ProviderPaymentMachine.next(payment.status(), Trigger.POSTING_IMPOSSIBLE);
        if (next.isEmpty() || store.postedUnder(ledgerKey(paymentId)).isPresent()) {
            return false;
        }
        return store.move(paymentId, payment.status(), next.get(), null, null);
    }
}
