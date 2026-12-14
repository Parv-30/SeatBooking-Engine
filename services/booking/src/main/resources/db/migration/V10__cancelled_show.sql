-- Shows Catalog cancelled. The deadline sweep moves each of their live bookings down an existing path, so it survives a
-- crash and catches a booking that only later reaches a state it can leave. Forward-only and backward-compatible.
CREATE TABLE cancelled_show (
  show_id      text PRIMARY KEY,
  event_id     uuid NOT NULL,
  cancelled_at timestamptz NOT NULL DEFAULT now()
);
ALTER TABLE sweep_state DROP CONSTRAINT sweep_state_sweep_check;
ALTER TABLE sweep_state ADD CONSTRAINT sweep_state_sweep_check CHECK (sweep IN ('FLAG_LEAD','UNKNOWN_DEADLINE',
  'UNPAID_EXPIRY','RESERVE_DEADLINE','MISSING_EVENT','REFUND_OBLIGATION','SHOW_CANCELLED'));
