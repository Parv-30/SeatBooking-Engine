-- H4: fingerprint of the original POST /transfers/cross-currency body, so a retry that reuses an
-- Idempotency key with a DIFFERENT body is rejected (409) instead of silently replaying the old
-- result. Nullable: rows created before this migration have no hash and are replayed as before.
ALTER TABLE pending_fx_transfers ADD COLUMN request_hash VARCHAR(64);

-- M12: the reason a transfer ended FAILED / COMPENSATED(ING) is persisted, so an idempotent
-- replay returns the same errorMessage the original caller saw instead of null.
ALTER TABLE pending_fx_transfers ADD COLUMN error_message VARCHAR(1000);

-- The recovery sweep filters on (status, updated_at); the V3 index covers status only.
CREATE INDEX idx_pending_fx_transfers_status_updated_at
    ON pending_fx_transfers(status, updated_at);
