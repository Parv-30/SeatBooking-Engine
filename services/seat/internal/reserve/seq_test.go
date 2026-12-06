//go:build integration

package reserve_test

import (
	"context"
	"fmt"
	"sync"
	"testing"
)

// aggregateSeq must be strictly increasing, gapless and in insert order for one
// show even when many reservations commit concurrently.
func TestConcurrentReservationsGetStrictlyIncreasingAggregateSeq(t *testing.T) {
	const n = 40
	f := newFX(t, n)
	holds := make([]held, n)
	for i := range holds {
		holds[i] = f.mustHold(fmt.Sprintf("seq-user-%d", i), f.seats[i])
	}
	var wg sync.WaitGroup
	errs := make(chan error, n)
	for i := range holds {
		wg.Add(1)
		go func() {
			defer wg.Done()
			if _, err := f.svc.Reserve(context.Background(), f.req(holds[i], newBooking())); err != nil {
				errs <- err
			}
		}()
	}
	wg.Wait()
	close(errs)
	for err := range errs {
		t.Fatal(err)
	}
	if got := len(f.outboxEvents("SeatsReserved")); got != n {
		t.Fatalf("SeatsReserved events = %d, want %d", got, n)
	}
	f.assertGapless() // seq == 1..N in outbox id order, all for this show
}
