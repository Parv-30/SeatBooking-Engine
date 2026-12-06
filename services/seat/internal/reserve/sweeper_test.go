//go:build integration

package reserve_test

import (
	"context"
	"fmt"
	"sync"
	"testing"
	"time"

	"seatflow/services/seat/internal/reserve"
)

// expire moves the booking's reservation into the past.
func (f *fx) expire(booking string, ago time.Duration) {
	f.t.Helper()
	if _, err := f.pool.Exec(context.Background(),
		`UPDATE seat_booking SET reserved_until = now() - ($2::bigint * interval '1 millisecond') WHERE booking_id=$1 AND status='PENDING_PAYMENT'`,
		booking, ago.Milliseconds()); err != nil {
		f.t.Fatal(err)
	}
}

func (f *fx) flagUnknown(booking string, v bool) {
	f.t.Helper()
	if _, err := f.pool.Exec(context.Background(),
		`INSERT INTO booking_hold_flag (booking_id, payment_unknown) VALUES ($1,$2)
		 ON CONFLICT (booking_id) DO UPDATE SET payment_unknown=$2`, booking, v); err != nil {
		f.t.Fatal(err)
	}
}

func TestSweepExpiresRowsAndCleansRedis(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	h, bk, res := f.reserveFor("u1", "A1", "A2")
	_, bkLive, _ := f.reserveFor("u2", "B1") // not expired: untouched
	f.expire(bk, time.Minute)

	got, err := f.newSweeper().Sweep(ctx)
	if err != nil || got.Bookings != 1 || got.Seats != 2 {
		t.Fatalf("sweep: %+v %v", got, err)
	}
	if f.rowsOf(bk) != 0 || f.hist(bk, "EXPIRED") != 2 || f.hist(bk, "RELEASED") != 0 {
		t.Fatalf("rows=%d expired=%d", f.rowsOf(bk), f.hist(bk, "EXPIRED"))
	}
	evs := f.outboxEvents("SeatsExpired")
	if len(evs) != 1 {
		t.Fatalf("SeatsExpired events = %d", len(evs))
	}
	if evs[0].Actor.Role != "system" {
		t.Fatalf("SeatsExpired actor role = %q, want system", evs[0].Actor.Role)
	}
	if p := payloadOf(t, evs[0]); p.BookingID != bk || len(p.Seats) != 2 || p.ShowID != f.show {
		t.Fatalf("payload %+v", p)
	}
	if f.rowsOf(bkLive) != 1 {
		t.Fatal("an unexpired reservation was swept")
	}
	// Redis: the expired hold's keys, holdrec and uhold are gone at once.
	for s, st := range f.states("A1", "A2") {
		if st != "FREE" {
			t.Fatalf("seat %s still held in Redis after expiry: %s", s, st)
		}
	}
	if f.rdb.Exists(ctx, "holdrec:{"+f.show+"}:"+h.id, "uhold:{"+f.show+"}:u1").Val() != 0 {
		t.Fatal("expired hold records survived")
	}
	if _, r := f.hold("u1", "A1"); !r.OK {
		t.Fatalf("u1 cannot hold again right after expiry: %+v", r)
	}
	// A late Confirm for the swept reservation is LOST (Booking refunds 100%).
	_, err = f.svc.Confirm(ctx, bk, res.Seats)
	f.wantCode(err, 409, "RESERVATION_LOST")
	// And a replay of the sweep is a no-op.
	if again, err := f.newSweeper().Sweep(ctx); err != nil || again.Seats != 0 {
		t.Fatalf("second sweep: %+v %v", again, err)
	}
	f.assertGapless()
}

