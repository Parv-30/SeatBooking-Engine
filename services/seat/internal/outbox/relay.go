package outbox

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"math/rand"
	"sync/atomic"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/twmb/franz-go/pkg/kgo"
	"go.opentelemetry.io/otel/trace"

	"seatflow/libs/platform/tracing"
)

// Producer is the subset of the Kafka client the relay needs.
type Producer interface {
	ProduceSync(ctx context.Context, rs ...*kgo.Record) kgo.ProduceResults
}

// RelayConfig tunes the relay. Zero values take the defaults.
type RelayConfig struct {
	BatchSize      int           // rows per cycle (default 200)
	ProduceTimeout time.Duration // bound on one produce call, and on the PG tx holding the batch (default 10s)
	IdleInterval   time.Duration // sleep when the outbox is empty (default 200ms)
	BackoffBase    time.Duration // first error backoff (default 250ms)
	BackoffMax     time.Duration // error backoff cap (default 5s)
}

func (c *RelayConfig) defaults() {
	if c.BatchSize <= 0 {
		c.BatchSize = 200
	}
	if c.ProduceTimeout <= 0 {
		c.ProduceTimeout = 10 * time.Second
	}
	if c.IdleInterval <= 0 {
		c.IdleInterval = 200 * time.Millisecond
	}
	if c.BackoffBase <= 0 {
		c.BackoffBase = 250 * time.Millisecond
	}
	if c.BackoffMax <= 0 {
		c.BackoffMax = 5 * time.Second
	}
}

// Relay publishes unpublished outbox rows to Kafka (project-rules.md invariant 7).
//
// Delivery is at-least-once: a batch is locked with FOR UPDATE SKIP LOCKED,
// produced, and published_at is set only after the broker acked, in the same
// transaction. A crash or error between the ack and the commit re-delivers the
// row with the same eventId; consumers dedupe on it (invariant 8). Any number
// of relay replicas may run: SKIP LOCKED gives each a disjoint batch.
//
// The Postgres transaction is held open for one produce call at most, which is
// bounded by ProduceTimeout and a batch of BatchSize rows. If some records of a
// batch fail, exactly the acked rows are marked published and the failed rows
// stay unpublished for the next cycle. Within one relay a failed row can
// therefore be delivered after a later row of the same key, and with several
// relays batches interleave anyway: Kafka order is never business order.
// Consumers order by aggregateSeq (project-rules.md invariant 10).
type Relay struct {
	pool *pgxpool.Pool
	prod Producer
	cfg  RelayConfig
	log  *slog.Logger

	lastCount atomic.Int64 // unix nanos of the last unpublished() count

	// afterProduce is a test seam called after the broker acked and before the
	// rows are marked published.
	afterProduce func(ctx context.Context)
}

// NewRelay returns a relay. log may be nil.
func NewRelay(pool *pgxpool.Pool, prod Producer, cfg RelayConfig, log *slog.Logger) *Relay {
	cfg.defaults()
	if log == nil {
		log = slog.Default()
	}
	return &Relay{pool: pool, prod: prod, cfg: cfg, log: log}
}

// Run relays until ctx is cancelled, backing off with jitter on errors.
func (r *Relay) Run(ctx context.Context) {
	failures := 0
	for ctx.Err() == nil {
		n, err := r.RunOnce(ctx)
		switch {
		case err != nil:
			failures++
			wait := backoff(r.cfg.BackoffBase, r.cfg.BackoffMax, failures)
			r.log.Warn("outbox relay failed", "error", err.Error(), "retryIn", wait.String(), "unpublished", r.unpublishedThrottled(ctx))
			sleep(ctx, wait)
		case n == 0:
			failures = 0
			sleep(ctx, r.cfg.IdleInterval)
		default:
			failures = 0
			if r.log.Enabled(ctx, slog.LevelDebug) { // the count is a table scan: only when it will be logged
				r.log.Debug("outbox relay published", "count", n, "unpublished", r.unpublishedThrottled(ctx))
			}
		}
	}
}

type pending struct {
	id      int64
	eventID string
	topic   string
	key     string
	body    []byte
	parent  string // traceparent, "" when the row has none
}

