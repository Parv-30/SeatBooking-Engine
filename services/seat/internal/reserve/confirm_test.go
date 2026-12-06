//go:build integration

package reserve_test

import (
	"context"
	"errors"
	"net/http"
	"testing"

	"seatflow/services/seat/internal/redisgate"
	"seatflow/services/seat/internal/reserve"
)

func TestConfirmIsIdempotentAndWritesOneEvent(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	_, bk, res := f.reserveFor("u1", "A1", "A2")

	got, err := f.svc.Confirm(ctx, bk, res.Seats)
	if err != nil {
		t.Fatal(err)
	}
	if got.AlreadyConfirmed || len(got.Seats) != 2 {
		t.Fatalf("first confirm: %+v", got)
	}
	if n := f.q1(`SELECT count(*) FROM seat_booking WHERE booking_id=$1 AND status='CONFIRMED' AND reserved_until='infinity'`, bk); n != 2 {
		t.Fatalf("confirmed rows with infinite reserved_until = %d, want 2", n)
	}
	if f.hist(bk, "CONFIRMED") != 2 || len(f.outboxEvents("SeatsConfirmed")) != 1 {
		t.Fatalf("history CONFIRMED=%d events=%d", f.hist(bk, "CONFIRMED"), len(f.outboxEvents("SeatsConfirmed")))
	}
	p := payloadOf(t, f.outboxEvents("SeatsConfirmed")[0])
	if p.BookingID != bk || p.ShowID != f.show || len(p.Seats) != 2 {
		t.Fatalf("payload %+v", p)
	}

	// Replays (sequential and concurrent) are successes and write nothing.
	for i := 0; i < 3; i++ {
		again, err := f.svc.Confirm(ctx, bk, res.Seats)
		if err != nil || !again.AlreadyConfirmed {
			t.Fatalf("replay %d: %+v %v", i, again, err)
		}
	}
	done := make(chan error, 8)
	for i := 0; i < 8; i++ {
		go func() { _, err := f.svc.Confirm(ctx, bk, res.Seats); done <- err }()
	}
	for i := 0; i < 8; i++ {
		if err := <-done; err != nil {
			t.Fatalf("concurrent replay: %v", err)
		}
	}
	if f.hist(bk, "CONFIRMED") != 2 || len(f.outboxEvents("SeatsConfirmed")) != 1 {
		t.Fatalf("replay wrote extra: history=%d events=%d", f.hist(bk, "CONFIRMED"), len(f.outboxEvents("SeatsConfirmed")))
	}
	f.assertGapless()
}

func TestConcurrentFirstConfirmsWriteExactlyOneEvent(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	_, bk, res := f.reserveFor("u1", "A1", "A2", "A3")
	done := make(chan error, 12)
	for i := 0; i < 12; i++ {
		go func() { _, err := f.svc.Confirm(ctx, bk, res.Seats); done <- err }()
	}
	for i := 0; i < 12; i++ {
		if err := <-done; err != nil {
			t.Fatalf("concurrent confirm: %v", err)
		}
	}
	if len(f.outboxEvents("SeatsConfirmed")) != 1 || f.hist(bk, "CONFIRMED") != 3 {
		t.Fatalf("events=%d history=%d", len(f.outboxEvents("SeatsConfirmed")), f.hist(bk, "CONFIRMED"))
	}
	f.assertGapless()
}

