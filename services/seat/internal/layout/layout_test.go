//go:build integration

package layout_test

import (
	"context"
	"errors"
	"reflect"
	"sync"
	"testing"

	"github.com/jackc/pgx/v5"

	"seatflow/services/seat/internal/db/dbtest"
	"seatflow/services/seat/internal/layout"
	"seatflow/services/seat/internal/redisgate"
	"seatflow/services/seat/internal/redisgate/redistest"
)

func inTx(t *testing.T, pool interface {
	Begin(context.Context) (pgx.Tx, error)
}, fn func(tx pgx.Tx) error) error {
	t.Helper()
	ctx := context.Background()
	tx, err := pool.Begin(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if err := fn(tx); err != nil {
		_ = tx.Rollback(ctx)
		return err
	}
	return tx.Commit(ctx)
}

func TestGenerateSeatIDs(t *testing.T) {
	got := layout.GenerateSeatIDs(45, 20)
	if got[0] != "A1" || got[19] != "A20" || got[20] != "B1" || got[44] != "C5" || len(got) != 45 {
		t.Fatalf("unexpected ids: %v", got)
	}
	if r := layout.GenerateSeatIDs(27*20, 20); r[len(r)-1] != "AA20" {
		t.Fatalf("row 27 label: %s", r[len(r)-1])
	}
}

func TestUpsertGetApplyCancel(t *testing.T) {
	pool := dbtest.Pool(t)
	st := layout.New(pool)
	ctx := context.Background()
	snap := layout.ShowSnapshot{ShowID: "s-lay", ShowVersion: 2, Status: "OPEN", Hot: true, LayoutVersion: 1, SeatIDs: []string{"A1", "A2"}}

	if _, err := st.Get(ctx, "s-lay"); !errors.Is(err, layout.ErrNotFound) {
		t.Fatalf("want ErrNotFound, got %v", err)
	}
	if err := inTx(t, pool, func(tx pgx.Tx) error { return st.Upsert(ctx, tx, snap) }); err != nil {
		t.Fatal(err)
	}
	got, err := st.Get(ctx, "s-lay")
	if err != nil || !reflect.DeepEqual(got, snap) {
		t.Fatalf("got %+v err=%v", got, err)
	}

	cases := []struct {
		name    string
		version int64
		applied bool
	}{{"older ignored", 1, false}, {"equal ignored", 2, false}, {"newer applied", 3, true}}
	for _, c := range cases {
		s := snap
		s.ShowVersion, s.SeatIDs = c.version, []string{"A1", "A2", "A3"}
		var applied bool
		if err := inTx(t, pool, func(tx pgx.Tx) (e error) { applied, e = st.Apply(ctx, tx, s); return }); err != nil {
			t.Fatal(c.name, err)
		}
		if applied != c.applied {
			t.Fatalf("%s: applied=%v", c.name, applied)
		}
	}

	if err := inTx(t, pool, func(tx pgx.Tx) error { return st.Cancel(ctx, tx, "s-lay", 1) }); err != nil {
		t.Fatal(err)
	}
	got, _ = st.Get(ctx, "s-lay")
	if got.Status != "CANCELLED" || got.ShowVersion != 3 {
		t.Fatalf("cancel must keep max version: %+v", got)
	}

	// cancel is terminal: a strictly higher upsert must not reopen the show
	s := snap
	s.ShowVersion = 9
	var applied bool
	if err := inTx(t, pool, func(tx pgx.Tx) (e error) { applied, e = st.Apply(ctx, tx, s); return }); err != nil {
		t.Fatal(err)
	}
	got, _ = st.Get(ctx, "s-lay")
	if applied || got.Status != "CANCELLED" || got.ShowVersion != 9 {
		t.Fatalf("higher upsert after cancel: applied=%v %+v", applied, got)
	}

	// cancel of an unseen show creates a CANCELLED row without layout
	if err := inTx(t, pool, func(tx pgx.Tx) error { return st.Cancel(ctx, tx, "s-unseen", 7) }); err != nil {
		t.Fatal(err)
	}
	got, err = st.Get(ctx, "s-unseen")
	if err != nil || got.Status != "CANCELLED" || got.ShowVersion != 7 || len(got.SeatIDs) != 0 {
		t.Fatalf("unseen cancel: %+v err=%v", got, err)
	}
}

func TestConcurrentFirstApply(t *testing.T) {
	pool := dbtest.Pool(t)
	st := layout.New(pool)
	ctx := context.Background()
	var wg sync.WaitGroup
	for v := int64(1); v <= 8; v++ {
		wg.Add(1)
		go func(v int64) {
			defer wg.Done()
			s := layout.ShowSnapshot{ShowID: "s-race", ShowVersion: v, Status: "OPEN", LayoutVersion: v, SeatIDs: []string{"A1"}}
			if err := inTx(t, pool, func(tx pgx.Tx) error { _, e := st.Apply(ctx, tx, s); return e }); err != nil {
				t.Error(err)
			}
		}(v)
	}
	wg.Wait()
	got, err := st.Get(ctx, "s-race")
	if err != nil || got.ShowVersion != 8 {
		t.Fatalf("final version must be max: %+v err=%v", got, err)
	}
}

func TestEnsureLoadedIdempotentAndRestores(t *testing.T) {
	pool := dbtest.Pool(t)
	st := layout.New(pool)
	rdb := redistest.Client(t)
	show := redistest.ShowID(t, rdb)
	gate := redisgate.New(rdb)
	ctx := context.Background()
	seats := layout.GenerateSeatIDs(30, 20)
	snap := layout.ShowSnapshot{ShowID: show, ShowVersion: 1, Status: "OPEN", LayoutVersion: 1, SeatIDs: seats}
	if err := inTx(t, pool, func(tx pgx.Tx) error { return st.Upsert(ctx, tx, snap) }); err != nil {
		t.Fatal(err)
	}
	card := func() int64 { n, _ := rdb.SCard(ctx, "layout:{"+show+"}").Result(); return n }

	if err := st.EnsureLoaded(ctx, gate, show); err != nil || card() != 30 {
		t.Fatalf("first load: err=%v card=%d", err, card())
	}
	// idempotent: must not replace an existing set
	rdb.SRem(ctx, "layout:{"+show+"}", "A1")
	if err := st.EnsureLoaded(ctx, gate, show); err != nil || card() != 29 {
		t.Fatalf("ensure must not overwrite: err=%v card=%d", err, card())
	}
	// restores after the layout key vanished (Redis wipe of this key)
	rdb.Del(ctx, "layout:{"+show+"}")
	if err := st.EnsureLoaded(ctx, gate, show); err != nil || card() != 30 {
		t.Fatalf("restore: err=%v card=%d", err, card())
	}
	// concurrent ensure after a wipe: never a partial set, no temp keys left
	rdb.Del(ctx, "layout:{"+show+"}")
	var wg sync.WaitGroup
	for i := 0; i < 8; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			if err := st.EnsureLoaded(ctx, gate, show); err != nil {
				t.Error(err)
			}
		}()
	}
	wg.Wait()
	if card() != 30 {
		t.Fatalf("concurrent ensure card=%d", card())
	}
	if keys := redistest.KeysOf(t, rdb, show); len(keys) != 1 {
		t.Fatalf("leftover keys: %v", keys)
	}
	if err := st.EnsureLoaded(ctx, gate, "missing-show-xyz"); !errors.Is(err, layout.ErrNotFound) {
		t.Fatalf("unknown show: %v", err)
	}
}

func TestStateIsLightViewOfShowState(t *testing.T) {
	pool := dbtest.Pool(t)
	st := layout.New(pool)
	ctx := context.Background()
	if _, err := st.State(ctx, "s-state"); !errors.Is(err, layout.ErrNotFound) {
		t.Fatalf("want ErrNotFound, got %v", err)
	}
	snap := layout.ShowSnapshot{ShowID: "s-state", ShowVersion: 4, Status: "OPEN", Hot: true, LayoutVersion: 1, SeatIDs: []string{"A1"}}
	if err := inTx(t, pool, func(tx pgx.Tx) error { return st.Upsert(ctx, tx, snap) }); err != nil {
		t.Fatal(err)
	}
	got, err := st.State(ctx, "s-state")
	if err != nil || got != (layout.ShowState{ShowID: "s-state", ShowVersion: 4, Status: "OPEN", Hot: true}) {
		t.Fatalf("got %+v err=%v", got, err)
	}
}
