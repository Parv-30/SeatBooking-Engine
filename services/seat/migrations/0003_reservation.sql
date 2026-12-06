-- Immutable record of who made a reservation. seat_booking stays "current
-- ownership only" (rows vanish on release), so the identity of the original
-- ReserveSeats call (hold, user, show version) lives here, written in the same
-- transaction as the seat rows. Replays of the same bookingId are validated
-- against it. Bookings reserved before this migration have no row here and are
-- replayed without the check.
CREATE TABLE reservation (
  booking_id   text PRIMARY KEY,
  show_id      text   NOT NULL,
  hold_id      text   NOT NULL,
  user_id      text   NOT NULL,
  show_version bigint NOT NULL,
  seat_ids     text[] NOT NULL,
  created_at   timestamptz NOT NULL DEFAULT now()
);
