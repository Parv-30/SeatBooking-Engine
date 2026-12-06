CREATE TABLE redis_generation (
  id          boolean PRIMARY KEY DEFAULT true CHECK (id),   -- single row
  generation  bigint  NOT NULL,
  run_id      text    NOT NULL,
  updated_at  timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE show_state (
  show_id       text PRIMARY KEY,
  show_version  bigint NOT NULL,
  status        text   NOT NULL CHECK (status IN ('OPEN','CLOSED','CANCELLED')),
  hot           boolean NOT NULL DEFAULT false,
  feed_version  bigint NOT NULL DEFAULT 0,
  updated_at    timestamptz NOT NULL DEFAULT now()
);
CREATE SEQUENCE ownership_seq;   -- source of ownership_version: unique, never reused
CREATE TABLE show_layout (
  show_id        text PRIMARY KEY REFERENCES show_state(show_id),
  layout_version bigint NOT NULL,
  seat_ids       text[] NOT NULL
);
CREATE TABLE seat_booking (
  show_id           text   NOT NULL,
  seat_id           text   NOT NULL,
  booking_id        text   NOT NULL,
  ownership_version bigint NOT NULL,
  status            text   NOT NULL CHECK (status IN ('PENDING_PAYMENT','CONFIRMED')),
  reserved_until    timestamptz NOT NULL,
  PRIMARY KEY (show_id, seat_id)
);
CREATE INDEX seat_booking_booking_idx ON seat_booking (booking_id);
CREATE INDEX seat_booking_expiry_idx  ON seat_booking (reserved_until) WHERE status = 'PENDING_PAYMENT';
CREATE TABLE seat_hold_history (
  id                bigserial PRIMARY KEY,
  show_id           text NOT NULL,
  seat_id           text NOT NULL,
  booking_id        text NOT NULL,
  ownership_version bigint NOT NULL,
  transition        text NOT NULL,   -- RESERVED, CONFIRMED, RELEASED, EXPIRED
  reason            text,
  at                timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE booking_hold_flag (        -- fed by booking.events (PAYMENT_UNKNOWN); sweeper skips these
  booking_id  text PRIMARY KEY,
  payment_unknown boolean NOT NULL,
  updated_at  timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE processed_event (
  event_id uuid PRIMARY KEY,
  consumer text NOT NULL,
  at       timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE outbox (
  id            bigserial PRIMARY KEY,
  event_id      uuid NOT NULL UNIQUE,
  topic         text NOT NULL,
  key           text NOT NULL,
  aggregate_id  text NOT NULL,
  aggregate_seq bigint NOT NULL,
  body          jsonb NOT NULL,
  created_at    timestamptz NOT NULL DEFAULT now(),
  published_at  timestamptz
);
CREATE INDEX outbox_unpublished_idx ON outbox (id) WHERE published_at IS NULL;