func TestConfirmLeavesRedisPersistentAndFreesTheHold(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	h, bk, res := f.reserveFor("u1", "A1", "A2")
	if _, err := f.svc.Confirm(ctx, bk, res.Seats); err != nil {
		t.Fatal(err)
	}
	for _, s := range []string{"A1", "A2"} {
		if ttl := f.rdb.PTTL(ctx, f.seatKey(s)).Val(); ttl != -1 {
			t.Fatalf("confirmed seat %s must not expire in Redis, PTTL=%v", s, ttl)
		}
		if m, ok := f.marker(s); !ok || m != "booking:"+bk {
			t.Fatalf("seat %s marker %q ok=%v", s, m, ok)
		}
	}
	if f.rdb.Exists(ctx, "holdrec:{"+f.show+"}:"+h.id, "uhold:{"+f.show+"}:u1").Val() != 0 {
		t.Fatal("the consumed hold's records must be gone (they would block u1's next hold)")
	}
	// u1 can hold other seats right away; the confirmed ones stay taken.
	if _, r := f.hold("u1", "B1"); !r.OK {
		t.Fatalf("u1 cannot hold again after confirm: %+v", r)
	}
	if _, r := f.hold("u2", "A1"); r.OK || r.Err != "SEAT_HELD" {
		t.Fatalf("confirmed seat must be refused: %+v", r)
	}
	if n := f.q1(`SELECT count(*) FROM redis_repair`); n != 0 {
		t.Fatalf("repair row left after a successful Redis step: %d", n)
	}
	// Even if the rebuild runs later, the key stays persistent.
	f.wipeRedis()
	f.bump("confirm-test-bump")
	if err := f.rec.RebuildRedis(ctx, f.show); err != nil {
		t.Fatal(err)
	}
	if ttl := f.rdb.PTTL(ctx, f.seatKey("A1")).Val(); ttl != -1 {
		t.Fatalf("rebuilt confirmed seat must not expire, PTTL=%v", ttl)
	}
}

func TestConfirmLostWhenRowsAreGone(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	h, bk, res := f.reserveFor("u1", "A1", "A2")
	f.testRelease(ctx, h, res)
	_, err := f.svc.Confirm(ctx, bk, res.Seats)
	f.wantCode(err, http.StatusConflict, "RESERVATION_LOST")
	// Never reserved at all.
	_, err = f.svc.Confirm(ctx, "bk-never", []reserve.Seat{{SeatID: "A1", OwnershipVersion: 1}})
	f.wantCode(err, http.StatusConflict, "RESERVATION_LOST")
	if len(f.outboxEvents("SeatsConfirmed")) != 0 || f.hist(bk, "CONFIRMED") != 0 {
		t.Fatal("a lost confirm wrote events/history")
	}
}

func TestConfirmReplayAfterReleaseIsLost(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	h, bk, res := f.reserveFor("u1", "A1")
	if _, err := f.svc.Confirm(ctx, bk, res.Seats); err != nil {
		t.Fatal(err)
	}
	f.testRelease(ctx, h, res) // cancel flow removed the confirmed row
	_, err := f.svc.Confirm(ctx, bk, res.Seats)
	f.wantCode(err, http.StatusConflict, "RESERVATION_LOST")
}

func TestConfirmWrongVersionIsAllOrNothing(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	_, bk, res := f.reserveFor("u1", "A1", "A2")
	bad := []reserve.Seat{res.Seats[0], {SeatID: res.Seats[1].SeatID, OwnershipVersion: res.Seats[1].OwnershipVersion + 1000}}
	_, err := f.svc.Confirm(ctx, bk, bad)
	f.wantCode(err, http.StatusConflict, "RESERVATION_LOST")
	if n := f.q1(`SELECT count(*) FROM seat_booking WHERE booking_id=$1 AND status='PENDING_PAYMENT'`, bk); n != 2 {
		t.Fatalf("a failed confirm confirmed %d of 2 seats partially", 2-n)
	}
	if len(f.outboxEvents("SeatsConfirmed")) != 0 || f.hist(bk, "CONFIRMED") != 0 {
		t.Fatal("failed confirm wrote events/history")
	}
	// A seat id paired with another seat's (valid) version is also rejected.
	swapped := []reserve.Seat{{SeatID: res.Seats[0].SeatID, OwnershipVersion: res.Seats[1].OwnershipVersion},
		{SeatID: res.Seats[1].SeatID, OwnershipVersion: res.Seats[0].OwnershipVersion}}
	_, err = f.svc.Confirm(ctx, bk, swapped)
	f.wantCode(err, http.StatusConflict, "RESERVATION_LOST")
}

func TestConfirmMustCoverEveryRowOfTheBooking(t *testing.T) {
	f := newFX(t, 30)
	_, bk, res := f.reserveFor("u1", "A1", "A2")
	_, err := f.svc.Confirm(context.Background(), bk, res.Seats[:1])
	f.wantCode(err, http.StatusBadRequest, "VALIDATION_ERROR")
	if n := f.q1(`SELECT count(*) FROM seat_booking WHERE booking_id=$1 AND status='PENDING_PAYMENT'`, bk); n != 2 {
		t.Fatal("subset confirm changed rows")
	}
}

