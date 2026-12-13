-- Messaging tables of a SeatFlow Java service (same columns as the Seat tables).
-- Each service copies this file as src/main/resources/db/migration/V1__messaging.sql and adds later
-- columns (outbox.traceparent) with its own *__outbox_traceparent.sql migration.

-- Transactional outbox: written in the same transaction as the business change.
CREATE TABLE outbox (
  id            bigserial PRIMARY KEY,
  event_id      uuid NOT NULL UNIQUE,
  topic         text NOT NULL,
  key           text NOT NULL,
  aggregate_id  text NOT NULL,
  aggregate_seq bigint NOT NULL,
  body          jsonb NOT NULL,
  created_at    timestamptz NOT NULL DEFAULT now(),
  published_at  timestamptz,
  traceparent   text
);
CREATE INDEX outbox_unpublished_idx ON outbox (id) WHERE published_at IS NULL;

-- Per-aggregate event sequence, incremented inside the writer's transaction.
CREATE TABLE aggregate_seq (
  producer     text   NOT NULL,
  aggregate_id text   NOT NULL,
  seq          bigint NOT NULL CHECK (seq >= 1),
  PRIMARY KEY (producer, aggregate_id)
);

-- Consumer inbox: one row per (consumer, event), written with the business change.
CREATE TABLE processed_event (
  consumer text NOT NULL,
  event_id uuid NOT NULL,
  at       timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (consumer, event_id)
);
