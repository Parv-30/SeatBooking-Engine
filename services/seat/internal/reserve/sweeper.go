package reserve

import (
	"context"
	"encoding/json"
	"fmt"
	"math/rand/v2"
	"sort"
	"time"

	"seatflow/libs/platform/envx"
	"seatflow/libs/platform/logx"
	"seatflow/services/seat/internal/feed"
)

// SweeperConfig tunes the Sweeper.
type SweeperConfig struct {
	Interval time.Duration // SWEEP_INTERVAL; default 5s
	Batch    int           // rows per pass; default 200
}

// Sweeper runs the background jobs of the Seat Service that clean up after
// reservations: expiry of unpaid PENDING_PAYMENT rows (Sweep) and redoing the
// Redis step of confirmed bookings whose first attempt failed (RepairRedis).
// Any number of replicas may run it concurrently.
type Sweeper struct {
	svc *Service
	cfg SweeperConfig
}

// NewSweeper builds a Sweeper on top of a Service (it shares its pool, gate,
// outbox and generation).
func NewSweeper(svc *Service, cfg SweeperConfig) *Sweeper {
	if cfg.Interval <= 0 {
		cfg.Interval = 5 * time.Second
	}
	if cfg.Batch <= 0 {
		cfg.Batch = 200
	}
	return &Sweeper{svc: svc, cfg: cfg}
}

// RepairRedis redoes the post-confirm Redis step for bookings that still have a
// redis_repair row (written in the ConfirmSeats transaction; deleted once the
// persistent owner markers are in Redis). It returns how many were repaired.
// Concurrent runs are harmless: the step is idempotent.
func (w *Sweeper) RepairRedis(ctx context.Context) (int, error) {
	rows, err := w.svc.d.Pool.Query(ctx, `SELECT booking_id FROM redis_repair ORDER BY created_at LIMIT $1`, w.cfg.Batch)
	if err != nil {
		return 0, fmt.Errorf("sweeper: read redis_repair: %w", err)
	}
	var ids []string
	for rows.Next() {
		var id string
		if err := rows.Scan(&id); err != nil {
			rows.Close()
			return 0, err
		}
		ids = append(ids, id)
	}
	rows.Close()
	if err := rows.Err(); err != nil {
		return 0, err
	}
	repaired := 0
	for _, id := range ids {
		if ctx.Err() != nil {
			break
		}
		c, cancel := context.WithTimeout(ctx, w.svc.cfg.OpTimeout+w.svc.cfg.TxTimeout)
		err := w.svc.syncConfirmedRedis(c, id)
		if err == nil {
			_, err = w.svc.d.Pool.Exec(c, `DELETE FROM redis_repair WHERE booking_id = $1`, id)
		}
		cancel()
		if err != nil {
			logx.FromContext(ctx).Warn("redis repair for confirmed booking failed; will retry", "bookingId", id, "error", err.Error())
			continue
		}
		repaired++
	}
	return repaired, nil
}

// SweepResult counts what one Sweep pass released.
type SweepResult struct {
	Bookings int
	Seats    int
}

// Sweep releases PENDING_PAYMENT rows that are past reserved_until. It never
// touches CONFIRMED rows, and it leaves the rows of a booking with
// booking_hold_flag.payment_unknown = true alone until reserved_until + the
// hard cap has passed (reconciliation may still settle the payment).
//
// One pass looks at up to Batch expired rows, then expires each booking in its
// own short transaction: its rows are locked FOR UPDATE SKIP LOCKED (a row a
// confirm/release holds, or another sweeper replica is working on, is simply
// skipped), deleted by the conditional (show, seat, booking, ownership_version)
// delete, with EXPIRED history and a SeatsExpired outbox event in the same
// transaction. A booking is expired only by one replica at a time (advisory
// lock) and only when that transaction holds all of its rows, so a booking never
// produces two partial SeatsExpired events. Only then Redis is cleaned (best effort). One transaction per
// booking keeps the per-show aggregate_seq lock (taken by the outbox write)
// held for one commit round trip, not for a whole batch, and keeps every
// transaction single-show so concurrent sweepers cannot deadlock on it.
// Candidate selection excludes held-back rows in SQL, so they can never fill the
// batch and starve genuinely expired reservations.
func (w *Sweeper) Sweep(ctx context.Context) (SweepResult, error) {
	var res SweepResult
	rows, err := w.svc.d.Pool.Query(ctx,
		`SELECT DISTINCT booking_id FROM (
		   SELECT sb.booking_id FROM seat_booking sb LEFT JOIN booking_hold_flag f ON f.booking_id = sb.booking_id
		    WHERE sb.status = 'PENDING_PAYMENT' AND sb.reserved_until <= statement_timestamp()
		      AND `+heldBackSQL+`
		    ORDER BY sb.reserved_until LIMIT $2) c`,
		w.svc.cfg.HardCap.Milliseconds(), w.cfg.Batch)
	if err != nil {
		return res, fmt.Errorf("sweeper: select expired: %w", err)
	}
	var ids []string
	for rows.Next() {
		var id string
		if err := rows.Scan(&id); err != nil {
			rows.Close()
			return res, err
		}
		ids = append(ids, id)
	}
	rows.Close()
	if err := rows.Err(); err != nil {
		return res, err
	}
	var firstErr error
	for _, id := range ids {
		if ctx.Err() != nil {
			break
		}
		n, err := w.expireBooking(ctx, id)
		if err != nil {
			logx.FromContext(ctx).Warn("expiring a reservation failed; retrying next pass", "bookingId", id, "error", err.Error())
			if firstErr == nil {
				firstErr = err
			}
			continue
		}
		if n > 0 {
			res.Bookings++
			res.Seats += n
		}
	}
	return res, firstErr
}

