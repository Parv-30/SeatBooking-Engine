-- Task 9: confirm / release / expiry support.
--
-- 1. processed_event is keyed per consumer: two consumers (catalog, booking)
--    each process the same eventId once. The previous key was (event_id) alone,
--    so the second consumer of an event would have been silently skipped.
--    NOTE: not rolling-update compatible with the first build, whose inbox used
--    ON CONFLICT (event_id); nothing is deployed yet, so both are replaced together.
ALTER TABLE processed_event DROP CONSTRAINT processed_event_pkey;
ALTER TABLE processed_event ADD PRIMARY KEY (consumer, event_id);

-- 2. Release replays are told apart from stale ownership by looking up the
--    history row of (booking, seat, ownership_version).
CREATE INDEX seat_hold_history_lookup_idx ON seat_hold_history (booking_id, seat_id, ownership_version);

-- 3. Durable "Redis still has to learn this booking is CONFIRMED" marker, written
--    in the ConfirmSeats transaction and deleted once the persistent owner marker
--    is in Redis. The expiry sweeper retries leftovers, so a Redis failure after
--    the Postgres commit can never leave a confirmed seat looking free for long.
CREATE TABLE redis_repair (
  booking_id text PRIMARY KEY,
  show_id    text NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now()
);
