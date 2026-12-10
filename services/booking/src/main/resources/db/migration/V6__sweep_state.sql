-- Claims and back-off of the booking sweeps (RFC 0002 section 6.7): who may look at a booking again, and when.
-- Kept outside the booking row, so a claim never moves booking.version or updated_at (which time the booking itself).
-- Forward-only and backward-compatible: the previous app version does not know the table.
CREATE TABLE sweep_state (
  booking_id uuid NOT NULL REFERENCES booking,
  sweep      text NOT NULL CHECK (sweep IN ('FLAG_LEAD','UNKNOWN_DEADLINE','UNPAID_EXPIRY','RESERVE_DEADLINE',
                                            'MISSING_EVENT')),
  failures   int NOT NULL DEFAULT 0 CHECK (failures >= 0),
  next_at    timestamptz NOT NULL,
  PRIMARY KEY (booking_id, sweep)
);
