package dev.seatflow.platform.inbox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.seatflow.platform.web.CorrelationFilter;
import java.io.IOException;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.MDC;
import org.springframework.kafka.listener.RecordInterceptor;

/**
 * Puts the event's correlationId and traceId in the MDC while it is handled, so that logs and the
 * events the handler writes carry them.
 */
class CorrelationRecordInterceptor implements RecordInterceptor<Object, Object> {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Override
    public ConsumerRecord<Object, Object> intercept(
            ConsumerRecord<Object, Object> record, Consumer<Object, Object> consumer) {
        if (record.value() instanceof byte[] value) {
            try {
                JsonNode envelope = JSON.readTree(value);
                if (envelope != null) {
                    put(CorrelationFilter.CORRELATION_ID, envelope.path("correlationId"));
                    put(CorrelationFilter.TRACE_ID, envelope.path("traceId"));
                }
            } catch (IOException e) {
                // An unreadable message is rejected by EventReader.
            }
        }
        return record;
    }

    @Override
    public void afterRecord(ConsumerRecord<Object, Object> record, Consumer<Object, Object> consumer) {
        MDC.remove(CorrelationFilter.CORRELATION_ID);
        MDC.remove(CorrelationFilter.TRACE_ID);
    }

    private static void put(String key, JsonNode value) {
        if (value.isTextual()) {
            MDC.put(key, value.asText());
        }
    }
}