func TestTwoSweepersNeverDoubleRelease(t *testing.T) {
	f := newFX(t, 120)
	ctx := context.Background()
	var bookings []string
	for i := 0; i < 40; i++ {
		_, bk, _ := f.reserveFor(fmt.Sprintf("u%d", i), f.seats[2*i], f.seats[2*i+1])
		f.expire(bk, time.Minute)
		bookings = append(bookings, bk)
	}
	var wg sync.WaitGroup
	for i := 0; i < 4; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			sw := f.newSweeper()
			for pass := 0; pass < 3; pass++ {
				if _, err := sw.Sweep(ctx); err != nil {
					t.Errorf("sweep: %v", err)
				}
			}
		}()
	}
	wg.Wait()
	if n := f.q1(`SELECT count(*) FROM seat_booking`); n != 0 {
		t.Fatalf("%d rows left", n)
	}
	// Exactly one EXPIRED history row per seat, exactly one SeatsExpired per booking.
	if n := f.q1(`SELECT count(*) FROM seat_hold_history WHERE transition='EXPIRED'`); n != 80 {
		t.Fatalf("EXPIRED history rows = %d, want 80", n)
	}
	if n := f.q1(`SELECT count(*) FROM (SELECT show_id, seat_id, ownership_version FROM seat_hold_history WHERE transition='EXPIRED' GROUP BY 1,2,3 HAVING count(*) > 1) d`); n != 0 {
		t.Fatalf("%d seats have duplicate EXPIRED rows", n)
	}
	if got := len(f.outboxEvents("SeatsExpired")); got != 40 {
		t.Fatalf("SeatsExpired events = %d, want 40", got)
	}
	f.assertGapless()
	_ = bookings
}

func TestSweepSkipsPaymentUnknownUntilHardCap(t *testing.T) {
	f := newFX(t, 30) // HardCap 15 minutes
	ctx := context.Background()
	_, bkUnknown, _ := f.reserveFor("u1", "A1")
	_, bkNormal, _ := f.reserveFor("u2", "B1")
	f.flagUnknown(bkUnknown, true)
	f.expire(bkUnknown, time.Minute) // expired, but within the grace
	f.expire(bkNormal, time.Minute)

	got, err := f.newSweeper().Sweep(ctx)
	if err != nil || got.Bookings != 1 {
		t.Fatalf("sweep: %+v %v", got, err)
	}
	if f.rowsOf(bkUnknown) != 1 || f.rowsOf(bkNormal) != 0 {
		t.Fatalf("unknown=%d normal=%d", f.rowsOf(bkUnknown), f.rowsOf(bkNormal))
	}
	// Past reserved_until + hard cap it is released.
	f.expire(bkUnknown, 16*time.Minute)
	if got, err := f.newSweeper().Sweep(ctx); err != nil || got.Bookings != 1 {
		t.Fatalf("sweep after cap: %+v %v", got, err)
	}
	if f.rowsOf(bkUnknown) != 0 || f.hist(bkUnknown, "EXPIRED") != 1 {
		t.Fatal("payment-unknown reservation not released after the hard cap")
	}
	// Resolved flag: swept like any other.
	_, bk3, _ := f.reserveFor("u3", "A5")
	f.flagUnknown(bk3, true)
	f.expire(bk3, time.Minute)
	if _, err := f.newSweeper().Sweep(ctx); err != nil || f.rowsOf(bk3) != 1 {
		t.Fatal("flagged row swept early")
	}
	f.flagUnknown(bk3, false)
	if _, err := f.newSweeper().Sweep(ctx); err != nil || f.rowsOf(bk3) != 0 {
		t.Fatal("resolved reservation not swept")
	}
}

