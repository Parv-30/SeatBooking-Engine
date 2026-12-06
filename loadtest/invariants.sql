-- Seat ownership invariants (docs/rfcs/0001-seat-ownership-and-concurrency.md, project-rules.md section 3).
--
-- One result row per check: (check_name, violations). Every count must be 0.
-- Read-only: runs as seat_app (search_path = seat) inside a READ ONLY transaction.
-- `tools/reconcile` runs this file and exits non-zero when any count is > 0;
-- it can also be run by hand:  psql -f loadtest/invariants.sql
--
-- Checks (names are stable; tools/reconcile and its tests rely on them):
--   1 dup_show_seat            groups of (show_id, seat_id) with more than one row.
--                              The primary key makes this impossible; the check is
--                              defense in depth against a dropped or disabled constraint.
--   2 rowcount_vs_distinct     count(*) minus count(distinct (show_id, seat_id)).
--   3 ownership_history        seat rows whose seat_hold_history has no RESERVED entry
--                              with the same (show, seat, booking, ownership_version),
--                              or has a RELEASED/EXPIRED entry for that same ownership
--                              (a row that should have been deleted). ownership_version
--                              is never reused, so any such entry is "later".
--   4 confirmed_finite_deadline  CONFIRMED rows whose reserved_until is not 'infinity'
--                              (ConfirmSeats always sets it; stricter than "in the past",
--                              because a finite deadline on a CONFIRMED seat means the
--                              expiry sweeper could one day treat paid seats as expirable).
--   5 history_without_outbox   distinct (show, booking, transition) history entries with
--                              no outbox event of the matching type for that booking
--                              (events lost: the audit trail would have a hole).
--   6 ownership_version_unique count(*) minus count(distinct ownership_version).

WITH
event_types(transition, event_type) AS (
  VALUES ('RESERVED', 'SeatsReserved'), ('CONFIRMED', 'SeatsConfirmed'),
         ('RELEASED', 'SeatsReleased'), ('EXPIRED', 'SeatsExpired')
),
emitted AS (
  SELECT DISTINCT o.aggregate_id AS show_id, o.body ->> 'type' AS event_type,
         o.body -> 'payload' ->> 'bookingId' AS booking_id
    FROM outbox o
),
history_steps AS (
  SELECT DISTINCT h.show_id, h.booking_id, h.transition FROM seat_hold_history h
)
SELECT 'dup_show_seat'::text AS check_name, count(*)::bigint AS violations
  FROM (SELECT 1 FROM seat_booking GROUP BY show_id, seat_id HAVING count(*) > 1) d
UNION ALL
SELECT 'rowcount_vs_distinct',
       (SELECT count(*) FROM seat_booking)
     - (SELECT count(*) FROM (SELECT DISTINCT show_id, seat_id FROM seat_booking) x)
UNION ALL
SELECT 'ownership_history', count(*)
  FROM seat_booking sb
 WHERE NOT EXISTS (SELECT 1 FROM seat_hold_history h
                    WHERE h.show_id = sb.show_id AND h.seat_id = sb.seat_id
                      AND h.booking_id = sb.booking_id AND h.ownership_version = sb.ownership_version
                      AND h.transition = 'RESERVED')
    OR EXISTS (SELECT 1 FROM seat_hold_history h
                WHERE h.show_id = sb.show_id AND h.seat_id = sb.seat_id
                  AND h.booking_id = sb.booking_id AND h.ownership_version = sb.ownership_version
                  AND h.transition IN ('RELEASED', 'EXPIRED'))
UNION ALL
SELECT 'confirmed_finite_deadline', count(*)
  FROM seat_booking
 WHERE status = 'CONFIRMED' AND reserved_until <> 'infinity'
UNION ALL
SELECT 'history_without_outbox', count(*)
  FROM history_steps hs
  LEFT JOIN event_types et ON et.transition = hs.transition
  LEFT JOIN emitted e ON e.show_id = hs.show_id AND e.booking_id = hs.booking_id AND e.event_type = et.event_type
 WHERE e.booking_id IS NULL
UNION ALL
SELECT 'ownership_version_unique',
       (SELECT count(*) FROM seat_booking) - (SELECT count(DISTINCT ownership_version) FROM seat_booking);
