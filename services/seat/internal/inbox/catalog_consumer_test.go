//go:build integration

package inbox_test

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"sync"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/redis/go-redis/v9"

	"seatflow/services/seat/internal/db/dbtest"
	"seatflow/services/seat/internal/inbox"
	"seatflow/services/seat/internal/layout"
	"seatflow/services/seat/internal/redisgate"
	"seatflow/services/seat/internal/redisgate/redistest"
)

func envelope(t *testing.T, eventID uuid.UUID, typ, aggregate string, payload any) []byte {
	t.Helper()
	p, err := json.Marshal(payload)
	if err != nil {
		t.Fatal(err)
	}
	b, _ := json.Marshal(map[string]any{
		"eventId": eventID.String(), "type": typ, "version": 1, "producer": "catalog-service",
		"occurredAt": time.Now().UTC().Format(time.RFC3339Nano), "aggregateId": aggregate, "aggregateSeq": 1,
		"actor":         map[string]string{"id": "sys", "role": "system"},
		"correlationId": "c-1", "causationId": "k-1", "traceId": "4bf92f3577b34da6a3ce929d0e0e4736",
		"payload": json.RawMessage(p),
	})
	return b
}

func upserted(show string, version int64, seats ...string) map[string]any {
	return map[string]any{"showId": show, "showVersion": version, "status": "OPEN", "hot": true, "layoutVersion": version, "seatIds": seats}
}