func TestConfirmValidatesInput(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	for name, c := range map[string]struct {
		bk    string
		seats []reserve.Seat
	}{
		"empty seats":    {"bk-1", nil},
		"seven seats":    {"bk-1", []reserve.Seat{{SeatID: "A1", OwnershipVersion: 1}, {SeatID: "A2", OwnershipVersion: 2}, {SeatID: "A3", OwnershipVersion: 3}, {SeatID: "A4", OwnershipVersion: 4}, {SeatID: "A5", OwnershipVersion: 5}, {SeatID: "A6", OwnershipVersion: 6}, {SeatID: "A7", OwnershipVersion: 7}}},
		"zero version":   {"bk-1", []reserve.Seat{{SeatID: "A1", OwnershipVersion: 0}}},
		"duplicate seat": {"bk-1", []reserve.Seat{{SeatID: "A1", OwnershipVersion: 1}, {SeatID: "A1", OwnershipVersion: 2}}},
		"bad booking id": {"bk 1", []reserve.Seat{{SeatID: "A1", OwnershipVersion: 1}}},
		"bad seat id":    {"bk-1", []reserve.Seat{{"A,1", 1}}},
	} {
		_, err := f.svc.Confirm(ctx, c.bk, c.seats)
		if e := asErr(t, err); e.Status != 400 || e.Code != "VALIDATION_ERROR" {
			t.Errorf("%s: %v", name, err)
		}
	}
}

// The seat is Postgres-owned until the sweeper deletes it: a settled payment
// confirms a reservation that is past reserved_until but not yet swept.
func TestConfirmSucceedsOnExpiredButUnsweptRow(t *testing.T) {
	f := newFX(t, 30)
	_, bk, res := f.reserveFor("u1", "A1")
	if _, err := f.pool.Exec(context.Background(), `UPDATE seat_booking SET reserved_until = now() - interval '1 minute' WHERE booking_id=$1`, bk); err != nil {
		t.Fatal(err)
	}
	if _, err := f.svc.Confirm(context.Background(), bk, res.Seats); err != nil {
		t.Fatalf("confirm of unswept expired row: %v", err)
	}
}

// failGate injects Redis failures on the confirm/release/extend operations.
type failGate struct {
	reserve.Gate
	failMark, failClear, failRelease bool
}

var errRedisDown = errors.New("redis down (injected)")

func (g *failGate) MarkOwnedIf(ctx context.Context, show, hold string, m []redisgate.OwnerMark) (int, error) {
	if g.failMark {
		return 0, errRedisDown
	}
	return g.Gate.MarkOwnedIf(ctx, show, hold, m)
}

func (g *failGate) ClearOwnerMarks(ctx context.Context, show string, m []redisgate.OwnerMark) (int, error) {
	if g.failClear {
		return 0, errRedisDown
	}
	return g.Gate.ClearOwnerMarks(ctx, show, m)
}

func (g *failGate) Release(ctx context.Context, show, user, hold string, gen int64) (redisgate.Result, error) {
	if g.failRelease {
		return redisgate.Result{}, errRedisDown
	}
	return g.Gate.Release(ctx, show, user, hold, gen)
}

