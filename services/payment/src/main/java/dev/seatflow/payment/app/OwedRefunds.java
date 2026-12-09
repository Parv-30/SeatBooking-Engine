package dev.seatflow.payment.app;

import dev.seatflow.payment.domain.PaymentStatus;
import dev.seatflow.payment.store.Locks;
import dev.seatflow.payment.store.PaymentRow;
import dev.seatflow.payment.store.PaymentStore;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Creates the 100% compensation refund (R1) for every SETTLED payment flagged {@code refund_on_settle} that has no
 * refund row: the payment settled after its booking was already compensating, or the event path missed it. Each
 * booking is its own transaction under the same locks as the consumer, so running this beside the consumer, or
 * twice at once, creates exactly one refund (the existing-refund check and UNIQUE(booking_id) both guard it).
 */
@Component
public class OwedRefunds {

    public static final String TRIGGER = "COMPENSATION";
    private static final Logger LOG = LoggerFactory.getLogger(OwedRefunds.class);

    private final PaymentStore payments;
    private final Locks locks;
    private final RefundCreator creator;
    private final TransactionTemplate tx;

    public OwedRefunds(PaymentStore payments, Locks locks, RefundCreator creator, PlatformTransactionManager tm) {
        this.payments = payments;
        this.locks = locks;
        this.creator = creator;
        this.tx = new TransactionTemplate(tm);
    }

    /** One pass; the worker calls it. Returns the number of refunds created. */
    public int sweep(int limit) {
        List<UUID> owed = payments.owedRefundBookings(limit);
        int created = 0;
        for (UUID booking : owed) {
            try {
                if (tx.execute(status -> createOne(booking)) == RefundOutcome.CREATED) {
                    created++;
                }
            } catch (RuntimeException e) {
                LOG.atError().addKeyValue("bookingId", booking).setCause(e).log("owed refund could not be created");
            }
        }
        return created;
    }

    private RefundOutcome createOne(UUID bookingId) {
        locks.booking(bookingId);
        PaymentRow row = payments.lockByBooking(bookingId).orElse(null);
        if (row == null || row.status() != PaymentStatus.SETTLED || !row.refundOnSettle()) {
            return RefundOutcome.NOTHING;
        }
        return creator.create(row, RefundCommand.full(bookingId, TRIGGER, EventContext.NONE));
    }
}
