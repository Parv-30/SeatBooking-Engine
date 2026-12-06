package hold

import (
	"context"
	"sync"
	"sync/atomic"
	"testing"
	"time"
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
