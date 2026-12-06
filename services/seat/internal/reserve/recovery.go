package reserve

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"sync"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"
	"golang.org/x/sync/singleflight"

	"seatflow/services/seat/internal/redisgate"
)

// ErrNotReady means the generation manager is not ok: recovery fails closed.
var ErrNotReady = errors.New("reserve: generation not ready")

// ErrGenerationChanged means the generation moved during a rebuild; the show
// stays "not rebuilt" so the next use rebuilds it again.
var ErrGenerationChanged = errors.New("reserve: generation changed during rebuild")

// RecoveryGate is the slice of redisgate.Gate the recovery worker uses.
type RecoveryGate interface {
	MarkOwned(ctx context.Context, showID string, marks []redisgate.OwnerMark) error
	ClearOwnerMarks(ctx context.Context, showID string, marks []redisgate.OwnerMark) (int, error)
	RebuiltGeneration(ctx context.Context, showID string) (int64, bool, error)
	SetRebuilt(ctx context.Context, showID string, gen int64) error
}

// Recovery rebuilds a show's Redis seat keys from Postgres after a generation
// bump (Redis restart, restored snapshot, failover). Postgres wins every
// disagreement (project-rules.md invariant 1, RFC 0001 section 2).
//
// When it runs: lazily. The first Hold or Reserve for a show whose Redis key
// rebuilt:{S} is not the current generation calls EnsureRebuilt; a replica-local
// cache (show -> generation) keeps the steady state to one map lookup, and
// singleflight coalesces concurrent first uses. RebuildRedis is also exported
// for an explicit run (admin tooling, a startup sweep). It is idempotent, so a
// second replica rebuilding the same show is harmless.
//
// What it writes: for every PENDING_PAYMENT and CONFIRMED row of the show the
// seat key `hold:{S}:<seat>` = {"h":"booking:<bookingId>","u":""} (TTL to
// reserved_until for PENDING_PAYMENT, none for CONFIRMED). The marker names a
// booking, not a holdId, so hold.lua reports SEAT_HELD and no hold's Release /
// AbortReserving / invalidation ever deletes it (they compare holdId). Keys are
// overwritten unconditionally: if Redis lost data and a new hold grabbed a seat
// Postgres already owns, Postgres wins and that hold dies (HOLD_LOST).
//
// Known bound: a PENDING_PAYMENT row already past reserved_until but not yet
// swept is marked for a 1 s floor only (the sweeper releases it shortly).
// A seat released in Postgres while a rebuild runs is cleaned by the verify pass
// below (compare-by-marker delete); the release path's own best-effort cleanup
// covers releases after it.
type Recovery struct {
	pool *pgxpool.Pool
	gate RecoveryGate
	gen  Generation
	log  *slog.Logger

	// HardCap (RESERVE_HARD_CAP) is the grace a payment-unknown reservation
	// gets past reserved_until; the rebuilt marker lives that long. Zero = none.
	HardCap time.Duration

	mu   sync.Mutex
	done map[string]int64
	sf   singleflight.Group
}

// NewRecovery builds the recovery worker.
func NewRecovery(pool *pgxpool.Pool, gate RecoveryGate, gen Generation, log *slog.Logger) *Recovery {
	if log == nil {
		log = slog.Default()
	}
	return &Recovery{pool: pool, gate: gate, gen: gen, log: log, done: map[string]int64{}}
}

type ownedRow struct {
	seatID, bookingID string
	version           int64
	confirmed         bool
	ttl               time.Duration
}

