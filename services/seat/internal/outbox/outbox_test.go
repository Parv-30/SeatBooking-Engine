//go:build integration

package outbox_test

import (
	"context"
	"encoding/json"
	"errors"
	"strings"
	"sync"
	"testing"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgconn"

	"seatflow/libs/events"
	"seatflow/libs/platform/envx"
	"seatflow/libs/platform/logx"
	"seatflow/libs/platform/tracing"
	"seatflow/services/seat/internal/db/dbtest"
	"seatflow/services/seat/internal/outbox"
)

func payload() map[string]any {
	return map[string]any{
		"bookingId": "bk-1", "showId": "show-1",
		"seats": []map[string]any{{"seatId": "A1", "ownershipVersion": 1}},
	}
}

func confirmed(t *testing.T, agg string) events.Envelope {
	t.Helper()
	e, err := envx.New("seat", "SeatsConfirmed", agg, 0, envx.Actor{ID: "u1", Role: "customer"}, context.Background(), payload())
	if err != nil {
		t.Fatal(err)
	}
	return e
}

func TestAddAssignsGaplessSeqPerAggregate(t *testing.T) {
	pool := dbtest.Pool(t)
	ctx := context.Background()
	w := outbox.New()
	for i := 1; i <= 3; i++ {
		tx, _ := pool.Begin(ctx)
		if err := w.Add(ctx, tx, confirmed(t, "agg-a"), "seat.events", "agg-a"); err != nil {
			t.Fatal(err)
		}
		if err := tx.Commit(ctx); err != nil {
			t.Fatal(err)
		}
	}
	tx, _ := pool.Begin(ctx)
	if err := w.Add(ctx, tx, confirmed(t, "agg-b"), "seat.events", "agg-b"); err != nil {
		t.Fatal(err)
	}
	_ = tx.Commit(ctx)

	rows, err := pool.Query(ctx, `SELECT aggregate_id, aggregate_seq, topic, key, body FROM outbox ORDER BY id`)
	if err != nil {
		t.Fatal(err)
	}
	defer rows.Close()
	want := []struct {
		agg string
		seq int64
	}{{"agg-a", 1}, {"agg-a", 2}, {"agg-a", 3}, {"agg-b", 1}}
	i := 0
	for rows.Next() {
		var agg, topic, key string
		var seq int64
		var body []byte
		if err := rows.Scan(&agg, &seq, &topic, &key, &body); err != nil {
			t.Fatal(err)
		}
		if agg != want[i].agg || seq != want[i].seq || topic != "seat.events" || key != agg {
			t.Fatalf("row %d = %s/%d/%s/%s want %+v", i, agg, seq, topic, key, want[i])
		}
		env, err := events.Parse(body)
		if err != nil {
			t.Fatalf("stored body is not a valid envelope: %v", err)
		}
		if env.AggregateSeq != seq {
			t.Fatalf("envelope seq %d != column %d", env.AggregateSeq, seq)
		}
		i++
	}
	if i != len(want) {
		t.Fatalf("rows=%d want %d", i, len(want))
	}
}

func TestRollbackDoesNotConsumeSeq(t *testing.T) {
	pool := dbtest.Pool(t)
	ctx := context.Background()
	w := outbox.New()
	tx, _ := pool.Begin(ctx)
	if err := w.Add(ctx, tx, confirmed(t, "agg-r"), "seat.events", "agg-r"); err != nil {
		t.Fatal(err)
	}
	_ = tx.Rollback(ctx)
	tx, _ = pool.Begin(ctx)
	if err := w.Add(ctx, tx, confirmed(t, "agg-r"), "seat.events", "agg-r"); err != nil {
		t.Fatal(err)
	}
	_ = tx.Commit(ctx)
	var seq int64
	if err := pool.QueryRow(ctx, `SELECT aggregate_seq FROM outbox WHERE aggregate_id='agg-r'`).Scan(&seq); err != nil || seq != 1 {
		t.Fatalf("seq=%d err=%v, want 1 (rolled back events must not leave gaps)", seq, err)
	}
}

func TestConcurrentWritersSerializePerAggregate(t *testing.T) {
	pool := dbtest.Pool(t)
	ctx := context.Background()
	w := outbox.New()
	const n = 40
	var wg sync.WaitGroup
	errs := make(chan error, n)
	for i := 0; i < n; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			tx, err := pool.Begin(ctx)
			if err != nil {
				errs <- err
				return
			}
			if err := w.Add(ctx, tx, confirmed(t, "agg-c"), "seat.events", "agg-c"); err != nil {
				_ = tx.Rollback(ctx)
				errs <- err
				return
			}
			errs <- tx.Commit(ctx)
		}()
	}
	wg.Wait()
	close(errs)
	for err := range errs {
		if err != nil {
			t.Fatal(err)
		}
	}
	var cnt, min, max, distinct int64
	if err := pool.QueryRow(ctx, `SELECT count(*), min(aggregate_seq), max(aggregate_seq), count(DISTINCT aggregate_seq) FROM outbox WHERE aggregate_id='agg-c'`).
		Scan(&cnt, &min, &max, &distinct); err != nil {
		t.Fatal(err)
	}
	if cnt != n || min != 1 || max != n || distinct != n {
		t.Fatalf("count=%d min=%d max=%d distinct=%d, want %d gapless", cnt, min, max, distinct, n)
	}
}