func TestCatalogConsumer(t *testing.T) {
	pool := dbtest.Pool(t)
	rdb := redistest.Client(t)
	show := redistest.ShowID(t, rdb)
	gate := redisgate.New(rdb)
	st := layout.New(pool)
	c := inbox.NewCatalogConsumer(pool, st, gate, nil)
	ctx := context.Background()
	if err := gate.SetGeneration(ctx, 1); err != nil {
		t.Fatal(err)
	}

	processedCount := func() (n int) {
		_ = pool.QueryRow(ctx, `SELECT count(*) FROM processed_event`).Scan(&n)
		return
	}
	hold := func(user, id string, seat string, ver int64) {
		t.Helper()
		r, err := gate.Hold(ctx, redisgate.HoldParams{ShowID: show, UserID: user, HoldID: id, SeatIDs: []string{seat},
			ShowVersion: ver, Generation: 1, TTL: 5 * time.Minute, MaxSeats: 6, Now: time.Now()})
		if err != nil || !r.OK {
			t.Fatalf("hold: %+v %v", r, err)
		}
	}

	t.Run("upsert creates state and layout", func(t *testing.T) {
		if err := c.Handle(ctx, envelope(t, uuid.New(), "ShowUpserted", show, upserted(show, 1, "A1", "A2", "A3"))); err != nil {
			t.Fatal(err)
		}
		got, err := st.Get(ctx, show)
		if err != nil || got.ShowVersion != 1 || got.Status != "OPEN" || !got.Hot || len(got.SeatIDs) != 3 {
			t.Fatalf("state: %+v err=%v", got, err)
		}
		if n, _ := rdb.SCard(ctx, "layout:{"+show+"}").Result(); n != 3 {
			t.Fatalf("redis layout card=%d", n)
		}
	})

	t.Run("bump invalidates holds and reloads layout", func(t *testing.T) {
		hold("u1", "h1", "A1", 1)
		before := len(redistest.KeysOf(t, rdb, show))
		if err := c.Handle(ctx, envelope(t, uuid.New(), "ShowUpserted", show, upserted(show, 2, "A1", "A2", "A3", "A4"))); err != nil {
			t.Fatal(err)
		}
		for _, k := range redistest.KeysOf(t, rdb, show) {
			if k != "layout:{"+show+"}" && k != "ctr:{"+show+"}" {
				t.Fatalf("hold key survived invalidation: %s (had %d keys before)", k, before)
			}
		}
		if n, _ := rdb.SCard(ctx, "layout:{"+show+"}").Result(); n != 4 {
			t.Fatalf("layout not reloaded: %d", n)
		}
		if _, err := rdb.Get(ctx, "ctr:{"+show+"}").Result(); err != nil {
			t.Fatalf("fencing counter must survive: %v", err)
		}
	})

	t.Run("lower version ignored, holds untouched", func(t *testing.T) {
		hold("u2", "h2", "A2", 2)
		if err := c.Handle(ctx, envelope(t, uuid.New(), "ShowUpserted", show, upserted(show, 1, "Z9"))); err != nil {
			t.Fatal(err)
		}
		got, _ := st.Get(ctx, show)
		if got.ShowVersion != 2 || len(got.SeatIDs) != 4 {
			t.Fatalf("rolled back: %+v", got)
		}
		if ok, _ := rdb.Exists(ctx, "hold:{"+show+"}:A2").Result(); ok != 1 {
			t.Fatal("hold must survive an ignored event")
		}
	})

	t.Run("duplicate eventId is a no-op", func(t *testing.T) {
		id := uuid.New()
		msg := envelope(t, id, "ShowUpserted", show, upserted(show, 3, "A1", "A2"))
		if err := c.Handle(ctx, msg); err != nil {
			t.Fatal(err)
		}
		hold("u3", "h3", "A1", 3)
		n := processedCount()
		if err := c.Handle(ctx, msg); err != nil {
			t.Fatal(err)
		}
		if processedCount() != n {
			t.Fatal("duplicate wrote another inbox row")
		}
		if ok, _ := rdb.Exists(ctx, "hold:{"+show+"}:A1").Result(); ok != 1 {
			t.Fatal("duplicate delivery must not invalidate new holds")
		}
	})

	t.Run("cancel sets CANCELLED keeps max version and drops holds", func(t *testing.T) {
		if err := c.Handle(ctx, envelope(t, uuid.New(), "ShowCancelled", show,
			map[string]any{"showId": show, "showVersion": 2, "reason": "venue closed"})); err != nil {
			t.Fatal(err)
		}
		got, _ := st.Get(ctx, show)
		if got.Status != "CANCELLED" || got.ShowVersion != 3 {
			t.Fatalf("cancel: %+v", got)
		}
		if ok, _ := rdb.Exists(ctx, "hold:{"+show+"}:A1").Result(); ok != 0 {
			t.Fatal("hold survived cancel")
		}
		// a later upsert with a lower/equal version must not reopen it
		if err := c.Handle(ctx, envelope(t, uuid.New(), "ShowUpserted", show, upserted(show, 3, "A1"))); err != nil {
			t.Fatal(err)
		}
		got, _ = st.Get(ctx, show)
		if got.Status != "CANCELLED" {
			t.Fatalf("reopened: %+v", got)
		}
	})
}