// A Redis failure after the Postgres commit must not fail the confirm. The seat
// stays refused: the durable repair row lets the sweeper write the persistent
// marker, and a rebuild from Postgres is the second path.
func TestConfirmSucceedsWhenRedisStepFailsAndRepairHeals(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	fg := &failGate{Gate: f.gate, failMark: true}
	f.svc = f.newSvc(fg, f.gen)
	_, bk, res := f.reserveFor("u1", "A1", "A2")

	if _, err := f.svc.Confirm(ctx, bk, res.Seats); err != nil {
		t.Fatalf("confirm must survive a Redis failure: %v", err)
	}
	if n := f.q1(`SELECT count(*) FROM seat_booking WHERE booking_id=$1 AND status='CONFIRMED'`, bk); n != 2 {
		t.Fatalf("rows not confirmed in Postgres: %d", n)
	}
	if n := f.q1(`SELECT count(*) FROM redis_repair WHERE booking_id=$1`, bk); n != 1 {
		t.Fatalf("repair row missing: %d", n)
	}
	// Redis still has the old, expiring reservation key.
	if ttl := f.rdb.PTTL(ctx, f.seatKey("A1")).Val(); ttl <= 0 {
		t.Fatalf("precondition: key should still carry the old TTL, PTTL=%v", ttl)
	}
	// Time passes: the old key expires. Redis alone would now say "free".
	f.rdb.Del(ctx, f.seatKey("A1"), f.seatKey("A2"))
	if st := f.states("A1")["A1"]; st != "FREE" {
		t.Fatalf("setup: %s", st)
	}

	// Repair path 1: the sweeper's repair pass (Redis is back).
	f.svc = f.newSvc(f.gate, f.gen)
	sw := f.newSweeper()
	if n, err := sw.RepairRedis(ctx); err != nil || n != 1 {
		t.Fatalf("repair: n=%d err=%v", n, err)
	}
	for _, s := range []string{"A1", "A2"} {
		if ttl := f.rdb.PTTL(ctx, f.seatKey(s)).Val(); ttl != -1 {
			t.Fatalf("repaired seat %s must be persistent, PTTL=%v", s, ttl)
		}
	}
	if _, r := f.hold("u2", "A1"); r.OK {
		t.Fatal("confirmed seat can be held after repair")
	}
	if n := f.q1(`SELECT count(*) FROM redis_repair`); n != 0 {
		t.Fatalf("repair row not deleted: %d", n)
	}
}

func TestConfirmedSeatStaysRefusedAfterRedisLossViaRebuild(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	fg := &failGate{Gate: f.gate, failMark: true}
	f.svc = f.newSvc(fg, f.gen)
	_, bk, res := f.reserveFor("u1", "A1")
	if _, err := f.svc.Confirm(ctx, bk, res.Seats); err != nil {
		t.Fatal(err)
	}
	// Redis loses everything, the generation bumps, the lazy rebuild reads Postgres.
	f.wipeRedis()
	f.bump("confirm-rebuild-run")
	if err := f.rec.EnsureRebuilt(ctx, f.show); err != nil {
		t.Fatal(err)
	}
	if _, r := f.hold("u2", "A1"); r.OK || r.Err != "SEAT_HELD" {
		t.Fatalf("confirmed seat must stay refused after a rebuild: %+v", r)
	}
	if ttl := f.rdb.PTTL(ctx, f.seatKey("A1")).Val(); ttl != -1 {
		t.Fatalf("PTTL=%v", ttl)
	}
}

// A repair for a booking whose seat was meanwhile released and rebooked must not
// overwrite the new owner's key.
func TestConfirmRedisStepNeverOverwritesANewerOwner(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	fg := &failGate{Gate: f.gate, failMark: true}
	f.svc = f.newSvc(fg, f.gen)
	h, bk, res := f.reserveFor("u1", "A1")
	if _, err := f.svc.Confirm(ctx, bk, res.Seats); err != nil {
		t.Fatal(err)
	}
	// Cancel (release of the confirmed row) and rebooking by u2 happen before the repair runs.
	f.testRelease(ctx, h, res)
	_, bk2, _ := f.reserveFor("u2", "A1")
	f.svc = f.newSvc(f.gate, f.gen)
	if _, err := f.newSweeper().RepairRedis(ctx); err != nil {
		t.Fatal(err)
	}
	if m, ok := f.marker("A1"); ok && m == "booking:"+bk {
		t.Fatalf("stale repair overwrote the new owner: marker %q (new booking %s)", m, bk2)
	}
	if st := f.states("A1")["A1"]; st != "HELD" {
		t.Fatalf("new owner's key lost: %s", st)
	}
	if ttl := f.rdb.PTTL(ctx, f.seatKey("A1")).Val(); ttl == -1 {
		t.Fatal("new owner's pending key became persistent")
	}
}

