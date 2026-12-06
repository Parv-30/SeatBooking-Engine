package hold

import (
	"context"
	"fmt"
	"log/slog"
	"sync"
	"sync/atomic"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"

	"seatflow/libs/events"
	"seatflow/libs/platform/envx"
	"seatflow/libs/platform/logx"
	"seatflow/services/seat/internal/outbox"
)

// eventsTopic carries every seat event; the partition key is the showId.
const (
	eventsTopic    = "seat.events"
	eventsProducer = "seat"
)

// AsyncEventsConfig tunes the hold-event queue. Zero values take the defaults.
type AsyncEventsConfig struct {
	Capacity      int           // queue bound (default 10000); a full queue drops events
	BatchSize     int           // events per Postgres transaction (default 200)
	FlushInterval time.Duration // longest wait to fill a batch (default 100ms)
	FlushTimeout  time.Duration // bound on one batch tx, and on the final drain at shutdown (default 5s)
	Log           *slog.Logger
}

func (c *AsyncEventsConfig) defaults() {
	if c.Capacity <= 0 {
		c.Capacity = 10000
	}
	if c.BatchSize <= 0 {
		c.BatchSize = 200
	}
	if c.FlushInterval <= 0 {
		c.FlushInterval = 100 * time.Millisecond
	}
	if c.FlushTimeout <= 0 {
		c.FlushTimeout = 5 * time.Second
	}
	if c.Log == nil {
		c.Log = slog.Default()
	}
}

// queued is one hold event waiting for the background writer. Only plain data
// is captured on the hold path; the envelope is built by the writer.
type queued struct {
	typ, showID, actorID string
	payload              map[string]any
	traceID, corrID      string
	at                   time.Time
}

// AsyncEvents is the hold-event sink (Events). Hold events are INFORMATIONAL:
// they only feed the live seat feed, they carry no state, and they MAY BE
// DROPPED (full queue, crash before the batch commits, Postgres down). The
// durable events (SeatsReserved/Confirmed/Released/Expired) are written
// atomically with their state and are not affected by this type.
//
// The hold path never touches Postgres (invariant 5 keeps it Redis-only): the
// methods enqueue into a bounded in-memory queue without blocking and return
// nil. ONE background writer (Run) drains the queue in batches and writes each
// batch to the outbox in a single transaction through outbox.Writer, so
// aggregate_seq contention is one writer, not one goroutine per request.
type AsyncEvents struct {
	cfg   AsyncEventsConfig
	q     chan queued
	flush func(ctx context.Context, batch []queued) error

	dropped  atomic.Int64
	failed   atomic.Int64
	lastWarn atomic.Int64 // unix nanos of the last rate-limited drop warning
	runOnce  sync.Once
}

// NewAsyncEvents returns the outbox-backed sink; start Run exactly once.
func NewAsyncEvents(pool *pgxpool.Pool, w *outbox.Writer, cfg AsyncEventsConfig) *AsyncEvents {
	a := newAsyncEvents(cfg, nil)
	a.flush = func(ctx context.Context, batch []queued) error { return writeBatch(ctx, pool, w, batch) }
	return a
}

func newAsyncEvents(cfg AsyncEventsConfig, flush func(context.Context, []queued) error) *AsyncEvents {
	cfg.defaults()
	return &AsyncEvents{cfg: cfg, q: make(chan queued, cfg.Capacity), flush: flush}
}

// Dropped is the number of events dropped because the queue was full.
func (a *AsyncEvents) Dropped() int64 { return a.dropped.Load() }

// Failed is the number of events lost because their batch could not be written.
func (a *AsyncEvents) Failed() int64 { return a.failed.Load() }

// SeatHeld implements Events.
func (a *AsyncEvents) SeatHeld(ctx context.Context, e SeatHeld) error {
	a.enqueue(ctx, "SeatHeld", e.ShowID, e.UserID, map[string]any{
		"showId": e.ShowID, "holdId": e.HoldID, "seatIds": e.SeatIDs, "showVersion": e.ShowVersion,
		"generation": e.Generation, "counter": e.Counter, "expiresAt": e.ExpiresAt.UTC().Format(time.RFC3339Nano),
	})
	return nil
}

// SeatHoldReleased implements Events.
func (a *AsyncEvents) SeatHoldReleased(ctx context.Context, e SeatHoldReleased) error {
	a.enqueue(ctx, "SeatHoldReleased", e.ShowID, e.UserID, map[string]any{
		"showId": e.ShowID, "holdId": e.HoldID, "reason": e.Reason, "generation": e.Generation,
	})
	return nil
}