// Held-back rows must not occupy the batch and starve expired reservations.
func TestHeldBackRowsDoNotStarveTheBatch(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	for i := 0; i < 230; i++ {
		bk := fmt.Sprintf("held-%d", i)
		f.insertOwned(fmt.Sprintf("Z%d", i), bk, "PENDING_PAYMENT", -2) // expired 2 min ago, oldest first
		f.flagUnknown(bk, true)
	}
	_, bk, _ := f.reserveFor("u1", "A1")
	f.expire(bk, 30*time.Second)
	got, err := f.newSweeper().Sweep(ctx)
	if err != nil || got.Bookings != 1 || f.rowsOf(bk) != 0 {
		t.Fatalf("a genuinely expired reservation was starved by held-back rows: %+v %v", got, err)
	}
	if n := f.q1(`SELECT count(*) FROM seat_booking WHERE booking_id LIKE 'held-%'`); n != 230 {
		t.Fatalf("held-back rows swept: %d left", n)
	}
}

func TestSweepNeverTouchesConfirmedRows(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	_, bk, res := f.reserveFor("u1", "A1", "A2")
	if _, err := f.svc.Confirm(ctx, bk, res.Seats); err != nil {
		t.Fatal(err)
	}
	// Even a CONFIRMED row with a (corrupt) past reserved_until is never swept.
	f.insertOwned("C1", "legacy-confirmed", "CONFIRMED", -30)
	if got, err := f.newSweeper().Sweep(ctx); err != nil || got.Seats != 0 {
		t.Fatalf("sweep touched confirmed rows: %+v %v", got, err)
	}
	if n := f.q1(`SELECT count(*) FROM seat_booking WHERE status='CONFIRMED'`); n != 3 {
		t.Fatalf("confirmed rows = %d, want 3", n)
	}
	if f.hist(bk, "EXPIRED") != 0 {
		t.Fatal("history EXPIRED written for a confirmed booking")
	}
}

// Rows the Redis rebuild marked with the 1 s floor are released by the sweeper
// and their markers cleared.
func TestSweepReleasesRowsTheRebuildMarkedWithTheFloor(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	_, bk, _ := f.reserveFor("u1", "A1")
	f.expire(bk, time.Minute)
	f.wipeRedis()
	f.bump("sweep-floor-run")
	if err := f.rec.RebuildRedis(ctx, f.show); err != nil {
		t.Fatal(err)
	}
	if m, ok := f.marker("A1"); !ok || m != "booking:"+bk {
		t.Fatalf("rebuild marker %q %v", m, ok)
	}
	if ttl := f.rdb.PTTL(ctx, f.seatKey("A1")).Val(); ttl <= 0 || ttl > 1500*time.Millisecond {
		t.Fatalf("floor TTL = %v", ttl)
	}
	if got, err := f.newSweeper().Sweep(ctx); err != nil || got.Seats != 1 {
		t.Fatalf("sweep: %+v %v", got, err)
	}
	if st := f.states("A1")["A1"]; st != "FREE" {
		t.Fatalf("floor marker survived the sweep: %s", st)
	}
	if f.hist(bk, "EXPIRED") != 1 {
		t.Fatal("no EXPIRED history")
	}
}

// A row another transaction holds locked (a confirm or release in flight, or
// another sweeper) is skipped, never waited on, and released on a later pass.
// A booking with ONE row locked elsewhere is not expired partially: nothing of
// it is released (and no partial event written) until all its rows are free.
func TestSweepNeverExpiresASubsetOfABooking(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	_, bk, res := f.reserveFor("u1", "A1", "A2")
	f.expire(bk, time.Minute)
	tx, err := f.pool.Begin(ctx)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = tx.Rollback(context.Background()) })
	if _, err := tx.Exec(ctx, `SELECT 1 FROM seat_booking WHERE booking_id=$1 AND seat_id=$2 FOR UPDATE`, bk, res.Seats[1].SeatID); err != nil {
		t.Fatal(err)
	}
	if got, err := f.newSweeper().Sweep(ctx); err != nil || got.Seats != 0 {
		t.Fatalf("sweep with one row locked: %+v %v", got, err)
	}
	if f.rowsOf(bk) != 2 || len(f.outboxEvents("SeatsExpired")) != 0 {
		t.Fatal("a subset of the booking was expired")
	}
	_ = tx.Rollback(ctx)
	if got, err := f.newSweeper().Sweep(ctx); err != nil || got.Seats != 2 {
		t.Fatalf("sweep after unlock: %+v %v", got, err)
	}
	if len(f.outboxEvents("SeatsExpired")) != 1 {
		t.Fatal("expected one SeatsExpired for the whole booking")
	}
}

