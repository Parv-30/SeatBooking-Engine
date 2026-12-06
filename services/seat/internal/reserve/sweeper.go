package reserve

import (
	"context"
	"fmt"
	"time"

	"seatflow/libs/platform/logx"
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