// heldBackSQL is the predicate "this row may be released now": either the
// booking is not payment-unknown, or reserved_until + hard cap ($1 ms) passed.
const heldBackSQL = `(f.payment_unknown IS NOT TRUE OR sb.reserved_until + ($1::bigint * interval '1 millisecond') <= statement_timestamp())`

func (w *Sweeper) expireBooking(ctx context.Context, bookingID string) (int, error) {
	s := w.svc
	tctx, cancel := context.WithTimeout(ctx, s.cfg.TxTimeout)
	defer cancel()
	tx, err := s.d.Pool.Begin(tctx)
	if err != nil {
		return 0, err
	}
	defer func() { _ = tx.Rollback(context.WithoutCancel(ctx)) }()

	// One sweeper per booking at a time (advisory lock, class 0x5EA7): two
	// replicas never each take a subset of the same booking's seats.
	var got bool
	if err := tx.QueryRow(tctx, `SELECT pg_try_advisory_xact_lock(24231, hashtext($1))`, bookingID).Scan(&got); err != nil {
		return 0, err
	}
	if !got {
		return 0, nil // another replica is expiring this booking
	}
	rows, err := tx.Query(tctx,
		`SELECT sb.show_id, sb.seat_id, sb.ownership_version, sb.reserved_until
		   FROM seat_booking sb LEFT JOIN booking_hold_flag f ON f.booking_id = sb.booking_id
		  WHERE sb.booking_id = $2 AND sb.status = 'PENDING_PAYMENT' AND sb.reserved_until <= statement_timestamp()
		    AND `+heldBackSQL+`
		  ORDER BY sb.seat_id FOR UPDATE OF sb SKIP LOCKED`, s.cfg.HardCap.Milliseconds(), bookingID)
	if err != nil {
		return 0, err
	}
	var (
		showID string
		seats  []Seat
		ids    []string
		vers   []int64
		until  time.Time
	)
	for rows.Next() {
		var seat string
		var ver int64
		var u time.Time
		if err := rows.Scan(&showID, &seat, &ver, &u); err != nil {
			rows.Close()
			return 0, err
		}
		seats = append(seats, Seat{SeatID: seat, OwnershipVersion: ver})
		ids = append(ids, seat)
		vers = append(vers, ver)
		if u.After(until) {
			until = u
		}
	}
	rows.Close()
	if err := rows.Err(); err != nil {
		return 0, err
	}
	if len(seats) == 0 {
		return 0, nil // already handled by another replica, confirmed, or locked: skipped
	}
	// Booking-level atomicity: expire a booking only when this transaction holds
	// ALL its rows. A row locked by a confirm/release in flight (SKIP LOCKED hid
	// it) means someone else is deciding the booking: leave it for the next pass
	// instead of expiring a subset of its seats and emitting a partial event.
	var total int
	if err := tx.QueryRow(tctx, `SELECT count(*) FROM seat_booking WHERE booking_id = $1`, bookingID).Scan(&total); err != nil {
		return 0, err
	}
	if total != len(seats) {
		return 0, nil
	}
	tag, err := tx.Exec(tctx,
		`DELETE FROM seat_booking sb USING unnest($3::text[], $4::bigint[]) AS u(seat, ver)
		  WHERE sb.show_id = $1 AND sb.seat_id = u.seat AND sb.booking_id = $2 AND sb.ownership_version = u.ver
		    AND sb.status = 'PENDING_PAYMENT'`, showID, bookingID, ids, vers)
	if err != nil {
		return 0, err
	}
	if int(tag.RowsAffected()) != len(seats) {
		return 0, fmt.Errorf("sweeper: deleted %d of %d locked rows", tag.RowsAffected(), len(seats))
	}
	if _, err := tx.Exec(tctx,
		`INSERT INTO seat_hold_history (show_id, seat_id, booking_id, ownership_version, transition, reason)
		 SELECT $1, u.seat, $2, u.ver, 'EXPIRED', 'RESERVATION_EXPIRED' FROM unnest($3::text[], $4::bigint[]) AS u(seat, ver)`,
		showID, bookingID, ids, vers); err != nil {
		return 0, err
	}
	env, err := envx.New(Producer, "SeatsExpired", showID, 0, envx.Actor{ID: "seat-service", Role: "system"}, ctx,
		map[string]any{"bookingId": bookingID, "showId": showID, "seats": seats, "reservedUntil": until.UTC().Format(time.RFC3339Nano)})
	if err != nil {
		return 0, err
	}
	job, err := s.queueCleanup(tctx, tx, showID, bookingID, seats)
	if err != nil {
		return 0, err
	}
	if err := s.d.Outbox.Add(tctx, tx, env, Topic, showID); err != nil { // last
		return 0, err
	}
	if err := tx.Commit(tctx); err != nil {
		return 0, err
	}
	s.d.Feed.Publish(showID, feed.Changes(feed.StateAvailable, ids...)...)
	s.cleanupAfterCommit(ctx, job)
	return len(seats), nil
}