func TestSweepSkipsLockedRows(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	_, bk, _ := f.reserveFor("u1", "A1")
	f.expire(bk, time.Minute)
	tx, err := f.pool.Begin(ctx)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = tx.Rollback(context.Background()) }) // never leave the lock held if the test fails
	if _, err := tx.Exec(ctx, `SELECT 1 FROM seat_booking WHERE booking_id=$1 FOR UPDATE`, bk); err != nil {
		t.Fatal(err)
	}
	done := make(chan error, 1)
	go func() { _, err := f.newSweeper().Sweep(ctx); done <- err }()
	select {
	case err := <-done:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("sweeper blocked on a locked row (must SKIP LOCKED)")
	}
	if f.rowsOf(bk) != 1 {
		t.Fatal("locked row was deleted")
	}
	_ = tx.Rollback(ctx)
	if got, err := f.newSweeper().Sweep(ctx); err != nil || got.Seats != 1 {
		t.Fatalf("later sweep: %+v %v", got, err)
	}
}

// Confirm and sweeper race on an expired reservation: one wins, consistently.
func TestConfirmSweeperRaceIsConsistent(t *testing.T) {
	f := newFX(t, 60)
	ctx := context.Background()
	for i := 0; i < 20; i++ {
		_, bk, res := f.reserveFor("race-u", f.seats[2*i], f.seats[2*i+1])
		f.expire(bk, time.Second)
		var cerr error
		var wg sync.WaitGroup
		wg.Add(2)
		go func() { defer wg.Done(); _, cerr = f.svc.Confirm(ctx, bk, res.Seats) }()
		go func() {
			defer wg.Done()
			if _, err := f.newSweeper().Sweep(ctx); err != nil {
				t.Errorf("sweep: %v", err)
			}
		}()
		wg.Wait()
		switch {
		case cerr == nil:
			if f.q1(`SELECT count(*) FROM seat_booking WHERE booking_id=$1 AND status='CONFIRMED'`, bk) != 2 || f.hist(bk, "EXPIRED") != 0 {
				t.Fatalf("iteration %d: confirm won but state is inconsistent", i)
			}
		default:
			f.wantCode(cerr, 409, "RESERVATION_LOST")
			if f.rowsOf(bk) != 0 || f.hist(bk, "EXPIRED") != 2 || f.hist(bk, "CONFIRMED") != 0 {
				t.Fatalf("iteration %d: sweeper won but state is inconsistent (rows=%d)", i, f.rowsOf(bk))
			}
		}
	}
	f.assertGapless()
}

func TestSweeperRunStopsOnCancelAndSweepsPeriodically(t *testing.T) {
	f := newFX(t, 30)
	_, bk, _ := f.reserveFor("u1", "A1")
	f.expire(bk, time.Minute)
	ctx, cancel := context.WithCancel(context.Background())
	sw := reserve.NewSweeper(f.svc, reserve.SweeperConfig{Interval: 30 * time.Millisecond})
	done := make(chan struct{})
	go func() { sw.Run(ctx); close(done) }()
	deadline := time.Now().Add(5 * time.Second)
	for f.rowsOf(bk) != 0 {
		if time.Now().After(deadline) {
			t.Fatal("Run did not sweep")
		}
		time.Sleep(20 * time.Millisecond)
	}
	cancel()
	select {
	case <-done:
	case <-time.After(3 * time.Second):
		t.Fatal("Run did not stop after cancel")
	}
}

// --- payment-unknown Redis TTL extension (the reserved_until grace) ---

