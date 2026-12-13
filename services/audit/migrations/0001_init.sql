-- Every table is insert-only for audit_app (default privileges SELECT, INSERT).
CREATE TABLE processed_event (
  consumer text NOT NULL,
  event_id uuid NOT NULL,
  at       timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (consumer, event_id)
);

-- What arrived, in canonical form. A row with no audit_event row of the same event_id is still buffered.
CREATE TABLE audit_received (
  event_id      uuid PRIMARY KEY,
  producer      text   NOT NULL,
  aggregate_id  text   NOT NULL,
  aggregate_seq bigint NOT NULL,
  topic         text   NOT NULL,
  canonical     text   NOT NULL,
  received_at   timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX audit_received_chain_idx ON audit_received (producer, aggregate_id, aggregate_seq);

CREATE TABLE audit_event (
  id                bigserial PRIMARY KEY,
  producer          text   NOT NULL,
  aggregate_id      text   NOT NULL,
  chain_index       bigint NOT NULL,          -- position in the chain, 1..n; what the hashes link
  kind              text   NOT NULL CHECK (kind IN ('EVENT','GAP','LATE','CONFLICT')),
  sequence_number   bigint NOT NULL,          -- aggregateSeq; first missing one for a GAP
  sequence_to       bigint NOT NULL,          -- same as sequence_number except for a GAP
  event_id          uuid,
  event_type        text   NOT NULL,
  previous_hash     text   NOT NULL,
  event_hash        text   NOT NULL,
  canonical_payload text   NOT NULL,          -- text, never jsonb: the hashed bytes must not be rewritten
  occurred_at       timestamptz NOT NULL,
  recorded_at       timestamptz NOT NULL DEFAULT now(),  -- not hashed
  actor_role     text, correlation_id text, trace_id   text,
  booking_id     text, show_id        text, user_id    text,
  payment_id     text, refund_id      text, hold_id    text,
  UNIQUE (producer, aggregate_id, chain_index)
);
CREATE UNIQUE INDEX audit_event_seq_idx ON audit_event (producer, aggregate_id, sequence_number) WHERE kind = 'EVENT';
CREATE UNIQUE INDEX audit_event_id_idx ON audit_event (event_id) WHERE event_id IS NOT NULL;
CREATE INDEX audit_event_booking_idx ON audit_event (booking_id) WHERE booking_id IS NOT NULL;
CREATE INDEX audit_event_show_idx ON audit_event (show_id, id) WHERE show_id IS NOT NULL;
CREATE INDEX audit_event_user_idx ON audit_event (user_id, id) WHERE user_id IS NOT NULL;
CREATE INDEX audit_event_corr_idx ON audit_event (correlation_id, id);
CREATE INDEX audit_event_payment_idx ON audit_event (payment_id) WHERE payment_id IS NOT NULL;
CREATE INDEX audit_event_refund_idx ON audit_event (refund_id) WHERE refund_id IS NOT NULL;
CREATE INDEX audit_event_hold_idx ON audit_event (hold_id) WHERE hold_id IS NOT NULL;
CREATE INDEX audit_event_aggregate_idx ON audit_event (aggregate_id);
