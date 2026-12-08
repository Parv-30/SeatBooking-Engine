-- Merchant API of the payment provider: merchants, their keys, card payments and refunds.

CREATE TABLE merchant (merchant_id text PRIMARY KEY, webhook_url text NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now());
CREATE TABLE merchant_api_key (key_id text PRIMARY KEY, merchant_id text NOT NULL REFERENCES merchant,
  secret_sha256 char(64) NOT NULL, status text NOT NULL CHECK (status IN ('ACTIVE','REVOKED')),
  created_at timestamptz NOT NULL DEFAULT now());
CREATE TABLE provider_payment (
  payment_id uuid PRIMARY KEY, merchant_id text NOT NULL REFERENCES merchant,
  idempotency_key text NOT NULL, request_hash char(64) NOT NULL, reference text NOT NULL,
  amount_minor bigint NOT NULL CHECK (amount_minor > 0), currency char(3) NOT NULL,
  card_token text,
  capture_by timestamptz NOT NULL,
  status text NOT NULL CHECK (status IN ('PROCESSING','CAPTURED','SUCCEEDED','FAILED','VOID_PENDING','VOID_ESCALATED')),
  failure_code text, gateway_charge_id uuid, ledger_transaction_id uuid,
  auth_void_status text CHECK (auth_void_status IN ('PENDING','DONE','ESCALATED')),
  refund_reserved_minor bigint NOT NULL DEFAULT 0, refunded_minor bigint NOT NULL DEFAULT 0,
  metadata jsonb NOT NULL DEFAULT '{}',
  void_mode text NOT NULL DEFAULT 'VOID', authorize_attempt int NOT NULL DEFAULT 1,
  capture_attempt int NOT NULL DEFAULT 1, void_attempt int NOT NULL DEFAULT 1,
  attempts int NOT NULL DEFAULT 0, next_attempt_at timestamptz NOT NULL DEFAULT now(),
  created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now(),
  UNIQUE (merchant_id, idempotency_key), UNIQUE (merchant_id, reference),
  CHECK (refund_reserved_minor >= 0 AND refunded_minor >= 0
         AND refund_reserved_minor + refunded_minor <= amount_minor));
CREATE TABLE provider_refund (
  refund_id uuid PRIMARY KEY, merchant_id text NOT NULL REFERENCES merchant,
  payment_id uuid NOT NULL REFERENCES provider_payment, idempotency_key text NOT NULL,
  request_hash char(64) NOT NULL, reference text NOT NULL,
  amount_minor bigint NOT NULL CHECK (amount_minor > 0),
  status text NOT NULL CHECK (status IN ('PROCESSING','SUCCEEDED','FAILED','ESCALATED')),
  card_refunded boolean NOT NULL DEFAULT false, card_attempt int NOT NULL DEFAULT 1,
  card_attempt_refused boolean NOT NULL DEFAULT false, ledger_transaction_id uuid, failure_code text,
  metadata jsonb NOT NULL DEFAULT '{}', attempts int NOT NULL DEFAULT 0,
  next_attempt_at timestamptz NOT NULL DEFAULT now(), created_at timestamptz NOT NULL DEFAULT now(),
  updated_at timestamptz NOT NULL DEFAULT now(),
  UNIQUE (merchant_id, idempotency_key), UNIQUE (merchant_id, reference));
CREATE TABLE reference_tombstone (merchant_id text NOT NULL, kind text NOT NULL, reference text NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY (merchant_id, kind, reference));
