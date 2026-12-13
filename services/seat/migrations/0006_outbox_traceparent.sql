-- W3C traceparent of the span that wrote the event, sent by the relay as a Kafka header. NULL when there
-- was no span (sweeper, consumers, rows written before this column).
ALTER TABLE outbox ADD COLUMN traceparent text;
