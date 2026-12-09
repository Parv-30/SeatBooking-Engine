package dev.seatflow.booking.saga;

import io.micrometer.core.instrument.MeterRegistry;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** An alert is an ERROR log line with {@code alert=true} and an {@code alertType} plus a counter {@code booking_alerts_total{type}}. */
@Component
public class SagaAlerts {

    private static final Logger LOG = LoggerFactory.getLogger(SagaAlerts.class);
    private final MeterRegistry meters;

    public SagaAlerts(MeterRegistry meters) {
        this.meters = meters;
    }

    public void raise(String type, UUID bookingId, String detail) {
        meters.counter("booking_alerts_total", "type", type).increment();
        LOG.atError().addKeyValue("alert", true).addKeyValue("alertType", type).addKeyValue("bookingId", bookingId).addKeyValue("detail", detail)
                .log("alert");
    }
}