func (r *Recovery) owned(ctx context.Context, showID string) ([]ownedRow, error) {
	rows, err := r.pool.Query(ctx,
		// CONFIRMED rows have reserved_until = 'infinity' (no arithmetic on it).
		// A payment-unknown reservation is held until reserved_until + hard cap
		// (the sweeper skips it that long), so its marker must live that long too.
		`SELECT sb.seat_id, sb.booking_id, sb.ownership_version, sb.status = 'CONFIRMED',
		        CASE WHEN sb.status = 'CONFIRMED' THEN 0 ELSE
		          GREATEST(1000, floor(extract(epoch FROM
		            (CASE WHEN COALESCE(f.payment_unknown, false) THEN sb.reserved_until + ($2::bigint * interval '1 millisecond') ELSE sb.reserved_until END)
		            - clock_timestamp()) * 1000))::bigint END
		   FROM seat_booking sb LEFT JOIN booking_hold_flag f ON f.booking_id = sb.booking_id
		  WHERE sb.show_id = $1 ORDER BY sb.seat_id`, showID, r.HardCap.Milliseconds())
	if err != nil {
		return nil, fmt.Errorf("recovery: read seat_booking: %w", err)
	}
	defer rows.Close()
	var out []ownedRow
	for rows.Next() {
		var o ownedRow
		var ms int64
		if err := rows.Scan(&o.seatID, &o.bookingID, &o.version, &o.confirmed, &ms); err != nil {
			return nil, fmt.Errorf("recovery: scan: %w", err)
		}
		o.ttl = time.Duration(ms) * time.Millisecond
		out = append(out, o)
	}
	return out, rows.Err()
}

// RebuildRedis rewrites the show's owner markers from Postgres and records
// rebuilt:{S} = the generation it ran under.
func (r *Recovery) RebuildRedis(ctx context.Context, showID string) error {
	gen, ok := r.gen.Current()
	if !ok {
		return ErrNotReady
	}
	rows, err := r.owned(ctx, showID)
	if err != nil {
		return err
	}
	marks := make([]redisgate.OwnerMark, len(rows))
	for i, o := range rows {
		marks[i] = redisgate.OwnerMark{SeatID: o.seatID, BookingID: o.bookingID, TTL: o.ttl}
		if o.confirmed {
			marks[i].TTL = 0
		}
	}
	if err := r.gate.MarkOwned(ctx, showID, marks); err != nil {
		return err
	}
	// Verify pass: anything we marked that Postgres no longer owns (released
	// while we were writing) is removed again, only if it still carries our marker.
	after, err := r.owned(ctx, showID)
	if err != nil {
		return err
	}
	still := make(map[string]int64, len(after))
	for _, o := range after {
		still[o.seatID+"\x00"+o.bookingID] = o.version
	}
	var stale []redisgate.OwnerMark
	for _, o := range rows {
		if v, ok := still[o.seatID+"\x00"+o.bookingID]; !ok || v != o.version {
			stale = append(stale, redisgate.OwnerMark{SeatID: o.seatID, BookingID: o.bookingID})
		}
	}
	if len(stale) > 0 {
		if _, err := r.gate.ClearOwnerMarks(ctx, showID, stale); err != nil {
			return err
		}
	}
	if g, ok := r.gen.Current(); !ok || g != gen {
		return ErrGenerationChanged
	}
	if err := r.gate.SetRebuilt(ctx, showID, gen); err != nil {
		return err
	}
	r.mu.Lock()
	r.done[showID] = gen
	r.mu.Unlock()
	r.log.Info("redis seat keys rebuilt from postgres", "showId", showID, "generation", gen, "seats", len(marks), "released_during_rebuild", len(stale))
	return nil
}

// EnsureRebuilt runs RebuildRedis once per show per generation (lazily).
func (r *Recovery) EnsureRebuilt(ctx context.Context, showID string) error {
	gen, ok := r.gen.Current()
	if !ok {
		return ErrNotReady
	}
	r.mu.Lock()
	cached := r.done[showID]
	r.mu.Unlock()
	if cached == gen {
		return nil
	}
	_, err, _ := r.sf.Do(showID, func() (any, error) {
		// Detached from the first caller's cancellation: joiners share the result.
		c, cancel := context.WithTimeout(context.WithoutCancel(ctx), 10*time.Second)
		defer cancel()
		if g, found, err := r.gate.RebuiltGeneration(c, showID); err != nil {
			return nil, err
		} else if found && g == gen {
			r.mu.Lock()
			r.done[showID] = gen
			r.mu.Unlock()
			return nil, nil
		}
		return nil, r.RebuildRedis(c, showID)
	})
	return err
}
