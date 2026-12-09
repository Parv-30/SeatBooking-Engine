-- Booking schema (RFC 0002 sections 4.1, 5.1, 6.7). V1 is the messaging tables and V2 the applied schema-history
-- protection (never edited), so this is V3. All amounts are bigint paise, all times timestamptz.
-- booking_app gets DML only on these tables through the default privileges of the Compose init script; it has no DDL.
-- No card number, expiry or CVV exists here: card_token is the opaque token of the gateway simulator.
CREATE TABLE booking (
  booking_id uuid PRIMARY KEY, user_id text NOT NULL, contact_name text, contact_email text,
  show_id text NOT NULL, show_version bigint NOT NULL, show_starts_at timestamptz NOT NULL, venue_tz text NOT NULL,
  amount_paise bigint NOT NULL CHECK (amount_paise > 0), currency char(3) NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
  hold_id text NOT NULL, fencing_generation bigint NOT NULL CHECK (fencing_generation >= 0),
  fencing_counter bigint NOT NULL CHECK (fencing_counter >= 0),
  status text NOT NULL CHECK (status IN ('PENDING','RESERVING_SEATS','AWAITING_PAYMENT','PAYMENT_UNKNOWN',
    'CONFIRMING_SEATS','CONFIRMED','FAILED_SEATS_UNAVAILABLE','FAILED_PAYMENT','COMPENSATING','REFUND_PENDING',
    'REFUNDED','CANCELLATION_PENDING','CANCELLED','EXPIRED')),
  status_reason text, reserve_deadline timestamptz NOT NULL,
  reserved_until timestamptz, pay_by timestamptz, card_token text,
  payment_requested_at timestamptz, seat_flagged_at timestamptz, payment_id uuid, payment_settled_at timestamptz,
  refund_status text CHECK (refund_status IN ('REQUESTED','PENDING','UNKNOWN','SETTLED','FAILED_ESCALATED')),
  -- the full slab policy as it was when the booking was made, not only its version (project-rules.md section 4)
  refund_policy_snapshot jsonb NOT NULL CHECK (jsonb_typeof(refund_policy_snapshot) = 'array'
                                               AND jsonb_array_length(refund_policy_snapshot) > 0),
  cancellation jsonb,
  idempotency_key text NOT NULL, request_hash char(64) NOT NULL, correlation_id text NOT NULL, trace_id text NOT NULL,
  version bigint NOT NULL DEFAULT 0, created_at timestamptz NOT NULL DEFAULT now(),
  updated_at timestamptz NOT NULL DEFAULT now(), UNIQUE (user_id, idempotency_key),
  -- backstops for invariant 2 and the cancel flow, whatever code writes the row: no seat confirmation without a
  -- recorded settlement, no cancellation without its decision data
  CONSTRAINT booking_confirm_needs_settlement
    CHECK (status NOT IN ('CONFIRMING_SEATS','CONFIRMED') OR payment_settled_at IS NOT NULL),
  CONSTRAINT booking_cancel_needs_decision
    CHECK (status NOT IN ('CANCELLATION_PENDING','CANCELLED') OR cancellation IS NOT NULL));
CREATE INDEX booking_status_idx ON booking (status, updated_at);
-- Sweepers (RFC 0002 6.7): each looks at one status group ordered by its own deadline.
CREATE INDEX booking_reserve_deadline ON booking (reserve_deadline) WHERE status IN ('PENDING','RESERVING_SEATS');
CREATE INDEX booking_reserved_until ON booking (reserved_until)
  WHERE status IN ('AWAITING_PAYMENT','PAYMENT_UNKNOWN','CONFIRMING_SEATS');
CREATE INDEX booking_pay_by ON booking (pay_by) WHERE status = 'AWAITING_PAYMENT';
CREATE INDEX booking_unknown_since ON booking (seat_flagged_at) WHERE status = 'PAYMENT_UNKNOWN';
CREATE INDEX booking_user_idx ON booking (user_id, created_at DESC);
CREATE INDEX booking_show_idx ON booking (show_id);
CREATE TABLE booking_seat (booking_id uuid NOT NULL REFERENCES booking, seat_id text NOT NULL,
  price_paise bigint NOT NULL CHECK (price_paise >= 0), tier text NOT NULL,
  ownership_version bigint CHECK (ownership_version >= 0), PRIMARY KEY (booking_id, seat_id));
CREATE TABLE saga_state (booking_id uuid PRIMARY KEY REFERENCES booking,
  saga text NOT NULL CHECK (saga IN ('CHECKOUT','CANCEL','COMPENSATE')),
  step text NOT NULL CHECK (step IN ('RESERVE_SEATS','START_PAYMENT','CONFIRM_SEATS','RELEASE_SEATS')),
  last_ok_step text CHECK (last_ok_step IN ('RESERVE_SEATS','START_PAYMENT','CONFIRM_SEATS','RELEASE_SEATS')),
  status text NOT NULL CHECK (status IN ('ACTIVE','DONE','STUCK')), release_reason text,
  retry_count int NOT NULL DEFAULT 0 CHECK (retry_count >= 0),
  next_retry_at timestamptz DEFAULT now(), last_error_code text, compensation_status text,
  lease_owner text, lease_expires_at timestamptz, deadline_at timestamptz, version bigint NOT NULL DEFAULT 0,
  CHECK ((lease_owner IS NULL) = (lease_expires_at IS NULL)));
CREATE INDEX saga_due ON saga_state (next_retry_at) WHERE status = 'ACTIVE';
CREATE INDEX saga_lease ON saga_state (lease_expires_at) WHERE lease_expires_at IS NOT NULL;
CREATE INDEX saga_deadline ON saga_state (deadline_at) WHERE status = 'ACTIVE' AND deadline_at IS NOT NULL;
CREATE INDEX saga_stuck ON saga_state (booking_id) WHERE status = 'STUCK';
CREATE TABLE ticket (ticket_id uuid PRIMARY KEY, booking_id uuid NOT NULL REFERENCES booking, show_id text NOT NULL,
  seat_id text NOT NULL, status text NOT NULL CHECK (status IN ('UNUSED','VOID')), UNIQUE (booking_id, seat_id));
COMMENT ON COLUMN booking.card_token IS 'opaque gateway token (never a card number); nulled once Payment accepts or the booking ends';
COMMENT ON COLUMN booking.contact_email IS 'PII: ticket mail only, never in events or logs';
