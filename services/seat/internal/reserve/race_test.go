//go:build integration

package reserve_test

import (
	"context"
	"errors"
	"fmt"
	"math/rand"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"seatflow/services/seat/internal/layout"
	"seatflow/services/seat/internal/reserve"
)

func subset(rng *rand.Rand, all []string, max int) []string {
	n := 1 + rng.Intn(max)
	p := rng.Perm(len(all))[:n]
	out := make([]string, n)
	for i, ix := range p {
		out[i] = all[ix]
	}
	return out
}

func dedupe(in []string) []string {
	seen := map[string]bool{}
	var out []string
	for _, s := range in {
		if !seen[s] {
			seen[s] = true
			out = append(out, s)
		}
	}
	return out
}

func code(err error) string {
	var e *reserve.Error
	if errors.As(err, &e) {
		return e.Code
	}
	return ""
}

// TestRaceNoDoubleOwnership: 50 goroutines per wave, each with its own hold on a
// random 1-3 seat subset of 30 seats (holds come from the real Redis gate, so
// only non-overlapping holds coexist). Between waves every reservation is
// released (conditional delete) so seats are re-held and re-reserved with new
// ownership versions; the last wave stays. Two extra sources of overlap hit
// Postgres directly: (1) forced-overlap reserves, where a winner's Redis keys
// are wiped and another user re-holds the same seats, and (2) an amnesia
// goroutine that randomly deletes seat keys during the wave (Redis losing data),
// so genuinely overlapping holds race into the unique key.
func TestRaceNoDoubleOwnership(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	const goroutines, waves = 50, 5

	type win struct {
		h   held
		res reserve.Result
	}
	var (
		mu         sync.Mutex
		live       []win // reservations currently owning seats
		totalWins  int
		totalSeats int // seats over all successful reserves ever
		forcedWon  atomic.Int64
		forcedLost atomic.Int64
		conflicts  atomic.Int64
		lostHolds  atomic.Int64
		problems   []string
	)
	problem := func(format string, a ...any) {
		mu.Lock()
		problems = append(problems, fmt.Sprintf(format, a...))
		mu.Unlock()
	}

	for wave := 0; wave < waves; wave++ {
		stopAmnesia := make(chan struct{})
		var amn sync.WaitGroup
		amn.Add(1)
		go func() {
			defer amn.Done()
			rng := rand.New(rand.NewSource(int64(wave)))
			for {
				select {
				case <-stopAmnesia:
					return
				default:
				}
				f.rdb.Del(ctx, f.seatKey(f.seats[rng.Intn(len(f.seats))]), f.seatKey(f.seats[rng.Intn(len(f.seats))]))
				time.Sleep(time.Millisecond)
			}
		}()

		var wg sync.WaitGroup
		for g := 0; g < goroutines; g++ {
			wg.Add(1)
			go func(wave, g int) {
				defer wg.Done()
				rng := rand.New(rand.NewSource(int64(wave*1000 + g)))
				user := fmt.Sprintf("u-%d-%d", wave, g)
				var h held
				got := false
				for attempt := 0; attempt < 6 && !got; attempt++ {
					var r = func() bool {
						hh, res := f.hold(user, subset(rng, f.seats, 3)...)
						if res.OK {
							h = hh
						}
						return res.OK
					}()
					got = r
				}
				if !got {
					return
				}
				if rng.Intn(5) == 0 { // abandon the hold: seats become holdable again
					_, _ = f.gate.Release(ctx, f.show, user, h.id, h.gen)
					return
				}
				bk := newBooking()
				r, err := f.svc.Reserve(ctx, f.req(h, bk))
				switch code(err) {
				case "":
					if err != nil {
						problem("reserve %s: %v", user, err)
						return
					}
				case "SEAT_CONFLICT":
					conflicts.Add(1)
					return
				case "HOLD_INVALID": // the amnesia goroutine deleted one of this hold's keys
					lostHolds.Add(1)
					return
				default:
					problem("reserve %s: %v", user, err)
					return
				}
				mu.Lock()
				live = append(live, win{h, r})
				totalWins++
				totalSeats += len(r.Seats)
				mu.Unlock()

				if rng.Intn(2) == 0 { // forced overlap: Redis forgot these seats, another user re-holds them
					keys := make([]string, 0, len(h.seats))
					for _, s := range h.seats {
						keys = append(keys, f.seatKey(s))
					}
					f.rdb.Del(ctx, keys...)
					want := dedupe(append(append([]string{}, h.seats...), f.seats[rng.Intn(len(f.seats))]))
					h2, r2 := f.hold(user+"-x", want...)
					if !r2.OK {
						return
					}
					_, err := f.svc.Reserve(ctx, f.req(h2, newBooking()))
					var e *reserve.Error
					switch {
					case err == nil:
						// Only legitimate if every wanted seat was free in Postgres, which cannot
						// hold: h.seats are owned by bk. (Counted and reported below.)
						forcedWon.Add(1)
						problem("forced-overlap reserve of %v SUCCEEDED while %s owns %v", want, bk, h.seats)
					case errors.As(err, &e) && e.Code == "SEAT_CONFLICT":
						forcedLost.Add(1)
						got := map[string]bool{}
						for _, s := range e.SeatIDs {
							got[s] = true
						}
						for _, s := range h.seats {
							if !got[s] {
								problem("conflict for %v omitted owned seat %s: %v", want, s, e.SeatIDs)
							}
						}
					case errors.As(err, &e) && e.Code == "HOLD_INVALID":
						lostHolds.Add(1)
					default:
						problem("forced reserve: %v", err)
					}
				}
			}(wave, g)
		}
		wg.Wait()
		close(stopAmnesia)
		amn.Wait()

		if wave < waves-1 { // release everything so the next wave re-holds the same seats
			mu.Lock()
			toRelease := live
			live = nil
			mu.Unlock()
			for _, w := range toRelease {
				f.testRelease(ctx, w.h, w.res)
			}
		}
	}
	for _, p := range problems {
		t.Error(p)
	}
	if totalWins < waves || forcedLost.Load() == 0 || conflicts.Load()+forcedLost.Load() == 0 {
		t.Fatalf("test did not exercise contention: wins=%d forcedLost=%d conflicts=%d", totalWins, forcedLost.Load(), conflicts.Load())
	}
	t.Logf("reserves=%d seats=%d postgresConflicts=%d forcedOverlapLost=%d holdsLostToAmnesia=%d", totalWins, totalSeats, conflicts.Load(), forcedLost.Load(), lostHolds.Load())

	// count(seat_booking) == sum of seats of the successful reserves still owning seats.
	liveSeats := 0
	for _, w := range live {
		liveSeats += len(w.res.Seats)
		for _, s := range w.res.Seats {
			var bk string
			var ver int64
			if err := f.pool.QueryRow(ctx, `SELECT booking_id, ownership_version FROM seat_booking WHERE show_id=$1 AND seat_id=$2`, f.show, s.SeatID).Scan(&bk, &ver); err != nil ||
				bk != w.res.BookingID || ver != s.OwnershipVersion {
				t.Fatalf("seat %s: row (%s,%d) err=%v, want (%s,%d)", s.SeatID, bk, ver, err, w.res.BookingID, s.OwnershipVersion)
			}
		}
	}
	if n := f.q1(`SELECT count(*) FROM seat_booking WHERE show_id=$1`, f.show); int(n) != liveSeats {
		t.Fatalf("count(seat_booking)=%d != sum of successful reserve seats still owned=%d", n, liveSeats)
	}
	if n := f.q1(`SELECT count(*) FROM (SELECT show_id, seat_id FROM seat_booking GROUP BY 1,2 HAVING count(*) > 1) d`); n != 0 {
		t.Fatalf("%d seats have more than one row", n)
	}
	// ownership_version never reused, across every reservation ever made (history).
	if n := f.q1(`SELECT count(*) - count(DISTINCT ownership_version) FROM seat_hold_history WHERE transition='RESERVED'`); n != 0 {
		t.Fatalf("ownership_version reused %d times", n)
	}
	if n := f.q1(`SELECT count(*) FROM seat_booking sb WHERE NOT EXISTS (
		SELECT 1 FROM seat_hold_history h WHERE h.show_id=sb.show_id AND h.seat_id=sb.seat_id AND h.booking_id=sb.booking_id
		  AND h.ownership_version=sb.ownership_version AND h.transition='RESERVED')`); n != 0 {
		t.Fatalf("%d rows without RESERVED history", n)
	}
	if n := f.q1(`SELECT count(*) FROM seat_hold_history WHERE transition='RESERVED'`); int(n) != totalSeats {
		t.Fatalf("RESERVED history rows %d != seats of successful reserves %d", n, totalSeats)
	}
	if n := f.q1(`SELECT count(*) FROM outbox WHERE aggregate_id=$1`, f.show); int(n) != totalWins {
		t.Fatalf("outbox rows %d != successful reserves %d", n, totalWins)
	}
	// aggregateSeq: 1..N, strictly increasing, gapless, in outbox id (commit) order.
	rows, err := f.pool.Query(ctx, `SELECT aggregate_seq FROM outbox WHERE aggregate_id=$1 ORDER BY id`, f.show)
	if err != nil {
		t.Fatal(err)
	}
	defer rows.Close()
	want := int64(1)
	for rows.Next() {
		var s int64
		if err := rows.Scan(&s); err != nil {
			t.Fatal(err)
		}
		if s != want {
			t.Fatalf("aggregateSeq %d at position %d (gap or reorder)", s, want)
		}
		want++
	}
	if int(want-1) != totalWins {
		t.Fatalf("seq count %d != %d", want-1, totalWins)
	}
}

