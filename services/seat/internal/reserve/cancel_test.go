//go:build integration

package reserve_test

import (
	"context"
	"testing"
	"time"

	"seatflow/services/seat/internal/reserve"
)

// The caller of POST /internal/v1/reservations (Booking, 3.5 s timeout) can hang up while
// Seat is between ToReserving and the end of the Postgres transaction. Once the hold is
// RESERVING the handoff belongs to Seat: it must finish (commit, then RESERVED) whether or
// not anyone still listens. Before this was so, the request context cancelled COMMIT
// ("context already done"), the answer was "outcome unknown", and the hold stayed RESERVING
// with only the 10 s RESERVING_TTL: when Booking's backed-off retry came later the hold was
// gone (HOLD_INVALID), and the seat had been free for other users in between.
func TestCallerHangingUpMidReserveDoesNotAbandonTheHandoff(t *testing.T) {
	f := newFX(t, 30)
	ctx, hangUp := context.WithCancel(context.Background())
	defer hangUp()
	h := f.mustHold("u1", "A1", "A2")
	f.svc.Hooks.BeforeCommit = func(context.Context) error {
		hangUp() // the client gives up just before COMMIT
		return nil
	}
	bk := newBooking()
	res, err := f.svc.Reserve(ctx, f.req(h, bk))
	if err != nil {
		t.Fatalf("the handoff must complete after the caller left: %v", err)
	}
	if f.rowsOf(bk) != 2 || len(res.Seats) != 2 {
		t.Fatalf("rows %d, seats %d, want 2 and 2", f.rowsOf(bk), len(res.Seats))
	}
	if st := f.rdb.HGet(context.Background(), f.recKey(h), "state").Val(); st != "RESERVED" {
		t.Fatalf("hold state %q, want RESERVED", st)
	}
	for _, s := range h.seats {
		if ttl := f.rdb.PTTL(context.Background(), f.seatKey(s)).Val(); ttl < 9*time.Minute {
			t.Fatalf("seat %s expires in %v, want the reservation deadline", s, ttl)
		}
	}
}

// The seat must never become holdable by someone else because the caller hung up: with a
// short RESERVING_TTL (the backstop that used to free the seat), a second user is still
// refused after the TTL has lapsed.
func TestSeatStaysTakenWhenTheCallerHangsUp(t *testing.T) {
	f := newFX(t, 30, func(c *reserve.Config) { c.ReservingTTL = 300 * time.Millisecond })
	ctx, hangUp := context.WithCancel(context.Background())
	defer hangUp()
	h := f.mustHold("u1", "B1")
	f.svc.Hooks.BeforeCommit = func(context.Context) error {
		hangUp()
		return nil
	}
	bk := newBooking()
	_, _ = f.svc.Reserve(ctx, f.req(h, bk)) // the outcome for the caller is not the point here
	committed := f.rowsOf(bk) == 1
	time.Sleep(700 * time.Millisecond) // past the RESERVING TTL
	_, res := f.hold("u2", "B1")
	if res.OK {
		t.Fatalf("u2 got a hold on B1 although the seat is reserved or must stay held (rows committed: %v)", committed)
	}
	if res.Err != "SEAT_HELD" {
		t.Fatalf("hold refused with %q, want SEAT_HELD", res.Err)
	}
	if !committed {
		t.Fatal("the reservation was not committed although Seat had already moved the hold to RESERVING")
	}
}