func TestCatalogConsumerRejects(t *testing.T) {
	pool := dbtest.Pool(t)
	rdb := redistest.Client(t)
	show := redistest.ShowID(t, rdb)
	c := inbox.NewCatalogConsumer(pool, layout.New(pool), redisgate.New(rdb), nil)
	ctx := context.Background()
	good := upserted(show, 1, "A1")

	badEnvelope := envelope(t, uuid.New(), "ShowUpserted", show, good)
	var m map[string]any
	_ = json.Unmarshal(badEnvelope, &m)
	delete(m, "traceId")
	badEnvelope, _ = json.Marshal(m)

	cases := []struct {
		name string
		msg  []byte
	}{
		{"not json", []byte(`{nope`)},
		{"envelope schema invalid", badEnvelope},
		{"payload empty seats", envelope(t, uuid.New(), "ShowUpserted", show, upserted(show, 1))},
		{"payload bad status", envelope(t, uuid.New(), "ShowUpserted", show, map[string]any{"showId": show, "showVersion": 1, "status": "BOGUS", "hot": false, "layoutVersion": 1, "seatIds": []string{"A1"}})},
		{"payload version zero", envelope(t, uuid.New(), "ShowUpserted", show, upserted(show, 0, "A1"))},
		{"cancel missing reason", envelope(t, uuid.New(), "ShowCancelled", show, map[string]any{"showId": show, "showVersion": 2})},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			if err := c.Handle(ctx, tc.msg); err == nil {
				t.Fatal("expected an error")
			}
			var n, s int
			_ = pool.QueryRow(ctx, `SELECT count(*) FROM processed_event`).Scan(&n)
			_ = pool.QueryRow(ctx, `SELECT count(*) FROM show_state`).Scan(&s)
			if n != 0 || s != 0 {
				t.Fatalf("rejected message wrote rows: inbox=%d show_state=%d", n, s)
			}
			if keys := redistest.KeysOf(t, rdb, show); len(keys) != 0 {
				t.Fatalf("rejected message wrote redis keys: %v", keys)
			}
		})
	}
	// unknown event types are ignored, not errors
	if err := c.Handle(ctx, envelope(t, uuid.New(), "SomethingElse", show, map[string]any{})); err != nil {
		t.Fatalf("unknown type: %v", err)
	}
}

func TestInvalidationOnlyTouchesTargetShow(t *testing.T) {
	pool := dbtest.Pool(t)
	rdb := redistest.Client(t)
	a, b := redistest.ShowID(t, rdb), redistest.ShowID(t, rdb)
	gate := redisgate.New(rdb)
	c := inbox.NewCatalogConsumer(pool, layout.New(pool), gate, nil)
	ctx := context.Background()
	if err := gate.SetGeneration(ctx, 1); err != nil {
		t.Fatal(err)
	}
	for _, s := range []string{a, b} {
		if err := c.Handle(ctx, envelope(t, uuid.New(), "ShowUpserted", s, upserted(s, 1, "A1", "A2", "A3"))); err != nil {
			t.Fatal(err)
		}
		for i, seat := range []string{"A1", "A2"} {
			r, err := gate.Hold(ctx, redisgate.HoldParams{ShowID: s, UserID: fmt.Sprintf("u%d", i), HoldID: fmt.Sprintf("h%d", i),
				SeatIDs: []string{seat}, ShowVersion: 1, Generation: 1, TTL: 5 * time.Minute, MaxSeats: 6, Now: time.Now()})
			if err != nil || !r.OK {
				t.Fatalf("hold: %+v %v", r, err)
			}
		}
	}
	bBefore := redistest.KeysOf(t, rdb, b)
	if err := c.Handle(ctx, envelope(t, uuid.New(), "ShowUpserted", a, upserted(a, 2, "A1", "A2", "A3"))); err != nil {
		t.Fatal(err)
	}
	for _, k := range redistest.KeysOf(t, rdb, a) {
		if k != "layout:{"+a+"}" && k != "ctr:{"+a+"}" {
			t.Fatalf("show a key survived: %s", k)
		}
	}
	if after := redistest.KeysOf(t, rdb, b); len(after) != len(bBefore) || len(after) < 6 {
		t.Fatalf("show b changed: before=%v after=%v", bBefore, after)
	}
}

func TestConcurrentSameEvent(t *testing.T) {
	pool := dbtest.Pool(t)
	rdb := redistest.Client(t)
	show := redistest.ShowID(t, rdb)
	c := inbox.NewCatalogConsumer(pool, layout.New(pool), redisgate.New(rdb), nil)
	msg := envelope(t, uuid.New(), "ShowUpserted", show, upserted(show, 1, "A1", "A2"))
	var wg sync.WaitGroup
	for i := 0; i < 8; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			if err := c.Handle(context.Background(), msg); err != nil && !errors.Is(err, inbox.ErrPostCommit) {
				t.Error(err)
			}
		}()
	}
	wg.Wait()
	var n int
	_ = pool.QueryRow(context.Background(), `SELECT count(*) FROM processed_event`).Scan(&n)
	if n != 1 {
		t.Fatalf("inbox rows=%d", n)
	}
}

