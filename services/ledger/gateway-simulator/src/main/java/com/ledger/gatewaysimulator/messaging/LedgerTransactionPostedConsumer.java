package com.ledger.gatewaysimulator.messaging;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.ledger.gatewaysimulator.domain.ExternalWithdrawal;
import com.ledger.gatewaysimulator.domain.SupportedCurrencies;
import com.ledger.gatewaysimulator.service.WithdrawalSubmissionService;
import com.rabbitmq.client.Channel;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.UUID;

/**
 * Consumes {@code ledger.transaction.posted}, filtered to {@code transactionType ==
 * "WITHDRAWAL_EXTERNAL"}. Unknown payload fields (e.g. {@code debitAccountVersion}) are ignored.
 *
 * <p>Ack discipline (H9):
 * <ul>
 *   <li>Not a withdrawal, or a withdrawal not paid into {@code external-clearing-{currency}}:
 *       ack (log + metric for the latter).</li>
 *   <li>Malformed message (missing/invalid {@code outboxEventId} header, unparseable JSON, missing
 *       or invalid fields, unsupported currency): error log + metric, reject WITHOUT requeue --
 *       redelivering it can never succeed.</li>
 *   <li>Valid withdrawal: dedup row + withdrawal row are written in one transaction; ack only after
 *       it commits. Any failure there (DB down, etc.) is transient: nack WITH requeue, and since the
 *       dedup row rolled back too, the redelivery is processed normally.</li>
 * </ul>
 */
@Component
@ConditionalOnProperty(name = "sim.legacy.enabled", havingValue = "true", matchIfMissing = true)
public class LedgerTransactionPostedConsumer {

    private static final Logger log = LoggerFactory.getLogger(LedgerTransactionPostedConsumer.class);

    private static final String WITHDRAWAL_EXTERNAL_TYPE = "WITHDRAWAL_EXTERNAL";

    private final WithdrawalSubmissionService submissionService;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meterRegistry;

    public LedgerTransactionPostedConsumer(WithdrawalSubmissionService submissionService,
                                            ObjectMapper objectMapper,
                                            MeterRegistry meterRegistry) {
        this.submissionService = submissionService;
        this.objectMapper = objectMapper;
        this.meterRegistry = meterRegistry;
    }

    record WithdrawalEvent(UUID eventId, UUID transactionId, String debitAccountRef, String creditAccountRef,
                           long amountMinor, String currency) {
    }

    static final class MalformedEventException extends Exception {
        MalformedEventException(String message) {
            super(message);
        }
    }

    @RabbitListener(queues = MessagingConstants.GATEWAY_SIM_TRANSACTION_POSTED_QUEUE, ackMode = "MANUAL")
    public void handle(Message message, Channel channel) throws IOException {
        long deliveryTag = message.getMessageProperties().getDeliveryTag();
        Object outboxEventIdHeader = message.getMessageProperties()
                .getHeaders().get(MessagingConstants.HEADER_OUTBOX_EVENT_ID);

        if (outboxEventIdHeader == null) {
            meterRegistry.counter("gateway_sim.rabbitmq.missing_event_id").increment();
            log.error("Dropping ledger.transaction.posted message without an {} header (messageId={}): cannot dedup it",
                    MessagingConstants.HEADER_OUTBOX_EVENT_ID, message.getMessageProperties().getMessageId());
            channel.basicReject(deliveryTag, false);
            return;
        }

        JsonNode payload;
        try {
            payload = objectMapper.readTree(message.getBody());
            if (payload == null || !payload.isObject()) {
                throw new MalformedEventException("payload is not a JSON object");
            }
        } catch (JacksonException | MalformedEventException e) {
            rejectMalformed(channel, deliveryTag, outboxEventIdHeader, e.getMessage());
            return;
        }

        String transactionType = payload.path("transactionType").asString("TRANSFER");
        if (!WITHDRAWAL_EXTERNAL_TYPE.equals(transactionType)) {
            // Every ledger.transaction.posted event flows through this queue; non-withdrawals are
            // acked and ignored.
            channel.basicAck(deliveryTag, false);
            return;
        }

        WithdrawalEvent event;
        try {
            event = parseWithdrawal(outboxEventIdHeader, payload);
        } catch (MalformedEventException e) {
            rejectMalformed(channel, deliveryTag, outboxEventIdHeader, e.getMessage());
            return;
        }

        // H13: only money actually paid into the currency's external clearing account is an
        // external withdrawal. A WITHDRAWAL_EXTERNAL between two customer accounts must not be
        // "refunded" from clearing later.
        String expectedClearingRef = ExternalWithdrawal.EXTERNAL_CLEARING_PREFIX + event.currency();
        if (!expectedClearingRef.equals(event.creditAccountRef())) {
            meterRegistry.counter("gateway_sim.withdrawal.ignored_non_clearing").increment();
            log.warn("Ignoring WITHDRAWAL_EXTERNAL transaction {} (event {}): credit account {} is not {}",
                    event.transactionId(), event.eventId(), event.creditAccountRef(), expectedClearingRef);
            channel.basicAck(deliveryTag, false);
            return;
        }

        try {
            submissionService.submitIfNew(event.eventId(), event.transactionId(), event.debitAccountRef(),
                    event.creditAccountRef(), event.amountMinor(), event.currency());
        } catch (RuntimeException e) {
            meterRegistry.counter("gateway_sim.withdrawal.consume_failure").increment();
            log.error("Failed to record withdrawal for transaction {} (event {}); requeueing: {}",
                    event.transactionId(), event.eventId(), e.getMessage(), e);
            channel.basicNack(deliveryTag, false, true);
            return;
        }
        channel.basicAck(deliveryTag, false);
    }

    private void rejectMalformed(Channel channel, long deliveryTag, Object eventId, String reason) throws IOException {
        meterRegistry.counter("gateway_sim.rabbitmq.malformed_event").increment();
        log.error("Rejecting malformed ledger.transaction.posted event {} (not requeued): {}", eventId, reason);
        channel.basicReject(deliveryTag, false);
    }

    private static WithdrawalEvent parseWithdrawal(Object outboxEventIdHeader, JsonNode payload)
            throws MalformedEventException {
        UUID eventId = parseUuid(outboxEventIdHeader.toString(), "outboxEventId header");
        UUID transactionId = parseUuid(payload.path("transactionId").asString(null), "transactionId");
        String debitAccountRef = requireText(payload, "debitAccountRef");
        String creditAccountRef = requireText(payload, "creditAccountRef");

        JsonNode amountNode = payload.path("amountMinor");
        if (!amountNode.canConvertToLong() || !amountNode.isIntegralNumber() || amountNode.asLong() <= 0) {
            throw new MalformedEventException("amountMinor must be a positive integer, got " + amountNode);
        }
        String currency = requireText(payload, "currency");
        if (!SupportedCurrencies.isSupported(currency)) {
            throw new MalformedEventException("unsupported currency " + currency);
        }
        return new WithdrawalEvent(eventId, transactionId, debitAccountRef, creditAccountRef,
                amountNode.asLong(), currency);
    }

    private static String requireText(JsonNode payload, String field) throws MalformedEventException {
        JsonNode node = payload.path(field);
        if (!node.isString() || node.asString().isBlank()) {
            throw new MalformedEventException(field + " is missing or blank");
        }
        return node.asString();
    }

    private static UUID parseUuid(String raw, String field) throws MalformedEventException {
        if (raw == null) {
            throw new MalformedEventException(field + " is missing");
        }
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException e) {
            throw new MalformedEventException(field + " is not a UUID: " + raw);
        }
    }
}
