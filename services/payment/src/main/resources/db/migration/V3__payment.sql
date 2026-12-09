-- Payment schema (RFC 0002 sections 4.1, 5.2, 5.3). V2 is the applied schema-history protection, so this is V3.
CREATE TABLE payment (
  payment_id uuid PRIMARY KEY, booking_id uuid NOT NULL UNIQUE, user_id text NOT NULL,
  card_token text,
  amount_paise bigint NOT NULL CHECK (amount_paise > 0), pay_by timestamptz NOT NULL,
  status text NOT NULL, failure_code text, provider_payment_id uuid, ledger_txn_id uuid, settled_via text,
  refunded_paise bigint NOT NULL DEFAULT 0, refund_reserved_paise bigint NOT NULL DEFAULT 0,
  refund_on_settle boolean NOT NULL DEFAULT false, posted_paise bigint, posted_currency text,
  verify_due_at timestamptz, escalated_at timestamptz, escalation_reason text,
  correlation_id text NOT NULL, trace_id text NOT NULL, retry_count int NOT NULL DEFAULT 0,
  next_retry_at timestamptz DEFAULT now(), lease_owner text, lease_expires_at timestamptz,
  captured_at timestamptz, version bigint NOT NULL DEFAULT 0,
  created_at timestamptz NOT NULL DEFAULT now(),
  CHECK (refunded_paise >= 0 AND refund_reserved_paise >= 0
         AND refunded_paise + refund_reserved_paise <= coalesce(posted_paise, amount_paise)));
CREATE TABLE refund (
  refund_id uuid PRIMARY KEY, payment_id uuid NOT NULL REFERENCES payment, booking_id uuid NOT NULL,
  reference text NOT NULL UNIQUE,
  amount_paise bigint NOT NULL CHECK (amount_paise >= 0), requested_paise bigint,
  reserved_paise bigint NOT NULL DEFAULT 0, fee_paise bigint NOT NULL DEFAULT 0, slab_percent int,
  trigger text NOT NULL, status text NOT NULL, escalation_reason text, provider_refund_id uuid,
  ledger_txn_id uuid, retry_count int NOT NULL DEFAULT 0, answered_attempts int NOT NULL DEFAULT 0,
  next_retry_at timestamptz DEFAULT now(), lease_owner text, lease_expires_at timestamptz,
  escalated_at timestamptz, version bigint NOT NULL DEFAULT 0,
  created_at timestamptz NOT NULL DEFAULT now(), UNIQUE (booking_id));
CREATE TABLE booking_flag (booking_id uuid PRIMARY KEY, reason text NOT NULL,
  payment_id uuid NOT NULL, at timestamptz NOT NULL DEFAULT now());
CREATE TABLE admin_request (admin_id text NOT NULL, idempotency_key text NOT NULL, request_hash char(64) NOT NULL,
  response_status int NOT NULL, response jsonb NOT NULL, PRIMARY KEY (admin_id, idempotency_key));
CREATE TABLE refund_policy (policy_id uuid PRIMARY KEY, version int NOT NULL UNIQUE, slabs jsonb NOT NULL,
  active boolean NOT NULL, created_by text NOT NULL, created_at timestamptz NOT NULL DEFAULT now());
CREATE UNIQUE INDEX one_active_policy ON refund_policy (active) WHERE active;
CREATE TABLE webhook_quarantine (id bigserial PRIMARY KEY, event_id uuid, reason text NOT NULL,
  raw_body text NOT NULL, handled_at timestamptz, at timestamptz NOT NULL DEFAULT now());
INSERT INTO refund_policy VALUES ('00000000-0000-4000-8000-000000000001', 1,
 '[{"minSeconds":172800,"inclusive":false,"percent":90},{"minSeconds":43200,"inclusive":true,"percent":75},{"minSeconds":14400,"inclusive":true,"percent":50}]',
 true, 'system', now());