// RunOnce relays one batch and returns the number of rows marked published.
func (r *Relay) RunOnce(ctx context.Context) (int, error) {
	// Everything below, including the open transaction, is bounded.
	ctx, cancel := context.WithTimeout(ctx, r.cfg.ProduceTimeout+5*time.Second)
	defer cancel()
	tx, err := r.pool.BeginTx(ctx, pgx.TxOptions{})
	if err != nil {
		return 0, fmt.Errorf("relay: begin: %w", err)
	}
	defer func() { _ = tx.Rollback(context.WithoutCancel(ctx)) }()

	rows, err := tx.Query(ctx,
		`SELECT id, event_id::text, topic, key, body::text, coalesce(traceparent, '') FROM outbox
		 WHERE published_at IS NULL ORDER BY id LIMIT $1 FOR UPDATE SKIP LOCKED`, r.cfg.BatchSize)
	if err != nil {
		return 0, fmt.Errorf("relay: select: %w", err)
	}
	var batch []pending
	for rows.Next() {
		var p pending
		var body string
		if err := rows.Scan(&p.id, &p.eventID, &p.topic, &p.key, &body, &p.parent); err != nil {
			rows.Close()
			return 0, fmt.Errorf("relay: scan: %w", err)
		}
		p.body = []byte(body)
		batch = append(batch, p)
	}
	rows.Close()
	if err := rows.Err(); err != nil {
		return 0, fmt.Errorf("relay: rows: %w", err)
	}
	if len(batch) == 0 {
		return 0, nil
	}

	recs := make([]*kgo.Record, len(batch))
	var spans []trace.Span
	for i, p := range batch {
		recs[i] = &kgo.Record{
			Topic: p.topic, Key: []byte(p.key), Value: p.body,
			Headers: []kgo.RecordHeader{{Key: "eventId", Value: []byte(p.eventID)}},
		}
		if p.parent == "" {
			continue
		}
		// The publish span continues the request that wrote the row; consumers continue the publish span.
		sctx, span := tracing.Start(tracing.Extract(ctx, p.parent), "publish "+p.topic, trace.SpanKindProducer)
		spans = append(spans, span)
		if tp := tracing.Traceparent(sctx); tp != "" {
			recs[i].Headers = append(recs[i].Headers, kgo.RecordHeader{Key: "traceparent", Value: []byte(tp)})
		}
	}
	pctx, pcancel := context.WithTimeout(ctx, r.cfg.ProduceTimeout)
	results := r.prod.ProduceSync(pctx, recs...)
	pcancel()
	for _, span := range spans {
		span.End()
	}

	// ProduceSync returns results in completion order, not batch order, so map
	// each result back to its row through the record pointer. Only rows whose
	// record was acked are marked published.
	rowOf := make(map[*kgo.Record]int64, len(batch))
	for i, rec := range recs {
		rowOf[rec] = batch[i].id
	}
	acked := make([]int64, 0, len(batch))
	var firstErr error
	for _, res := range results {
		id, known := rowOf[res.Record]
		switch {
		case !known:
			firstErr = errors.New("produce result for an unknown record")
		case res.Err != nil:
			firstErr = res.Err
		default:
			acked = append(acked, id)
			delete(rowOf, res.Record)
		}
	}
	if len(rowOf) > 0 && firstErr == nil {
		firstErr = errors.New("missing produce result") // never mark a row without its ack
	}
	if r.afterProduce != nil {
		r.afterProduce(ctx)
	}
	if len(acked) > 0 {
		if _, err := tx.Exec(ctx, `UPDATE outbox SET published_at = now() WHERE id = ANY($1)`, acked); err != nil {
			return 0, fmt.Errorf("relay: mark published: %w", err)
		}
		if err := tx.Commit(ctx); err != nil {
			return 0, fmt.Errorf("relay: commit: %w", err)
		}
	}
	if firstErr != nil {
		return len(acked), fmt.Errorf("relay: produce: %w", firstErr)
	}
	return len(acked), nil
}

// unpublishedThrottled is unpublished at most once per 30s (-1 in between), so
// a failing relay does not run a count query on every retry.
func (r *Relay) unpublishedThrottled(ctx context.Context) int64 {
	now := time.Now().UnixNano()
	last := r.lastCount.Load()
	if now-last < int64(30*time.Second) || !r.lastCount.CompareAndSwap(last, now) {
		return -1
	}
	return r.unpublished(ctx)
}

func (r *Relay) unpublished(ctx context.Context) int64 {
	ctx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 2*time.Second)
	defer cancel()
	var n int64
	if err := r.pool.QueryRow(ctx, `SELECT count(*) FROM outbox WHERE published_at IS NULL`).Scan(&n); err != nil {
		return -1
	}
	return n
}

// backoff is exponential with full jitter in [d/2, d].
func backoff(base, max time.Duration, attempt int) time.Duration {
	d := base
	for i := 1; i < attempt && d < max; i++ {
		d *= 2
	}
	if d > max {
		d = max
	}
	return d/2 + time.Duration(rand.Int63n(int64(d/2)+1))
}

func sleep(ctx context.Context, d time.Duration) {
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-ctx.Done():
	case <-t.C:
	}
}
