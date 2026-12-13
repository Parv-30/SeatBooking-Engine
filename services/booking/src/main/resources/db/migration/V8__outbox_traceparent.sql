-- The W3C traceparent of the request that wrote the event, sent by the relay as a Kafka header. Null without the
-- tracing agent. Nullable, so the previous version keeps inserting during a rolling update.
ALTER TABLE outbox ADD COLUMN traceparent text;
