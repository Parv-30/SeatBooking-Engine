-- Durable "Redis still has to forget this booking" queue. Written in the SAME
-- transaction that deletes seat_booking rows (release, cancel, expiry); deleted
-- once the compare-by-marker Redis clear and the stale-hold drop succeeded; the
-- sweeper retries leftovers with backoff. Needed because a CONFIRMED seat's
-- Redis owner marker never expires: a failed clear after a CANCELLED release
-- would otherwise block the seat in Redis forever.
CREATE TABLE redis_cleanup (
  id              bigserial PRIMARY KEY,
  booking_id      text NOT NULL,
  show_id         text NOT NULL,
  seats           jsonb NOT NULL,          -- {"<seatId>": "booking:<bookingId>"}: seat -> owner marker to clear (compare-by-marker)
  hold_id         text NOT NULL DEFAULT '', -- stale hold to drop ('' = unknown)
  user_id         text NOT NULL DEFAULT '',
  created_at      timestamptz NOT NULL DEFAULT now(),
  attempts        int NOT NULL DEFAULT 0,
  next_attempt_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX redis_cleanup_due_idx ON redis_cleanup (next_attempt_at, id);
CREATE INDEX redis_cleanup_booking_idx ON redis_cleanup (booking_id);
