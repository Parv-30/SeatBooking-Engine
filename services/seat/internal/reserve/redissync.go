package reserve

import (
	"context"
	"errors"
	"fmt"
	"time"

	"github.com/jackc/pgx/v5"

	"seatflow/libs/platform/logx"
	"seatflow/services/seat/internal/redisgate"
)

// holdRef is the Redis hold behind a reservation (from the reservation table).
type holdRef struct {
	showID, holdID, userID string
}

// reservationHold returns the hold of a booking; ok is false for bookings
// reserved before migration 0003 (no record).
func (s *Service) reservationHold(ctx context.Context, bookingID string) (holdRef, bool, error) {
	var h holdRef
	err := s.d.Pool.QueryRow(ctx, `SELECT show_id, hold_id, user_id FROM reservation WHERE booking_id = $1`, bookingID).Scan(&h.showID, &h.holdID, &h.userID)
	if err != nil {
		if isNoRows(err) {
			return holdRef{}, false, nil
		}
		return holdRef{}, false, err
	}
	return h, true, nil
}

type ownedSeat struct {
	showID, seatID string
	version        int64
	status         string
	until          time.Time
}

// ownedNow reads the booking's current seat rows (reserved_until is zero for CONFIRMED).
func (s *Service) ownedNow(ctx context.Context, bookingID string) ([]ownedSeat, error) {
	rows, err := s.d.Pool.Query(ctx,
		`SELECT show_id, seat_id, ownership_version, status,
		        CASE WHEN isfinite(reserved_until) THEN reserved_until ELSE 'epoch'::timestamptz END
		   FROM seat_booking WHERE booking_id = $1 ORDER BY seat_id`, bookingID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []ownedSeat
	for rows.Next() {
		var o ownedSeat
		if err := rows.Scan(&o.showID, &o.seatID, &o.version, &o.status, &o.until); err != nil {
			return nil, err
		}
		out = append(out, o)
	}
	return out, rows.Err()
}

// dropStaleHold deletes the consumed hold's records (holdrec, uhold) so its
// uhold key does not block the user's next hold until the old reserved_until.
// Release removes only keys that still name this hold, so it cannot touch an
// owner marker written before it. Best effort; a stale or missing hold is fine.
func (s *Service) dropStaleHold(ctx context.Context, h holdRef) {
	gen, ok := s.d.Gen.Current()
	if !ok {
		return
	}
	if _, err := s.d.Gate.Release(ctx, h.showID, h.userID, h.holdID, gen); err != nil {
		logx.FromContext(ctx).Warn("could not release the stale hold in redis (its TTL is the backstop)", "holdId", h.holdID, "error", err.Error())
	}
}

// syncConfirmedRedis makes every CONFIRMED seat of the booking a non-expiring
// owner marker in Redis and drops the consumed hold. It returns an error only
// when Redis (or Postgres) failed; the caller keeps the redis_repair row then.
//
// The marker is written with MarkOwnedIf (only over an absent key, the
// booking's own marker or its own hold's key), so a repair that runs after the
// seat was cancelled and rebooked cannot overwrite the new owner. A verify pass
// then removes markers of seats Postgres no longer gives to this booking.
func (s *Service) syncConfirmedRedis(ctx context.Context, bookingID string) error {
	owned, err := s.ownedNow(ctx, bookingID)
	if err != nil {
		return fmt.Errorf("read owned seats: %w", err)
	}
	var marks []redisgate.OwnerMark
	showID := ""
	for _, o := range owned {
		if o.status == "CONFIRMED" {
			marks = append(marks, redisgate.OwnerMark{SeatID: o.seatID, BookingID: bookingID}) // TTL 0: no expiry
			showID = o.showID
		}
	}
	if len(marks) == 0 {
		return nil // released again meanwhile: nothing to mark
	}
	hold, haveHold, err := s.reservationHold(ctx, bookingID)
	if err != nil {
		return fmt.Errorf("read reservation: %w", err)
	}
	holdID := ""
	if haveHold {
		holdID = hold.holdID
	}
	c, cancel := context.WithTimeout(ctx, s.cfg.OpTimeout)
	_, err = s.d.Gate.MarkOwnedIf(c, showID, holdID, marks)
	cancel()
	if err != nil {
		return fmt.Errorf("mark confirmed seats: %w", err)
	}
	if err := s.verifyMarks(ctx, bookingID, showID, marks); err != nil {
		return err
	}
	if haveHold {
		c, cancel := context.WithTimeout(ctx, s.cfg.OpTimeout)
		s.dropStaleHold(c, hold)
		cancel()
	}
	return nil
}

// verifyMarks removes the markers just written for seats that Postgres no
// longer assigns to this booking at the same version (released while we wrote).
func (s *Service) verifyMarks(ctx context.Context, bookingID, showID string, marks []redisgate.OwnerMark) error {
	after, err := s.ownedNow(ctx, bookingID)
	if err != nil {
		return fmt.Errorf("verify: read owned seats: %w", err)
	}
	still := map[string]bool{}
	for _, o := range after {
		still[o.seatID] = true
	}
	var gone []redisgate.OwnerMark
	for _, m := range marks {
		if !still[m.SeatID] {
			gone = append(gone, redisgate.OwnerMark{SeatID: m.SeatID, BookingID: bookingID})
		}
	}
	if len(gone) == 0 {
		return nil
	}
	c, cancel := context.WithTimeout(ctx, s.cfg.OpTimeout)
	defer cancel()
	if _, err := s.d.Gate.ClearOwnerMarks(c, showID, gone); err != nil {
		return fmt.Errorf("verify: clear stale markers: %w", err)
	}
	return nil
}

// ExtendReservation keeps the Redis owner markers of a payment-unknown
// reservation alive until reserved_until + RESERVE_HARD_CAP, the time the
// sweeper leaves its rows alone. Without it the seat keys would expire at
// reserved_until and Redis would show a Postgres-held seat free. It does
// nothing unless booking_hold_flag.payment_unknown is true and the seats are
// still PENDING_PAYMENT. Idempotent; safe to run on every delivery.
func (s *Service) ExtendReservation(ctx context.Context, bookingID string) error {
	rows, err := s.d.Pool.Query(ctx,
		`SELECT sb.show_id, sb.seat_id,
		        floor(extract(epoch FROM (sb.reserved_until + ($2::bigint * interval '1 millisecond')) - clock_timestamp()) * 1000)::bigint
		   FROM seat_booking sb JOIN booking_hold_flag f ON f.booking_id = sb.booking_id AND f.payment_unknown
		  WHERE sb.booking_id = $1 AND sb.status = 'PENDING_PAYMENT' ORDER BY sb.seat_id`,
		bookingID, s.cfg.HardCap.Milliseconds())
	if err != nil {
		return fmt.Errorf("read payment-unknown reservation: %w", err)
	}
	var marks []redisgate.OwnerMark
	showID := ""
	for rows.Next() {
		var seat string
		var ms int64
		if err := rows.Scan(&showID, &seat, &ms); err != nil {
			rows.Close()
			return err
		}
		if ms > 0 {
			marks = append(marks, redisgate.OwnerMark{SeatID: seat, BookingID: bookingID, TTL: time.Duration(ms) * time.Millisecond})
		}
	}
	rows.Close()
	if err := rows.Err(); err != nil {
		return err
	}
	if len(marks) == 0 {
		return nil
	}
	hold, haveHold, err := s.reservationHold(ctx, bookingID)
	if err != nil {
		return fmt.Errorf("read reservation: %w", err)
	}
	holdID := ""
	if haveHold {
		holdID = hold.holdID
	}
	c, cancel := context.WithTimeout(ctx, s.cfg.OpTimeout)
	defer cancel()
	if _, err := s.d.Gate.MarkOwnedIf(c, showID, holdID, marks); err != nil {
		return fmt.Errorf("extend markers: %w", err)
	}
	return s.verifyMarks(ctx, bookingID, showID, marks)
}

// cleanupReleased is the best-effort Redis cleanup after rows were deleted from
// Postgres (release, expiry): remove the owner markers of the deleted seats
// (compare by marker, never another owner's key) and, when the booking has no
// seats left, the consumed hold (its seat keys that still name it, holdrec and
// uhold) so the user's next hold is not blocked until reserved_until. Failures
// are logged only: the TTL cleans up anyway.
func (s *Service) cleanupReleased(ctx context.Context, showID, bookingID string, seats []Seat, allGone bool) {
	log := logx.FromContext(ctx)
	c, cancel := context.WithTimeout(context.WithoutCancel(ctx), s.cfg.OpTimeout+s.cfg.TxTimeout)
	defer cancel()
	marks := make([]redisgate.OwnerMark, len(seats))
	for i, st := range seats {
		marks[i] = redisgate.OwnerMark{SeatID: st.SeatID, BookingID: bookingID}
	}
	oc, ocancel := context.WithTimeout(c, s.cfg.OpTimeout)
	_, err := s.d.Gate.ClearOwnerMarks(oc, showID, marks)
	ocancel()
	if err != nil {
		log.Warn("could not clear owner markers after release (TTL is the backstop)", "bookingId", bookingID, "error", err.Error())
	}
	if !allGone {
		return
	}
	hold, ok, err := s.reservationHold(c, bookingID)
	if err != nil {
		log.Warn("could not read reservation to drop its hold", "bookingId", bookingID, "error", err.Error())
		return
	}
	if ok {
		oc, ocancel := context.WithTimeout(c, s.cfg.OpTimeout)
		s.dropStaleHold(oc, hold)
		ocancel()
	}
}

func isNoRows(err error) bool { return errors.Is(err, pgx.ErrNoRows) }