func (a *AsyncEvents) enqueue(ctx context.Context, typ, showID, actorID string, payload map[string]any) {
	trace, corr := logx.IDs(ctx)
	item := queued{typ: typ, showID: showID, actorID: actorID, payload: payload, traceID: trace, corrID: corr, at: time.Now().UTC()}
	select {
	case a.q <- item:
	default:
		n := a.dropped.Add(1)
		now := time.Now().UnixNano()
		if last := a.lastWarn.Load(); now-last > int64(10*time.Second) && a.lastWarn.CompareAndSwap(last, now) {
			a.cfg.Log.Warn("hold event queue full, dropping informational events", "droppedTotal", n, "capacity", a.cfg.Capacity)
		}
	}
}

// Run drains the queue until ctx is cancelled, then flushes what is left
// within FlushTimeout. Call it once, from one goroutine.
func (a *AsyncEvents) Run(ctx context.Context) {
	started := false
	a.runOnce.Do(func() { started = true })
	if !started {
		return
	}
	batch := make([]queued, 0, a.cfg.BatchSize)
	for {
		batch = batch[:0]
		select {
		case <-ctx.Done():
			a.drain()
			return
		case it := <-a.q:
			batch = append(batch, it)
		}
		timer := time.NewTimer(a.cfg.FlushInterval)
	fill:
		for len(batch) < a.cfg.BatchSize {
			select {
			case it := <-a.q:
				batch = append(batch, it)
			case <-timer.C:
				break fill
			case <-ctx.Done():
				break fill
			}
		}
		timer.Stop()
		a.write(context.WithoutCancel(ctx), batch)
	}
}

// drain flushes everything still queued under a single FlushTimeout deadline.
func (a *AsyncEvents) drain() {
	ctx, cancel := context.WithTimeout(context.Background(), a.cfg.FlushTimeout)
	defer cancel()
	batch := make([]queued, 0, a.cfg.BatchSize)
	for ctx.Err() == nil {
		batch = batch[:0]
	take:
		for len(batch) < a.cfg.BatchSize {
			select {
			case it := <-a.q:
				batch = append(batch, it)
			default:
				break take
			}
		}
		if len(batch) == 0 {
			return
		}
		a.write(ctx, batch)
	}
	if n := len(a.q); n > 0 {
		a.failed.Add(int64(n))
		a.cfg.Log.Warn("hold event queue not fully flushed at shutdown", "lost", n)
	}
}

func (a *AsyncEvents) write(ctx context.Context, batch []queued) {
	wctx, cancel := context.WithTimeout(ctx, a.cfg.FlushTimeout)
	defer cancel()
	if err := a.flush(wctx, batch); err != nil {
		a.failed.Add(int64(len(batch)))
		a.cfg.Log.Warn("writing hold events failed, batch dropped", "events", len(batch), "error", err.Error())
	}
}

// writeBatch writes the batch in one transaction. Each event is built and
// validated before any SQL, so a bad event is skipped without aborting the tx.
func writeBatch(ctx context.Context, pool *pgxpool.Pool, w *outbox.Writer, batch []queued) error {
	envs := make([]events.Envelope, 0, len(batch))
	for _, it := range batch {
		env, err := envx.New(eventsProducer, it.typ, it.showID, 0, envx.Actor{ID: it.actorID, Role: "customer"},
			logx.With(ctx, it.traceID, it.corrID), it.payload)
		if err == nil {
			env.OccurredAt = it.at
			err = events.ValidatePayload(env.Type, env.Payload)
		}
		if err != nil {
			slog.Default().Warn("skipping invalid hold event", "type", it.typ, "error", err.Error())
			continue
		}
		envs = append(envs, env)
	}
	if len(envs) == 0 {
		return nil
	}
	tx, err := pool.Begin(ctx)
	if err != nil {
		return fmt.Errorf("hold events: begin: %w", err)
	}
	defer func() { _ = tx.Rollback(context.WithoutCancel(ctx)) }()
	for _, env := range envs {
		if err := w.Add(ctx, tx, env, eventsTopic, env.AggregateID); err != nil {
			return err
		}
	}
	if err := tx.Commit(ctx); err != nil {
		return fmt.Errorf("hold events: commit: %w", err)
	}
	return nil
}
