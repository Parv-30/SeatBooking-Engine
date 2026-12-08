-- The recovery sweep claims unfinished refunds by their due time.
CREATE INDEX provider_refund_due_idx ON provider_refund (next_attempt_at) WHERE status = 'PROCESSING';