// TestNoDeadlockAmongReserveCatalogAndGenerationBump runs reservations, catalog
// show changes (show_state FOR UPDATE) and generation bumps (redis_generation
// FOR UPDATE) concurrently for a few seconds. The lock order generation ->
// show_state -> rows -> aggregate_seq must keep every transaction deadlock free.
func TestNoDeadlockAmongReserveCatalogAndGenerationBump(t *testing.T) {
	f := newFX(t, 60)
	ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
	defer cancel()
	end := time.Now().Add(3 * time.Second)
	var (
		wg      sync.WaitGroup
		mu      sync.Mutex
		bad     []string
		success atomic.Int64
		tx40P01 atomic.Int64
	)
	note := func(format string, a ...any) { mu.Lock(); bad = append(bad, fmt.Sprintf(format, a...)); mu.Unlock() }
	done := make(chan struct{})
	go func() {
		defer close(done)
		for w := 0; w < 8; w++ {
			wg.Add(1)
			go func(w int) { // reservers
				defer wg.Done()
				rng := rand.New(rand.NewSource(int64(w)))
				for i := 0; time.Now().Before(end); i++ {
					h, r := f.hold(fmt.Sprintf("dl-%d-%d", w, i), subset(rng, f.seats, 3)...)
					if !r.OK {
						time.Sleep(time.Millisecond)
						continue
					}
					res, err := f.svc.Reserve(ctx, f.req(h, newBooking()))
					switch {
					case err == nil:
						success.Add(1)
						f.testRelease(ctx, h, res) // free the seats again so contention continues
					case strings.Contains(err.Error(), "deadlock") || strings.Contains(err.Error(), "40P01"):
						tx40P01.Add(1)
						note("deadlock: %v", err)
					case code(err) == "HOLD_INVALID" || code(err) == "GENERATION_RECOVERING" || code(err) == "SEAT_CONFLICT":
					default:
						note("reserve: %v", err)
					}
				}
			}(w)
		}
		wg.Add(1)
		go func() { // catalog: lock show_state FOR UPDATE (same version) and, rarely, hold it a moment
			defer wg.Done()
			for time.Now().Before(end) {
				tx, err := f.pool.Begin(ctx)
				if err != nil {
					note("catalog begin: %v", err)
					return
				}
				if err := f.store.Upsert(ctx, tx, layout.ShowSnapshot{ShowID: f.show, ShowVersion: showVersion, Status: layout.StatusOpen,
					LayoutVersion: 1, SeatIDs: f.seats}); err != nil {
					_ = tx.Rollback(ctx)
					note("catalog upsert: %v", err)
					return
				}
				time.Sleep(2 * time.Millisecond)
				if err := tx.Commit(ctx); err != nil {
					note("catalog commit: %v", err)
				}
			}
		}()
		wg.Add(1)
		go func() { // generation bumps (Redis "restarts")
			defer wg.Done()
			for i := 0; time.Now().Before(end.Add(-500 * time.Millisecond)); i++ {
				time.Sleep(300 * time.Millisecond)
				f.runID.Store(fmt.Sprintf("dl-run-%d", i))
				if err := f.gen.Check(ctx); err != nil {
					note("gen check: %v", err)
				}
			}
		}()
		wg.Wait()
	}()
	select {
	case <-done:
	case <-time.After(45 * time.Second):
		t.Fatal("deadlock: concurrent reserve / catalog change / generation bump did not finish")
	}
	for _, b := range bad {
		t.Error(b)
	}
	if success.Load() < 20 {
		t.Fatalf("only %d reserves completed; the test did not exercise the locks", success.Load())
	}
	t.Logf("completed reserves=%d deadlocks=%d", success.Load(), tx40P01.Load())
}
