package reserve

import (
	"context"
	"encoding/json"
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
func (s *Service) dropStaleHold(ctx context.Context, h holdRef) error {
	gen, ok := s.d.Gen.Current()
	if !ok {
		// Not "nothing to do": the old hold's keys are only dead once the
		// generation is verified again. An error keeps the redis_cleanup /
		// redis_repair row, so the drop is retried after recovery instead of
		// stranding a HELD key.
		return ErrNotReady
	}
	if _, err := s.d.Gate.Release(ctx, h.showID, h.userID, h.holdID, gen); err != nil {
		logx.FromContext(ctx).Warn("could not release the stale hold in redis", "holdId", h.holdID, "error", err.Error())
		return err
	}
	return nil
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
		// Released again meanwhile: nothing to mark. But a marker written by an
		// earlier attempt that raced the release (and whose own verify pass then
		// failed too) may still sit in Redis: clear every marker of this booking
		// for seats it no longer owns, compare-by-marker so a new owner is safe.
		return s.clearDisownedMarkers(ctx, bookingID, owned)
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
		err := s.dropStaleHold(c, hold)
		cancel()
		if err != nil {
			return fmt.Errorf("drop stale hold: %w", err) // keeps the redis_repair row for a retry
		}
	}
	return nil
}

// clearDisownedMarkers clears, compare-by-marker, the Redis owner markers of
// every seat that seat_hold_history shows this booking ever owned and that it
// does not own now (owned lists what it still owns). Errors are returned so the
// caller keeps its redis_repair row.
func (s *Service) clearDisownedMarkers(ctx context.Context, bookingID string, owned []ownedSeat) error {
	still := map[string]bool{}
	for _, o := range owned {
		still[o.showID+"|"+o.seatID] = true
	}
	rows, err := s.d.Pool.Query(ctx,
		`SELECT DISTINCT show_id, seat_id FROM seat_hold_history WHERE booking_id = $1 ORDER BY show_id, seat_id`, bookingID)
	if err != nil {
		return fmt.Errorf("read seat history: %w", err)
	}
	byShow := map[string][]redisgate.OwnerMark{}
	for rows.Next() {
		var show, seat string
		if err := rows.Scan(&show, &seat); err != nil {
			rows.Close()
			return err
		}
		if !still[show+"|"+seat] {
			byShow[show] = append(byShow[show], redisgate.OwnerMark{SeatID: seat, BookingID: bookingID})
		}
	}
	rows.Close()
	if err := rows.Err(); err != nil {
		return err
	}
	for show, marks := range byShow {
		c, cancel := context.WithTimeout(ctx, s.cfg.OpTimeout)
		_, err := s.d.Gate.ClearOwnerMarks(c, show, marks)
		cancel()
		if err != nil {
			return fmt.Errorf("clear disowned markers: %w", err)
		}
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

// cleanupJob is one pending Redis cleanup (a redis_cleanup row).
type cleanupJob struct {
	id                int64 // 0 = not persisted (replay heal)
	showID, bookingID string
	seatIDs           []string
	holdID, userID    string
	attempts          int
}

// cleanupGrace is how long a fresh redis_cleanup row is invisible to the
// sweeper, so the inline cleanup right after the commit normally wins and the
// sweeper never races it.
const cleanupGrace = 30 * time.Second

// queueCleanup records, in the transaction that deleted the rows, that Redis
// must forget these seats (owner markers, compare-by-marker) and the consumed
// hold. Returns the job so the caller can run it after the commit.
func (s *Service) queueCleanup(ctx context.Context, tx pgx.Tx, showID, bookingID string, seats []Seat) (cleanupJob, error) {
	job := cleanupJob{showID: showID, bookingID: bookingID}
	marks := map[string]string{}
	for _, st := range seats {
		job.seatIDs = append(job.seatIDs, st.SeatID)
		marks[st.SeatID] = redisgate.OwnerMarkPrefix + bookingID
	}
	err := tx.QueryRow(ctx, `SELECT hold_id, user_id FROM reservation WHERE booking_id = $1`, bookingID).Scan(&job.holdID, &job.userID)
	if err != nil && !isNoRows(err) {
		return job, err
	}
	raw, _ := json.Marshal(marks)
	err = tx.QueryRow(ctx,
		`INSERT INTO redis_cleanup (booking_id, show_id, seats, hold_id, user_id, next_attempt_at)
		 VALUES ($1,$2,$3,$4,$5, now() + ($6::bigint * interval '1 millisecond')) RETURNING id`,
		bookingID, showID, raw, job.holdID, job.userID, cleanupGrace.Milliseconds()).Scan(&job.id)
	return job, err
}

// runCleanup performs the Redis side of a job: clear the owner markers that
// still carry this booking's marker (never a newer owner's key) and drop the
// consumed hold (only keys naming that holdId). Idempotent.
func (s *Service) runCleanup(ctx context.Context, j cleanupJob) error {
	c, cancel := context.WithTimeout(ctx, s.cfg.OpTimeout)
	marks := make([]redisgate.OwnerMark, len(j.seatIDs))
	for i, id := range j.seatIDs {
		marks[i] = redisgate.OwnerMark{SeatID: id, BookingID: j.bookingID}
	}
	_, err := s.d.Gate.ClearOwnerMarks(c, j.showID, marks)
	cancel()
	if err != nil {
		return fmt.Errorf("clear owner markers: %w", err)
	}
	if j.holdID != "" {
		c, cancel := context.WithTimeout(ctx, s.cfg.OpTimeout)
		defer cancel()
		if err := s.dropStaleHold(c, holdRef{showID: j.showID, holdID: j.holdID, userID: j.userID}); err != nil {
			return fmt.Errorf("drop stale hold: %w", err)
		}
	}
	return nil
}

// cleanupAfterCommit runs a queued job right after the commit and deletes its
// row on success. A failure leaves the row for the sweeper (RetryCleanups).
func (s *Service) cleanupAfterCommit(ctx context.Context, j cleanupJob) {
	c, cancel := context.WithTimeout(context.WithoutCancel(ctx), 2*s.cfg.OpTimeout+s.cfg.TxTimeout)
	defer cancel()
	if err := s.runCleanup(c, j); err != nil {
		logx.FromContext(ctx).Warn("redis cleanup after release failed; the sweeper retries it", "bookingId", j.bookingID, "error", err.Error())
		return
	}
	if j.id != 0 {
		if _, err := s.d.Pool.Exec(c, `DELETE FROM redis_cleanup WHERE id = $1`, j.id); err != nil {
			logx.FromContext(ctx).Warn("could not delete redis_cleanup row", "id", j.id, "error", err.Error())
		}
	}
}

func isNoRows(err error) bool { return errors.Is(err, pgx.ErrNoRows) }