// Run sweeps (expiry, then Redis repair) every Interval, with jitter so replicas
// drift apart, until ctx is done. Errors are logged; the next tick retries.
func (w *Sweeper) Run(ctx context.Context) {
	log := logx.FromContext(ctx)
	for {
		if _, err := w.Sweep(ctx); err != nil && ctx.Err() == nil {
			log.Warn("expiry sweep failed", "error", err.Error())
		}
		if _, err := w.RepairRedis(ctx); err != nil && ctx.Err() == nil {
			log.Warn("redis repair pass failed", "error", err.Error())
		}
		if _, err := w.RetryCleanups(ctx); err != nil && ctx.Err() == nil {
			log.Warn("redis cleanup retry pass failed", "error", err.Error())
		}
		d := w.cfg.Interval + time.Duration(rand.Int64N(int64(w.cfg.Interval)/5+1))
		select {
		case <-ctx.Done():
			return
		case <-time.After(d):
		}
	}
}

// cleanupAlertAttempts is the claim count from which a stuck cleanup is logged
// at ERROR (alert grade). It keeps being retried, with capped backoff.
const cleanupAlertAttempts = 10

// RetryCleanups retries due redis_cleanup rows (oldest first) with exponential
// backoff capped at 5 min. No Postgres transaction is held across a Redis call:
// a due batch is CLAIMED by one short statement (FOR UPDATE SKIP LOCKED, so
// replicas never fight; it bumps attempts and pushes next_attempt_at out by the
// backoff, which doubles as the lease of a worker that crashes mid-cleanup),
// the Redis cleanup then runs outside any transaction, and the row is deleted
// only after the compare-by-marker clear and the stale-hold drop succeeded.
// attempts therefore counts claims, not only failures. It returns how many rows
// were completed.
func (w *Sweeper) RetryCleanups(ctx context.Context) (int, error) {
	s := w.svc
	qctx, cancel := context.WithTimeout(ctx, s.cfg.TxTimeout)
	rows, err := s.d.Pool.Query(qctx,
		`UPDATE redis_cleanup SET attempts = attempts + 1,
		        next_attempt_at = now() + (LEAST(300000::bigint, 1000::bigint << LEAST(attempts, 9)) * interval '1 millisecond')
		  WHERE id IN (SELECT id FROM redis_cleanup WHERE next_attempt_at <= now() ORDER BY id LIMIT $1 FOR UPDATE SKIP LOCKED)
		  RETURNING id, booking_id, show_id, seats, hold_id, user_id, attempts`, w.cfg.Batch)
	if err != nil {
		cancel()
		return 0, fmt.Errorf("sweeper: claim redis_cleanup: %w", err)
	}
	var jobs []cleanupJob
	for rows.Next() {
		var j cleanupJob
		var raw []byte
		if err := rows.Scan(&j.id, &j.bookingID, &j.showID, &raw, &j.holdID, &j.userID, &j.attempts); err != nil {
			rows.Close()
			cancel()
			return 0, err
		}
		var m map[string]string
		if err := json.Unmarshal(raw, &m); err != nil {
			rows.Close()
			cancel()
			return 0, err
		}
		for seat := range m {
			j.seatIDs = append(j.seatIDs, seat)
		}
		sort.Strings(j.seatIDs)
		jobs = append(jobs, j)
	}
	rows.Close()
	cancel()
	if err := rows.Err(); err != nil {
		return 0, err
	}
	sort.Slice(jobs, func(a, b int) bool { return jobs[a].id < jobs[b].id })
	done := 0
	for _, j := range jobs {
		if ctx.Err() != nil {
			break
		}
		c, cancel := context.WithTimeout(ctx, 2*s.cfg.OpTimeout+s.cfg.TxTimeout)
		err := s.runCleanup(c, j)
		if err == nil {
			_, err = s.d.Pool.Exec(c, `DELETE FROM redis_cleanup WHERE id = $1`, j.id)
		}
		cancel()
		if err != nil {
			lvl := logx.FromContext(ctx).Warn
			if j.attempts >= cleanupAlertAttempts {
				lvl = logx.FromContext(ctx).Error
			}
			lvl("redis cleanup still failing; will retry", "bookingId", j.bookingID, "showId", j.showID, "attempts", j.attempts, "error", err.Error())
			continue
		}
		done++
	}
	return done, nil
}
