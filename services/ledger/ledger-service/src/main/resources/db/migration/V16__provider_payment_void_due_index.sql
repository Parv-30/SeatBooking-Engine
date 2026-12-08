-- The recovery sweep now also takes up owed voids: VOID_PENDING payments, and failed ones whose
-- card authorization is still held.
DROP INDEX provider_payment_due_idx;
CREATE INDEX provider_payment_due_idx ON provider_payment (next_attempt_at)
  WHERE status IN ('PROCESSING', 'CAPTURED', 'VOID_PENDING')
     OR (status = 'FAILED' AND auth_void_status = 'PENDING');
