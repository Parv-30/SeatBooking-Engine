-- C6 / M22: optimistic-lock column so concurrent confirm / sweep / reversal writes on the same
-- withdrawal row can never silently overwrite each other (every state transition additionally
-- takes a PESSIMISTIC_WRITE row lock).
ALTER TABLE external_withdrawals ADD COLUMN version BIGINT NOT NULL DEFAULT 0;

-- H13: remember which clearing account the original WITHDRAWAL_EXTERNAL credited, so the
-- compensating reversal debits exactly that account instead of re-deriving it.
ALTER TABLE external_withdrawals ADD COLUMN clearing_account_ref VARCHAR(128);
UPDATE external_withdrawals
   SET clearing_account_ref = 'external-clearing-' || currency
 WHERE clearing_account_ref IS NULL;

-- C6: the sweep retries FAILED / TIMED_OUT rows whose reversal has not been posted yet.
CREATE INDEX idx_external_withdrawals_pending_reversal
    ON external_withdrawals (status)
    WHERE reversal_transaction_id IS NULL AND status IN ('FAILED', 'TIMED_OUT');
