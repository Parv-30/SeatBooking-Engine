-- Provider postings: merchant reference and metadata, and the atomic cumulative refund cap
-- (RFC 0002 section 9.4). The new columns are written only by TransactionPoster through
-- JdbcTemplate and are deliberately not mapped on the JPA Transaction entity, so an entity save
-- can never overwrite refunded_minor.
ALTER TABLE transactions
  ADD COLUMN reference varchar(255), ADD COLUMN metadata jsonb, ADD COLUMN charged_minor bigint,
  ADD COLUMN refund_of_transaction_id uuid REFERENCES transactions(id),
  ADD COLUMN refunded_minor bigint NOT NULL DEFAULT 0;
ALTER TABLE transactions ADD CONSTRAINT ck_refunded_within_charge
  CHECK (refunded_minor >= 0 AND refunded_minor <= coalesce(charged_minor, 0));
CREATE INDEX idx_transactions_reference ON transactions(reference);

-- external-clearing-INR is the outside world (clearing prefix, may go negative); the revenue
-- account is funds-checked.
INSERT INTO accounts (id, account_ref, display_name, currency, balance_minor, status) VALUES
  (gen_random_uuid(), 'external-clearing-INR', 'External Clearing (INR)', 'INR', 0, 'ACTIVE'),
  (gen_random_uuid(), 'merchant-seatflow-revenue-INR', 'SeatFlow revenue (INR)', 'INR', 0, 'ACTIVE')
ON CONFLICT (account_ref) DO NOTHING;
