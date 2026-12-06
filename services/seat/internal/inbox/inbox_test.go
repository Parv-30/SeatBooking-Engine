//go:build integration

package inbox_test

import (
	"context"
	"errors"
	"sync"
	"sync/atomic"
	"testing"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"

	"seatflow/services/seat/internal/db/dbtest"
	"seatflow/services/seat/internal/inbox"
)

func countInbox(t *testing.T, pool interface {
	QueryRow(context.Context, string, ...any) pgx.Row
}, id uuid.UUID) int {
	t.Helper()
	var n int
	if err := pool.QueryRow(context.Background(), `SELECT count(*) FROM processed_event WHERE event_id=$1`, id).Scan(&n); err != nil {
		t.Fatal(err)
	}
	return n
}

func TestDoRunsOnce(t *testing.T) {
	pool := dbtest.Pool(t)
	ctx := context.Background()
	id := uuid.New()
	runs := 0
	for i, wantProcessed := range []bool{true, false, false} {
		processed, err := inbox.Do(ctx, pool, "c", id, func(pgx.Tx) error { runs++; return nil })
		if err != nil || processed != wantProcessed {
			t.Fatalf("call %d: processed=%v err=%v", i, processed, err)
		}
	}
	if runs != 1 {
		t.Fatalf("fn ran %d times, want 1", runs)
	}
}

func TestDoRollsBackOnError(t *testing.T) {
	pool := dbtest.Pool(t)
	ctx := context.Background()
	id := uuid.New()
	boom := errors.New("boom")
	processed, err := inbox.Do(ctx, pool, "c", id, func(tx pgx.Tx) error {
		if _, e := tx.Exec(ctx, `INSERT INTO booking_hold_flag (booking_id, payment_unknown) VALUES ('b1', true)`); e != nil {
			return e
		}
		return boom
	})
	if !errors.Is(err, boom) || processed {
		t.Fatalf("processed=%v err=%v", processed, err)
	}
	if n := countInbox(t, pool, id); n != 0 {
		t.Fatalf("inbox row survived rollback: %d", n)
	}
	var flags int
	_ = pool.QueryRow(ctx, `SELECT count(*) FROM booking_hold_flag`).Scan(&flags)
	if flags != 0 {
		t.Fatal("business change survived rollback")
	}
	// retry runs fn again and now commits both
	processed, err = inbox.Do(ctx, pool, "c", id, func(tx pgx.Tx) error {
		_, e := tx.Exec(ctx, `INSERT INTO booking_hold_flag (booking_id, payment_unknown) VALUES ('b1', true)`)
		return e
	})
	if err != nil || !processed {
		t.Fatalf("retry: processed=%v err=%v", processed, err)
	}
	if n := countInbox(t, pool, id); n != 1 {
		t.Fatalf("inbox rows = %d", n)
	}
}

func TestDoConcurrentSameEventRunsOnce(t *testing.T) {
	pool := dbtest.Pool(t)
	ctx := context.Background()
	id := uuid.New()
	var runs, processedCount int32
	var wg sync.WaitGroup
	for i := 0; i < 16; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			p, err := inbox.Do(ctx, pool, "c", id, func(pgx.Tx) error { atomic.AddInt32(&runs, 1); return nil })
			if err != nil {
				t.Error(err)
			}
			if p {
				atomic.AddInt32(&processedCount, 1)
			}
		}()
	}
	wg.Wait()
	if runs != 1 || processedCount != 1 {
		t.Fatalf("runs=%d processed=%d, want 1/1", runs, processedCount)
	}
}

// Two different consumers of the same event each process it exactly once.
func TestDoDedupesPerConsumer(t *testing.T) {
	pool := dbtest.Pool(t)
	ctx := context.Background()
	id := uuid.New()
	runs := map[string]int{}
	for _, c := range []string{"consumer-a", "consumer-b", "consumer-a", "consumer-b", "consumer-a"} {
		c := c
		if _, err := inbox.Do(ctx, pool, c, id, func(pgx.Tx) error { runs[c]++; return nil }); err != nil {
			t.Fatal(err)
		}
	}
	if runs["consumer-a"] != 1 || runs["consumer-b"] != 1 {
		t.Fatalf("runs per consumer = %v, want 1 each", runs)
	}
	if n := countInbox(t, pool, id); n != 2 {
		t.Fatalf("processed_event rows = %d, want 2 (one per consumer)", n)
	}
}
