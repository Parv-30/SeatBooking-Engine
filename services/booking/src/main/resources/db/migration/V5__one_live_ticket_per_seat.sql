-- Defence in depth beside Seat's primary key on (show_id, seat_id): at most one live ticket per seat of a show,
-- whatever code issues it. A VOID ticket (cancellation) does not count, so a freed seat can be sold again.
-- Forward-only and backward-compatible: the previous app version issues no tickets.
CREATE UNIQUE INDEX ticket_one_live_per_seat ON ticket (show_id, seat_id) WHERE status = 'UNUSED';
