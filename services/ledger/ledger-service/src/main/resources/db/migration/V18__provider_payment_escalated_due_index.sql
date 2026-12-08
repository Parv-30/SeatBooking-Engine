-- An escalated left-over authorization is still retried by the recovery sweep, slowly.
DROP INDEX provider_payment_due_idx;
CREATE INDEX provider_payment_due_idx ON provider_payment (next_attempt_at)
  WHERE status IN ('PROCESSING', 'CAPTURED', 'VOID_PENDING')
     OR (status = 'FAILED' AND auth_void_status IN ('PENDING', 'ESCALATED'));