func TestExtendReservationExtendsRedisTTLToHardCap(t *testing.T) {
	f := newFX(t, 30) // HardCap 15 min, reservation deadline 10 min
	ctx := context.Background()
	_, bk, _ := f.reserveFor("u1", "A1", "A2")

	// Not flagged: nothing to extend.
	if err := f.svc.ExtendReservation(ctx, bk); err != nil {
		t.Fatal(err)
	}
	if ttl := f.rdb.PTTL(ctx, f.seatKey("A1")).Val(); ttl > 10*time.Minute+5*time.Second {
		t.Fatalf("unflagged reservation extended: %v", ttl)
	}
	f.flagUnknown(bk, true)
	if err := f.svc.ExtendReservation(ctx, bk); err != nil {
		t.Fatal(err)
	}
	for _, s := range []string{"A1", "A2"} {
		ttl := f.rdb.PTTL(ctx, f.seatKey(s)).Val()
		if ttl < 24*time.Minute || ttl > 25*time.Minute+5*time.Second { // reserved_until (10m) + cap (15m)
			t.Fatalf("seat %s TTL = %v, want ~25m", s, ttl)
		}
		if m, ok := f.marker(s); !ok || m != "booking:"+bk {
			t.Fatalf("seat %s marker %q", s, m)
		}
	}
	// Idempotent.
	if err := f.svc.ExtendReservation(ctx, bk); err != nil {
		t.Fatal(err)
	}
}

// After reserved_until the Redis keys have expired but Postgres still holds the
// seats (payment unknown): the extension must put the marker back.
func TestExtendReservationRestoresExpiredKeysWhilePaymentUnknown(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	_, bk, _ := f.reserveFor("u1", "A1")
	f.expire(bk, 2*time.Minute)
	f.rdb.Del(ctx, f.seatKey("A1")) // the key expired in Redis
	if st := f.states("A1")["A1"]; st != "FREE" {
		t.Fatalf("setup: %s", st)
	}
	f.flagUnknown(bk, true)
	if err := f.svc.ExtendReservation(ctx, bk); err != nil {
		t.Fatal(err)
	}
	ttl := f.rdb.PTTL(ctx, f.seatKey("A1")).Val()
	if ttl < 12*time.Minute || ttl > 13*time.Minute+5*time.Second { // cap 15m - 2m elapsed
		t.Fatalf("TTL = %v, want ~13m", ttl)
	}
	// Past the cap there is nothing to extend (the sweeper releases it).
	f.expire(bk, 16*time.Minute)
	f.rdb.Del(ctx, f.seatKey("A1"))
	if err := f.svc.ExtendReservation(ctx, bk); err != nil {
		t.Fatal(err)
	}
	if st := f.states("A1")["A1"]; st != "FREE" {
		t.Fatalf("marker written past the hard cap: %s", st)
	}
}

// A rebuild must keep a payment-unknown reservation's marker alive for the grace.
func TestRebuildHonoursPaymentUnknownGrace(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	f.rec.HardCap = f.cfg.HardCap
	_, bk, _ := f.reserveFor("u1", "A1")
	_, bk2, _ := f.reserveFor("u2", "B1")
	f.expire(bk, time.Minute)
	f.expire(bk2, time.Minute)
	f.flagUnknown(bk, true)
	f.wipeRedis()
	f.bump("grace-rebuild-run")
	if err := f.rec.RebuildRedis(ctx, f.show); err != nil {
		t.Fatal(err)
	}
	if ttl := f.rdb.PTTL(ctx, f.seatKey("A1")).Val(); ttl < 13*time.Minute {
		t.Fatalf("payment-unknown seat marker TTL = %v, want ~14m", ttl)
	}
	if ttl := f.rdb.PTTL(ctx, f.seatKey("B1")).Val(); ttl <= 0 || ttl > 1500*time.Millisecond {
		t.Fatalf("normal expired seat gets the floor, got %v", ttl)
	}
}
