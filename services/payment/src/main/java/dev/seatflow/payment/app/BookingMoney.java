package dev.seatflow.payment.app;

import dev.seatflow.payment.provider.ProviderClient;
import dev.seatflow.payment.provider.ProviderModels.Listed;
import dev.seatflow.payment.provider.ProviderModels.PaymentReport;
import dev.seatflow.payment.provider.ProviderModels.Posting;
import dev.seatflow.payment.provider.ProviderModels.PostingPage;
import dev.seatflow.payment.provider.ProviderModels.ProviderRefund;
import dev.seatflow.payment.provider.ProviderRead;
import dev.seatflow.payment.store.PaymentStore;
import dev.seatflow.payment.store.RefundStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * One booking's money as two systems record it, for an admin: SeatFlow's payment and refund rows, and what the
 * provider's merchant API answers for the same booking. It only reads. After the first answer that is not clean no
 * further call is made, and nothing is retried: a side that was not read is {@code UNAVAILABLE}, never guessed.
 */
@Component
public class BookingMoney {

    /** The reports have no filter, so a booking's entries are found by walking them from the start. */
    private static final int MAX_PAGES = 20;
    /** No new provider call starts after this, so the answer arrives before the caller gives up. */
    private static final Duration BUDGET = Duration.ofSeconds(5);

    public record View(UUID bookingId, Ours seatflow, Theirs provider, List<Check> checks) {
    }

    public record Ours(PaymentStore.Money payment, RefundStore.Money refund) {
    }

    public record Theirs(Side<PaymentReport> payment, Side<ProviderRefund> refund, Entries entries) {
    }

    /** {@code state} is {@code FOUND}, {@code NONE} or {@code UNAVAILABLE}; {@code record} only with {@code FOUND}. */
    public record Side<T>(String state, T record) {

        static <T> Side<T> found(T record) {
            return new Side<>("FOUND", record);
        }

        static <T> Side<T> none() {
            return new Side<>("NONE", null);
        }

        static <T> Side<T> unavailable() {
            return new Side<>("UNAVAILABLE", null);
        }

        static <T> Side<T> of(ProviderRead<T> read) {
            return switch (read) {
                case ProviderRead.Found<T> f -> found(f.value());
                case ProviderRead.Missing<T> m -> none();
                case ProviderRead.Unavailable<T> u -> unavailable();
            };
        }

        boolean missing() {
            return "NONE".equals(state);
        }

        boolean unread() {
            return "UNAVAILABLE".equals(state);
        }
    }

    /** {@code state} is {@code COMPLETE}, {@code PARTIAL} (not every page was read) or {@code UNAVAILABLE}. */
    public record Entries(String state, List<Posting> items) {
    }

    public record Check(String subject, String result, Long seatflowPaise, Long providerPaise) {
    }

    private final PaymentStore payments;
    private final RefundStore refunds;
    private final ProviderClient provider;

    public BookingMoney(PaymentStore payments, RefundStore refunds, ProviderClient provider) {
        this.payments = payments;
        this.refunds = refunds;
        this.provider = provider;
    }

    public View read(UUID bookingId) {
        PaymentStore.Money payment = payments.money(bookingId).orElse(null);
        RefundStore.Money refund = refunds.money(bookingId).orElse(null);
        long deadline = System.nanoTime() + BUDGET.toNanos();

        Side<PaymentReport> theirPayment = Side.of(provider.inspectPayment(bookingId.toString()));
        String refundReference = "refund:" + bookingId;
        Side<ProviderRefund> theirRefund = theirPayment.unread() || System.nanoTime() > deadline
                ? Side.unavailable() : Side.of(provider.inspectRefund(refundReference));
        UUID providerPaymentId = theirPayment.record() != null ? theirPayment.record().paymentId()
                : payment == null ? null : payment.providerPaymentId();
        Entries entries = theirRefund.unread() ? new Entries("UNAVAILABLE", List.of())
                : entries(bookingId.toString(), refundReference, providerPaymentId, deadline);

        return new View(bookingId, new Ours(payment, refund), new Theirs(theirPayment, theirRefund, entries),
                MoneyChecks.of(payment, refund, theirPayment, theirRefund, entries));
    }

    private Entries entries(String reference, String refundReference, UUID providerPaymentId, long deadline) {
        List<Posting> mine = new ArrayList<>();
        String after = null;
        for (int page = 0; page < MAX_PAGES && System.nanoTime() <= deadline; page++) {
            if (!(provider.postings(after) instanceof ProviderRead.Found<PostingPage> found)) {
                return new Entries("UNAVAILABLE", List.of());
            }
            for (Listed listed : found.value().items()) {
                if (reference.equals(listed.reference()) || refundReference.equals(listed.reference())
                        || (providerPaymentId != null && providerPaymentId.equals(listed.paymentId()))) {
                    mine.add(listed.posting());
                }
            }
            after = found.value().next();
            if (after == null) {
                return new Entries("COMPLETE", mine);
            }
        }
        return new Entries("PARTIAL", mine);
    }
}