func TestAddRejectsInvalidAndWritesNothing(t *testing.T) {
	pool := dbtest.Pool(t)
	ctx := context.Background()
	w := outbox.New()

	bad := confirmed(t, "agg-x")
	bad.Payload = json.RawMessage(`{"bookingId":"bk-1","showId":"show-1","seats":[]}`) // schema: minItems 1
	unknown := confirmed(t, "agg-x")
	unknown.Type = "NoSuchEvent"
	noAgg := confirmed(t, "agg-x")
	noAgg.AggregateID = ""
	for name, tc := range map[string]struct {
		e          events.Envelope
		topic, key string
	}{
		"payload violates schema": {bad, "seat.events", "k"},
		"no payload schema":       {unknown, "seat.events", "k"},
		"empty aggregate id":      {noAgg, "seat.events", "k"},
		"empty topic":             {confirmed(t, "agg-x"), "", "k"},
		"empty key":               {confirmed(t, "agg-x"), "seat.events", ""},
	} {
		t.Run(name, func(t *testing.T) {
			tx, _ := pool.Begin(ctx)
			defer tx.Rollback(ctx) //nolint:errcheck
			if err := w.Add(ctx, tx, tc.e, tc.topic, tc.key); err == nil {
				t.Fatal("want error")
			} else if errors.Is(err, context.Canceled) {
				t.Fatal(err)
			}
		})
	}
	var n int
	_ = pool.QueryRow(ctx, `SELECT (SELECT count(*) FROM outbox) + (SELECT count(*) FROM aggregate_seq)`).Scan(&n)
	if n != 0 {
		t.Fatalf("invalid events left %d rows behind", n)
	}
}

// recordingTx counts statements issued after the first aggregate_seq upsert,
// i.e. while the per-aggregate lock is held.
type recordingTx struct {
	pgx.Tx
	locked bool
	after  int
}

func (r *recordingTx) QueryRow(ctx context.Context, sql string, args ...any) pgx.Row {
	if strings.Contains(sql, "aggregate_seq") {
		r.locked = true
	} else if r.locked {
		r.after++
	}
	return r.Tx.QueryRow(ctx, sql, args...)
}

func (r *recordingTx) Exec(ctx context.Context, sql string, args ...any) (pgconn.CommandTag, error) {
	if r.locked {
		r.after++
	}
	return r.Tx.Exec(ctx, sql, args...)
}

func TestAddBatchGaplessSeqAndShortLockWindow(t *testing.T) {
	pool := dbtest.Pool(t)
	ctx := context.Background()
	w := outbox.New()
	tx, _ := pool.Begin(ctx)
	if err := w.Add(ctx, tx, confirmed(t, "agg-a"), "seat.events", "agg-a"); err != nil { // seq 1
		t.Fatal(err)
	}
	if err := tx.Commit(ctx); err != nil {
		t.Fatal(err)
	}

	var items []outbox.BatchItem
	for i := 0; i < 300; i++ {
		agg := "agg-a"
		if i%3 == 0 {
			agg = "agg-b"
		}
		items = append(items, outbox.BatchItem{Env: confirmed(t, agg), Topic: "seat.events", Key: agg})
	}
	tx, _ = pool.Begin(ctx)
	rec := &recordingTx{Tx: tx}
	if err := w.AddBatch(ctx, rec, items); err != nil {
		t.Fatal(err)
	}
	// 300 events, 2 aggregates: the lock window is ONE statement (the bulk insert).
	if rec.after != 1 {
		t.Fatalf("%d statements ran while the aggregate locks were held, want 1", rec.after)
	}
	if err := tx.Commit(ctx); err != nil {
		t.Fatal(err)
	}
	rows, err := pool.Query(ctx, `SELECT aggregate_id, aggregate_seq, body FROM outbox ORDER BY id`)
	if err != nil {
		t.Fatal(err)
	}
	defer rows.Close()
	next := map[string]int64{"agg-a": 2, "agg-b": 1} // agg-a already used seq 1
	first := true
	for rows.Next() {
		var agg string
		var seq int64
		var body []byte
		if err := rows.Scan(&agg, &seq, &body); err != nil {
			t.Fatal(err)
		}
		if first { // the single Add row
			first = false
			continue
		}
		if seq != next[agg] {
			t.Fatalf("%s: seq %d, want %d (gapless, in slice order)", agg, seq, next[agg])
		}
		next[agg]++
		env, err := events.Parse(body)
		if err != nil || env.AggregateSeq != seq {
			t.Fatalf("body seq %d vs column %d (%v)", env.AggregateSeq, seq, err)
		}
	}
	if next["agg-a"] != 202 || next["agg-b"] != 101 {
		t.Fatalf("totals a=%d b=%d", next["agg-a"], next["agg-b"])
	}
}

