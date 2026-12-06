//go:build integration

package outbox_test

import (
	"context"
	"encoding/json"
	"errors"
	"sync"
	"testing"

	"seatflow/libs/events"
	"seatflow/libs/platform/envx"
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
