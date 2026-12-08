-- The card recovery sweep looks for unfinished payments that are due, every second.
CREATE INDEX provider_payment_due_idx ON provider_payment (next_attempt_at)
  WHERE status IN ('PROCESSING', 'CAPTURED');
