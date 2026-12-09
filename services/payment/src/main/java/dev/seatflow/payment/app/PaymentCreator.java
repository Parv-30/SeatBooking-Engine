package dev.seatflow.payment.app;

import dev.seatflow.platform.admin.ApiException;
import dev.seatflow.platform.outbox.OutboxWriter;
import dev.seatflow.platform.web.CorrelationFilter;
import dev.seatflow.platform.web.Ids;
import dev.seatflow.payment.store.BookingFlagStore;
import dev.seatflow.payment.store.Locks;
import dev.seatflow.payment.store.PaymentRow;
import dev.seatflow.payment.store.PaymentStore;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** P1 of RFC 0002 5.2: create the payment record. It never calls the provider; the worker does, later. */
@Service
public class PaymentCreator {

    static final String CURRENCY = "INR";

    private final Locks locks;
    private final PaymentStore payments;
    private final BookingFlagStore flags;
    private final OutboxWriter outbox;

    public PaymentCreator(Locks locks, PaymentStore payments, BookingFlagStore flags, OutboxWriter outbox) {
        this.locks = locks;
        this.payments = payments;
        this.flags = flags;
        this.outbox = outbox;
    }

    @Transactional
    public PaymentRow create(CreatePayment c) {
        locks.booking(c.bookingId());                                  // always first, row or no row
        var existing = payments.findByBooking(c.bookingId());
        if (existing.isPresent()) {
            return existing.get();                                     // before pay_by, flag, token, state checks
        }
        if (flags.exists(c.bookingId())) {
            throw new ApiException(409, "BOOKING_CLOSED");
        }
        if (!payments.dbNow().isBefore(c.payBy())) {
            throw new ApiException(409, "PAY_BY_EXPIRED");
        }
        String correlationId = orElse(MDC.get(CorrelationFilter.CORRELATION_ID), Ids.correlationId());
        String traceId = orElse(MDC.get(CorrelationFilter.TRACE_ID), Ids.traceId());
        PaymentRow row = payments.insertInitiated(c.bookingId(), c.userId(), c.amountPaise(), c.payBy(),
                c.cardToken(), correlationId, traceId);
        outbox.add(PaymentEvents.initiated(row, CURRENCY), PaymentEvents.TOPIC, row.paymentId().toString());
        return row;
    }

    private static String orElse(String value, String fallback) {
        return value == null || value.isEmpty() ? fallback : value;
    }
}
