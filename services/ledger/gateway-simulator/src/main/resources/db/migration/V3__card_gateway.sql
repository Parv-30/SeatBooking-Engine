-- Card gateway tables. No column ever holds a card number or CVC: a token keeps the last four
-- digits, the brand and the failure scenario of the test card only.
CREATE TABLE sim_card_token (
  token text PRIMARY KEY, merchant text NOT NULL, last4 char(4) NOT NULL, brand text NOT NULL,
  scenario text, expires_at timestamptz NOT NULL, consumed_by_key text);
CREATE TABLE sim_charge (
  charge_id uuid PRIMARY KEY, object_id text NOT NULL, amount_minor bigint NOT NULL CHECK (amount_minor > 0),
  currency char(3) NOT NULL, status text NOT NULL CHECK (status IN ('AUTHORIZED','DECLINED','CAPTURED','VOIDED')),
  capture_by timestamptz NOT NULL, scenario text, refunded_minor bigint NOT NULL DEFAULT 0
    CHECK (refunded_minor >= 0 AND refunded_minor <= amount_minor));
CREATE TABLE sim_operation (
  key text PRIMARY KEY, scope text NOT NULL, status text NOT NULL, http_status int, response jsonb,
  created_at timestamptz NOT NULL DEFAULT now());
CREATE TABLE sim_tombstone (scope text PRIMARY KEY, created_at timestamptz NOT NULL DEFAULT now());