func TestInvalidationHealsOnRedelivery(t *testing.T) {
	pool := dbtest.Pool(t)
	rdb := redistest.Client(t)
	show := redistest.ShowID(t, rdb)
	gate := redisgate.New(rdb)
	st := layout.New(pool)
	ctx := context.Background()
	if err := gate.SetGeneration(ctx, 1); err != nil {
		t.Fatal(err)
	}
	good := inbox.NewCatalogConsumer(pool, st, gate, nil)
	// Redis unreachable: the Postgres change commits, invalidation fails.
	dead := redis.NewClient(&redis.Options{Addr: "127.0.0.1:1", DialTimeout: 50 * time.Millisecond, MaxRetries: -1})
	t.Cleanup(func() { dead.Close() })
	broken := inbox.NewCatalogConsumer(pool, st, redisgate.New(dead), nil)

	if err := good.Handle(ctx, envelope(t, uuid.New(), "ShowUpserted", show, upserted(show, 1, "A1", "A2", "A3"))); err != nil {
		t.Fatal(err)
	}
	hold := func(user string, seat string, ver int64) {
		t.Helper()
		r, err := gate.Hold(ctx, redisgate.HoldParams{ShowID: show, UserID: user, HoldID: "h-" + user, SeatIDs: []string{seat},
			ShowVersion: ver, Generation: 1, TTL: 5 * time.Minute, MaxSeats: 6, Now: time.Now()})
		if err != nil || !r.OK {
			t.Fatalf("hold: %+v %v", r, err)
		}
	}
	hold("stale", "A1", 1)

	id := uuid.New()
	msg := envelope(t, id, "ShowUpserted", show, upserted(show, 2, "A1", "A2", "A3"))
	if err := broken.Handle(ctx, msg); !errors.Is(err, inbox.ErrPostCommit) {
		t.Fatalf("want ErrPostCommit, got %v", err)
	}
	if got, _ := st.Get(ctx, show); got.ShowVersion != 2 {
		t.Fatalf("pg change must be committed: %+v", got)
	}
	if ok, _ := rdb.Exists(ctx, "hold:{"+show+"}:A1").Result(); ok != 1 {
		t.Fatal("stale hold should still exist before healing")
	}
	hold("fresh", "A2", 2) // made at the current version while still unhealed

	// redelivery of the same eventId with a working Redis heals it
	if err := good.Handle(ctx, msg); err != nil {
		t.Fatal(err)
	}
	if ok, _ := rdb.Exists(ctx, "hold:{"+show+"}:A1", "holdrec:{"+show+"}:h-stale", "uhold:{"+show+"}:stale").Result(); ok != 0 {
		t.Fatal("stale hold not healed")
	}
	if ok, _ := rdb.Exists(ctx, "hold:{"+show+"}:A2", "holdrec:{"+show+"}:h-fresh", "uhold:{"+show+"}:fresh").Result(); ok != 3 {
		t.Fatal("current-version hold must survive healing")
	}

	// same for a cancel: failed invalidation, then redelivery removes every hold
	cid := uuid.New()
	cmsg := envelope(t, cid, "ShowCancelled", show, map[string]any{"showId": show, "showVersion": 3, "reason": "x"})
	if err := broken.Handle(ctx, cmsg); !errors.Is(err, inbox.ErrPostCommit) {
		t.Fatalf("want ErrPostCommit, got %v", err)
	}
	if err := good.Handle(ctx, cmsg); err != nil {
		t.Fatal(err)
	}
	if ok, _ := rdb.Exists(ctx, "hold:{"+show+"}:A2").Result(); ok != 0 {
		t.Fatal("cancel redelivery must remove all holds")
	}
}