func TestConfirmEndpoint(t *testing.T) {
	f := newFX(t, 30)
	env := newJWTEnv(t)
	h := f.router(env, f.svc)
	tok := env.token(t, "service")
	_, bk, res := f.reserveFor("u1", "A1", "A2")
	vers := map[string]int64{}
	for _, s := range res.Seats {
		vers[s.SeatID] = s.OwnershipVersion
	}
	path := "/internal/v1/reservations/" + bk + "/confirm"

	if rec := send(h, "POST", path, "", map[string]any{"ownershipVersions": vers}); rec.Code != 401 {
		t.Fatalf("no token: %d", rec.Code)
	}
	if rec := send(h, "POST", path, env.token(t, "customer"), map[string]any{"ownershipVersions": vers}); rec.Code != 403 {
		t.Fatalf("customer: %d", rec.Code)
	}
	if f.q1(`SELECT count(*) FROM seat_booking WHERE status='CONFIRMED'`) != 0 {
		t.Fatal("unauthorized call confirmed seats")
	}
	for name, b := range map[string]any{
		"unknown field": map[string]any{"ownershipVersions": vers, "x": 1},
		"missing":       map[string]any{},
		"empty":         map[string]any{"ownershipVersions": map[string]int64{}},
		"garbage":       "{not json",
		"two docs":      `{"ownershipVersions":{"A1":1}} {}`,
		"string ver":    `{"ownershipVersions":{"A1":"1"}}`,
	} {
		if rec := send(h, "POST", path, tok, b); rec.Code != 400 {
			t.Errorf("%s: %d %s", name, rec.Code, rec.Body)
		}
	}
	if rec := send(h, "POST", "/internal/v1/reservations/bad%20id/confirm", tok, map[string]any{"ownershipVersions": vers}); rec.Code != 400 {
		t.Errorf("bad booking id: %d", rec.Code)
	}
	if rec := send(h, "POST", path, tok, `{"ownershipVersions":{"A1":1}}`+string(make([]byte, 9000))); rec.Code != 413 && rec.Code != 400 {
		t.Errorf("oversized: %d", rec.Code)
	}

	rec := send(h, "POST", path, tok, map[string]any{"ownershipVersions": vers})
	if rec.Code != 200 {
		t.Fatalf("confirm: %d %s", rec.Code, rec.Body)
	}
	m := decodeBody(t, rec)
	if m["bookingId"] != bk || m["alreadyConfirmed"] != false {
		t.Fatalf("%v", m)
	}
	rec = send(h, "POST", path, tok, map[string]any{"ownershipVersions": vers})
	if rec.Code != 200 || decodeBody(t, rec)["alreadyConfirmed"] != true {
		t.Fatalf("replay: %d %s", rec.Code, rec.Body)
	}
	lost := map[string]int64{"A1": vers["A1"] + 99, "A2": vers["A2"]}
	if rec := send(h, "POST", path, tok, map[string]any{"ownershipVersions": lost}); rec.Code != 409 {
		t.Fatalf("a wrong version must not be treated as confirmed: %d %s", rec.Code, rec.Body)
	}
	rec = send(h, "POST", "/internal/v1/reservations/bk-none/confirm", tok, map[string]any{"ownershipVersions": map[string]int64{"A1": 5}})
	if rec.Code != 409 || decodeBody(t, rec)["code"] != "RESERVATION_LOST" {
		t.Fatalf("lost: %d %s", rec.Code, rec.Body)
	}
}

// ReserveSeats replays of a booking that is already CONFIRMED (reserved_until is
// 'infinity') stay successful and write nothing.
func TestReserveReplayAfterConfirmIsStillSuccess(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	h, bk, res := f.reserveFor("u1", "A1", "A2")
	if _, err := f.svc.Confirm(ctx, bk, res.Seats); err != nil {
		t.Fatal(err)
	}
	again, err := f.svc.Reserve(ctx, f.req(h, bk))
	if err != nil || !again.Replayed || len(again.Seats) != 2 {
		t.Fatalf("replay after confirm: %+v %v", again, err)
	}
	if len(f.outboxEvents("")) != 2 { // SeatsReserved + SeatsConfirmed
		t.Fatalf("events = %d", len(f.outboxEvents("")))
	}
}
