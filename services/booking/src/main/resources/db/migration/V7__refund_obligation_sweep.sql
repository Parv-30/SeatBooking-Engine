-- The refund obligation sweep (RFC 0002 section 6.7) claims bookings like the other sweeps. Forward-only and
-- backward-compatible: the previous app version writes only the kinds it already knew, all still allowed.
ALTER TABLE sweep_state DROP CONSTRAINT sweep_state_sweep_check;
ALTER TABLE sweep_state ADD CONSTRAINT sweep_state_sweep_check CHECK (sweep IN ('FLAG_LEAD','UNKNOWN_DEADLINE',
  'UNPAID_EXPIRY','RESERVE_DEADLINE','MISSING_EVENT','REFUND_OBLIGATION'));
-- Settled cancellations pile up for ever; only the bookings still owed a refund are in this index.
CREATE INDEX booking_refund_owed ON booking (updated_at)
  WHERE status IN ('COMPENSATING','REFUND_PENDING')
     OR (status IN ('CANCELLATION_PENDING','CANCELLED') AND refund_status IS DISTINCT FROM 'SETTLED');
