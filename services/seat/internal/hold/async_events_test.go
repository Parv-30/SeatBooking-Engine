package hold

import (
	"context"
	"errors"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/prometheus/client_golang/prometheus/testutil"

	"seatflow/services/seat/internal/metrics"
)

func seatHeld(i int) SeatHeld {
	return SeatHeld{ShowID: "show-1", HoldID: "h", UserID: "u", SeatIDs: []string{"A1"}, ExpiresAt: time.Now()}
}

// The hold path must not wait for a blocked (slow or failed) Postgres writer,
// and overflow drops are counted, not blocking.
func TestHoldEventsNeverBlockOnBlockedWriterAndOverflowDrops(t *testing.T) {
	entered, release := make(chan struct{}, 1), make(chan struct{})
	var flushed atomic.Int64
	a := newAsyncEvents(AsyncEventsConfig{Capacity: 5, BatchSize: 2, FlushInterval: time.Millisecond},
		func(_ context.Context, b []queued) error {
			select {
			case entered <- struct{}{}:
			default:
			}
			<-release
			flushed.Add(int64(len(b)))
			return nil
		})
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() { a.Run(ctx); close(done) }()

	a.SeatHeld(ctx, seatHeld(0))
	<-entered // writer is now stuck inside flush

	const sent = 100
	start := time.Now()
	for i := 0; i < sent; i++ {
		if err := a.SeatHeld(ctx, seatHeld(i)); err != nil {
			t.Fatal(err)
		}
	}
	if d := time.Since(start); d > 500*time.Millisecond {
		t.Fatalf("hold path took %v with a blocked writer", d)
	}
	// 1 event in flight in the writer's first batch, up to 5 queued: the rest dropped.
	if got := a.Dropped(); got < int64(sent-5-a.cfg.BatchSize) || got > sent {
		t.Fatalf("dropped = %d, want about %d", got, sent-5)
	}
	dropped := a.Dropped()
	close(release)
	cancel()
	<-done
	if total := flushed.Load() + dropped; total != sent+1 {
		t.Fatalf("flushed %d + dropped %d = %d, want %d (nothing lost silently)", flushed.Load(), dropped, total, sent+1)
	}
}

func TestHoldEventsFlushedAtShutdown(t *testing.T) {
	var mu sync.Mutex
	var got int
	a := newAsyncEvents(AsyncEventsConfig{Capacity: 100, BatchSize: 7, FlushInterval: time.Hour},
		func(_ context.Context, b []queued) error { mu.Lock(); got += len(b); mu.Unlock(); return nil })
	for i := 0; i < 50; i++ {
		a.SeatHeld(context.Background(), seatHeld(i))
	}
	ctx, cancel := context.WithCancel(context.Background())
	cancel() // shutdown already requested before the writer even starts
	a.Run(ctx)
	mu.Lock()
	defer mu.Unlock()
	if got != 50 || a.Dropped() != 0 || a.Failed() != 0 {
		t.Fatalf("flushed %d (dropped %d, failed %d), want all 50", got, a.Dropped(), a.Failed())
	}
}

func TestWriteBatchLockOrderIsByAggregateAndStable(t *testing.T) {
	in := []queued{
		{showID: "show-b", typ: "1"}, {showID: "show-a", typ: "2"}, {showID: "show-b", typ: "3"}, {showID: "show-a", typ: "4"},
	}
	got := sortedByAggregate(in)
	want := []string{"2", "4", "1", "3"}
	for i, it := range got {
		if it.typ != want[i] {
			t.Fatalf("order %v, want %v", got, want)
		}
	}
	if in[0].typ != "1" {
		t.Fatal("the caller's slice was reordered")
	}
}

// Shutdown is bounded by ONE FlushTimeout from cancellation: a stuck in-flight
// batch plus the final drain must not add up to two timeouts.
func TestHoldEventsShutdownBoundedByOneDeadline(t *testing.T) {
	const flushTimeout = 300 * time.Millisecond
	a := newAsyncEvents(AsyncEventsConfig{Capacity: 100, BatchSize: 2, FlushInterval: time.Millisecond, FlushTimeout: flushTimeout},
		func(ctx context.Context, b []queued) error { <-ctx.Done(); return ctx.Err() }) // a Postgres that never answers
	for i := 0; i < 10; i++ {
		a.SeatHeld(context.Background(), seatHeld(i))
	}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() { a.Run(ctx); close(done) }()
	time.Sleep(50 * time.Millisecond) // the writer is stuck inside its first batch
	start := time.Now()
	cancel()
	select {
	case <-done:
	case <-time.After(4 * flushTimeout):
		t.Fatal("shutdown not bounded")
	}
	if d := time.Since(start); d > 2*flushTimeout-50*time.Millisecond {
		t.Fatalf("shutdown took %v, want about one FlushTimeout (%v)", d, flushTimeout)
	}
}

func TestHoldEventsEnqueuedAfterDrainAreCountedDropped(t *testing.T) {
	a := newAsyncEvents(AsyncEventsConfig{Capacity: 10}, func(context.Context, []queued) error { return nil })
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	a.Run(ctx)
	for i := 0; i < 3; i++ {
		_ = a.SeatHeld(context.Background(), seatHeld(i))
	}
	if a.Dropped() != 3 || len(a.q) != 0 {
		t.Fatalf("dropped %d queued %d, want 3 and 0", a.Dropped(), len(a.q))
	}
}

func TestLostHoldEventsAreCounted(t *testing.T) {
	before := testutil.ToFloat64(metrics.HoldEventsLost)
	a := newAsyncEvents(AsyncEventsConfig{Capacity: 1}, func(context.Context, []queued) error { return errors.New("down") })
	_ = a.SeatHeld(context.Background(), seatHeld(0))
	_ = a.SeatHeld(context.Background(), seatHeld(1)) // queue full: dropped
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	a.Run(ctx) // the drain's batch write fails
	if got := testutil.ToFloat64(metrics.HoldEventsLost) - before; got != 2 {
		t.Fatalf("lost %v, want 2", got)
	}
}