// A reserve-style Add on the same show is not held up by a big hold-event
// batch being prepared: nothing is locked until the batch's single insert.
func TestAddBatchPreparationDoesNotBlockOtherWriters(t *testing.T) {
	pool := dbtest.Pool(t)
	ctx := context.Background()
	w := outbox.New()
	var items []outbox.BatchItem
	for i := 0; i < 2000; i++ {
		items = append(items, outbox.BatchItem{Env: confirmed(t, "agg-a"), Topic: "seat.events", Key: "agg-a"})
	}
	done := make(chan error, 1)
	go func() {
		tx, _ := pool.Begin(ctx)
		defer tx.Rollback(ctx)
		if err := w.AddBatch(ctx, tx, items); err != nil {
			done <- err
			return
		}
		done <- tx.Commit(ctx)
	}()
	// Meanwhile another writer commits to the same aggregate.
	for i := 0; i < 5; i++ {
		tx, _ := pool.Begin(ctx)
		if err := w.Add(ctx, tx, confirmed(t, "agg-a"), "seat.events", "agg-a"); err != nil {
			t.Fatal(err)
		}
		if err := tx.Commit(ctx); err != nil {
			t.Fatal(err)
		}
	}
	if err := <-done; err != nil {
		t.Fatal(err)
	}
	var n, distinct int64
	if err := pool.QueryRow(ctx, `SELECT count(*), count(DISTINCT aggregate_seq) FROM outbox`).Scan(&n, &distinct); err != nil || n != 2005 || distinct != 2005 {
		t.Fatalf("rows %d distinct seq %d (%v): sequences must be unique and gapless", n, distinct, err)
	}
}

func TestAddStoresTheTraceparentOfTheEnvelopesTrace(t *testing.T) {
	pool := dbtest.Pool(t)
	w := outbox.New()
	const (
		traceA = "4bf92f3577b34da6a3ce929d0e0e4736"
		spanA  = "00-" + traceA + "-00f067aa0ba902b7-01"
		spanB  = "00-0af7651916cd43dd8448eb211c80319c-00f067aa0ba902b7-01"
	)
	inTrace := logx.With(context.Background(), traceA, "corr")
	envelope := func(ctx context.Context, agg string) events.Envelope {
		e, err := envx.New("seat", "SeatsConfirmed", agg, 0, envx.Actor{ID: "u1", Role: "customer"}, ctx, payload())
		if err != nil {
			t.Fatal(err)
		}
		return e
	}
	stored := func(agg string, want string) {
		t.Helper()
		var got *string
		if err := pool.QueryRow(context.Background(), `SELECT traceparent FROM outbox WHERE aggregate_id=$1`, agg).Scan(&got); err != nil {
			t.Fatal(err)
		}
		if (want == "" && got != nil) || (want != "" && (got == nil || *got != want)) {
			t.Fatalf("%s: traceparent %v, want %q", agg, got, want)
		}
	}
	inTx := func(f func(tx pgx.Tx) error) {
		t.Helper()
		if err := pgx.BeginFunc(context.Background(), pool, f); err != nil {
			t.Fatal(err)
		}
	}
	for _, c := range []struct{ agg, span, want string }{{"same", spanA, spanA}, {"none", "", ""}, {"other", spanB, ""}} {
		ctx := tracing.Extract(inTrace, c.span)
		inTx(func(tx pgx.Tx) error { return w.Add(ctx, tx, envelope(ctx, c.agg), "seat.events", c.agg) })
		stored(c.agg, c.want)
	}
	// The batch writer has no request context: the captured value travels with the item.
	inTx(func(tx pgx.Tx) error {
		return w.AddBatch(context.Background(), tx, []outbox.BatchItem{
			{Env: envelope(inTrace, "batch-same"), Topic: "seat.events", Key: "k", Traceparent: spanA},
			{Env: envelope(inTrace, "batch-other"), Topic: "seat.events", Key: "k", Traceparent: spanB},
			{Env: envelope(inTrace, "batch-none"), Topic: "seat.events", Key: "k"},
		})
	})
	stored("batch-same", spanA)
	stored("batch-other", "")
	stored("batch-none", "")
}
