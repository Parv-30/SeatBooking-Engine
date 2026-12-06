//go:build integration

package reserve_test

import (
	"context"
	"net/http"
	"sync"
	"testing"
	"time"

	"seatflow/services/seat/internal/reserve"
)

func TestReleaseDeletesConditionallyAndCleansRedis(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	h, bk, res := f.reserveFor("u1", "A1", "A2")

	got, err := f.svc.Release(ctx, bk, res.Seats, "PAYMENT_FAILED")
	if err != nil {
		t.Fatal(err)
	}
	if len(got.Released) != 2 || len(got.AlreadyReleased) != 0 {
		t.Fatalf("%+v", got)
	}
	if f.rowsOf(bk) != 0 || f.hist(bk, "RELEASED") != 2 {
		t.Fatalf("rows=%d history=%d", f.rowsOf(bk), f.hist(bk, "RELEASED"))
	}
	if n := f.q1(`SELECT count(*) FROM seat_hold_history WHERE booking_id=$1 AND transition='RELEASED' AND reason='PAYMENT_FAILED'`, bk); n != 2 {
		t.Fatalf("history reason rows = %d", n)
	}
	evs := f.outboxEvents("SeatsReleased")
	if len(evs) != 1 {
		t.Fatalf("SeatsReleased events = %d", len(evs))
	}
	if p := payloadOf(t, evs[0]); p.BookingID != bk || p.Reason != "PAYMENT_FAILED" || len(p.Seats) != 2 || p.ShowID != f.show {
		t.Fatalf("payload %+v", p)
	}
	f.assertGapless()

	// Redis: markers and the hold are gone, the user can hold again right away
	// (uhold would otherwise block them until the old reserved_until).
	for s, st := range f.states("A1", "A2") {
		if st != "FREE" {
			t.Fatalf("seat %s should be free in Redis: %s", s, st)
		}
	}
	if f.rdb.Exists(ctx, "holdrec:{"+f.show+"}:"+h.id, "uhold:{"+f.show+"}:u1").Val() != 0 {
		t.Fatal("the released hold's records survived (they block u1's next hold)")
	}
	if _, r := f.hold("u1", "A1"); !r.OK {
		t.Fatalf("u1 cannot hold again after release: %+v", r)
	}
}

func TestReleaseIsIdempotent(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	_, bk, res := f.reserveFor("u1", "A1", "A2")
	if _, err := f.svc.Release(ctx, bk, res.Seats, "PAYMENT_FAILED"); err != nil {
		t.Fatal(err)
	}
	for i := 0; i < 3; i++ {
		got, err := f.svc.Release(ctx, bk, res.Seats, "PAYMENT_FAILED")
		if err != nil || len(got.Released) != 0 || len(got.AlreadyReleased) != 2 {
			t.Fatalf("replay %d: %+v %v", i, got, err)
		}
	}
	// A different reason on a replay is still a no-op.
	if _, err := f.svc.Release(ctx, bk, res.Seats, "CANCELLED"); err != nil {
		t.Fatal(err)
	}
	if f.hist(bk, "RELEASED") != 2 || len(f.outboxEvents("SeatsReleased")) != 1 {
		t.Fatalf("replays wrote history=%d events=%d", f.hist(bk, "RELEASED"), len(f.outboxEvents("SeatsReleased")))
	}
}

func TestConcurrentReleasesWriteOnce(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	_, bk, res := f.reserveFor("u1", "A1", "A2", "A3")
	var wg sync.WaitGroup
	for i := 0; i < 12; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			if _, err := f.svc.Release(ctx, bk, res.Seats, "PAYMENT_FAILED"); err != nil {
				t.Errorf("concurrent release: %v", err)
			}
		}()
	}
	wg.Wait()
	if f.hist(bk, "RELEASED") != 3 || len(f.outboxEvents("SeatsReleased")) != 1 {
		t.Fatalf("history=%d events=%d", f.hist(bk, "RELEASED"), len(f.outboxEvents("SeatsReleased")))
	}
	f.assertGapless()
}

func TestReleaseWrongVersionIsStaleAndChangesNothing(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	h, bk, res := f.reserveFor("u1", "A1", "A2")
	bad := []reserve.Seat{res.Seats[0], {SeatID: res.Seats[1].SeatID, OwnershipVersion: res.Seats[1].OwnershipVersion + 1}}
	_, err := f.svc.Release(ctx, bk, bad, "PAYMENT_FAILED")
	e := f.wantCode(err, http.StatusConflict, "STALE_OWNERSHIP")
	if len(e.SeatIDs) != 1 || e.SeatIDs[0] != res.Seats[1].SeatID {
		t.Fatalf("stale seat ids %v", e.SeatIDs)
	}
	if f.rowsOf(bk) != 2 || f.hist(bk, "RELEASED") != 0 || len(f.outboxEvents("SeatsReleased")) != 0 {
		t.Fatal("a stale release changed state (the valid seat must not be released either)")
	}
	for s, st := range f.states("A1", "A2") {
		if st != "HELD" {
			t.Fatalf("redis seat %s was cleaned by a failed release: %s", s, st)
		}
	}
	if f.rdb.Exists(ctx, "uhold:{"+f.show+"}:u1").Val() != 1 || f.rdb.Exists(ctx, "holdrec:{"+f.show+"}:"+h.id).Val() != 1 {
		t.Fatal("hold records dropped by a failed release")
	}
	// Never-issued booking.
	_, err = f.svc.Release(ctx, "bk-never", []reserve.Seat{{SeatID: "A1", OwnershipVersion: 7}}, "PAYMENT_FAILED")
	f.wantCode(err, http.StatusConflict, "STALE_OWNERSHIP")
}

// The delayed release of booking A (a retry that arrives after the seat was
// released and rebooked by B) must leave B untouched, in Postgres and Redis.
func TestDelayedReleaseAfterRebookLeavesNewOwnerUntouched(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	_, bkA, resA := f.reserveFor("u1", "A1")
	if _, err := f.svc.Release(ctx, bkA, resA.Seats, "PAYMENT_FAILED"); err != nil {
		t.Fatal(err)
	}
	_, bkB, resB := f.reserveFor("u2", "A1")
	if resB.Seats[0].OwnershipVersion <= resA.Seats[0].OwnershipVersion {
		t.Fatalf("version reused: %d then %d", resA.Seats[0].OwnershipVersion, resB.Seats[0].OwnershipVersion)
	}
	beforeEvents := len(f.outboxEvents(""))
	// The old release is replayed (no-op success) and also tried with a made-up version (stale).
	if got, err := f.svc.Release(ctx, bkA, resA.Seats, "PAYMENT_FAILED"); err != nil || len(got.Released) != 0 {
		t.Fatalf("delayed replay: %+v %v", got, err)
	}
	if _, err := f.svc.Release(ctx, bkA, []reserve.Seat{{SeatID: "A1", OwnershipVersion: resB.Seats[0].OwnershipVersion}}, "PAYMENT_FAILED"); err == nil {
		t.Fatal("releasing B's version under A's booking id must fail")
	}
	// Even a release addressed to B's booking with A's old version is stale.
	_, err := f.svc.Release(ctx, bkB, resA.Seats, "PAYMENT_FAILED")
	f.wantCode(err, http.StatusConflict, "STALE_OWNERSHIP")

	if b, st, ok := f.statusOf("A1"); !ok || b != bkB || st != "PENDING_PAYMENT" {
		t.Fatalf("B's row damaged: %s %s %v", b, st, ok)
	}
	if f.q1(`SELECT ownership_version FROM seat_booking WHERE show_id=$1 AND seat_id='A1'`, f.show) != resB.Seats[0].OwnershipVersion {
		t.Fatal("B's ownership_version changed")
	}
	if st := f.states("A1")["A1"]; st != "HELD" {
		t.Fatalf("B's seat shows %s in Redis", st)
	}
	if len(f.outboxEvents("")) != beforeEvents {
		t.Fatal("replays wrote events")
	}
}

func TestConfirmedSeatReleaseNeedsReasonCancelled(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	_, bk, res := f.reserveFor("u1", "A1", "A2")
	if _, err := f.svc.Confirm(ctx, bk, res.Seats); err != nil {
		t.Fatal(err)
	}
	for _, reason := range []string{"PAYMENT_FAILED", "EXPIRED", "ABANDONED"} {
		_, err := f.svc.Release(ctx, bk, res.Seats, reason)
		f.wantCode(err, http.StatusConflict, "SEAT_CONFIRMED")
	}
	if n := f.q1(`SELECT count(*) FROM seat_booking WHERE booking_id=$1 AND status='CONFIRMED'`, bk); n != 2 {
		t.Fatalf("confirmed rows = %d after refused releases", n)
	}
	if f.hist(bk, "RELEASED") != 0 {
		t.Fatal("refused release wrote history")
	}
	if ttl := f.rdb.PTTL(ctx, f.seatKey("A1")).Val(); ttl != -1 {
		t.Fatalf("refused release touched Redis, PTTL=%v", ttl)
	}
	// Wrong version is still refused even with CANCELLED.
	_, err := f.svc.Release(ctx, bk, []reserve.Seat{{SeatID: "A1", OwnershipVersion: res.Seats[0].OwnershipVersion + 1}, res.Seats[1]}, reserve.ReasonCancelled)
	f.wantCode(err, http.StatusConflict, "STALE_OWNERSHIP")

	got, err := f.svc.Release(ctx, bk, res.Seats, reserve.ReasonCancelled)
	if err != nil || len(got.Released) != 2 {
		t.Fatalf("cancel release: %+v %v", got, err)
	}
	if f.rowsOf(bk) != 0 || f.hist(bk, "RELEASED") != 2 {
		t.Fatal("cancel did not release")
	}
	evs := f.outboxEvents("SeatsReleased")
	if len(evs) != 1 || payloadOf(t, evs[0]).Reason != "CANCELLED" {
		t.Fatalf("events %v", evs)
	}
	for s, st := range f.states("A1", "A2") {
		if st != "FREE" {
			t.Fatalf("seat %s still blocked in Redis after cancel: %s", s, st)
		}
	}
	if _, r := f.hold("u2", "A1", "A2"); !r.OK {
		t.Fatalf("seats cannot be held after cancel: %+v", r)
	}
}

func TestReleaseValidation(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	_, bk, res := f.reserveFor("u1", "A1", "A2")
	for name, c := range map[string]struct {
		bk, reason string
		seats      []reserve.Seat
	}{
		"empty reason":     {bk, "", res.Seats},
		"lowercase reason": {bk, "payment_failed", res.Seats},
		"long reason":      {bk, "A_VERY_LONG_REASON_CODE_THAT_EXCEEDS_THE_LIMIT", res.Seats},
		"no seats":         {bk, "PAYMENT_FAILED", nil},
		"subset of seats":  {bk, "PAYMENT_FAILED", res.Seats[:1]},
		"bad booking id":   {"a b", "PAYMENT_FAILED", res.Seats},
	} {
		_, err := f.svc.Release(ctx, c.bk, c.seats, c.reason)
		if e := asErr(t, err); e.Status != 400 {
			t.Errorf("%s: %v", name, err)
		}
	}
	if f.rowsOf(bk) != 2 || f.hist(bk, "RELEASED") != 0 {
		t.Fatal("invalid releases changed state")
	}
}

// Redis being down at cleanup time never fails a release: Postgres is committed.
func TestReleaseSucceedsWhenRedisCleanupFails(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	f.svc = f.newSvc(&failGate{Gate: f.gate, failClear: true, failRelease: true}, f.gen)
	_, bk, res := f.reserveFor("u1", "A1")
	if _, err := f.svc.Release(ctx, bk, res.Seats, "PAYMENT_FAILED"); err != nil {
		t.Fatalf("release must not fail on Redis errors: %v", err)
	}
	if f.rowsOf(bk) != 0 || f.hist(bk, "RELEASED") != 1 {
		t.Fatal("postgres release missing")
	}
	// The stale Redis key is the safe direction (seat looks held until its TTL),
	// and the next hold of that seat by the same user is refused by uhold only
	// until the TTL; a rebuild from Postgres clears the picture.
	f.wipeRedis()
	f.bump("release-redis-fail-run")
	if err := f.rec.RebuildRedis(ctx, f.show); err != nil {
		t.Fatal(err)
	}
	if st := f.states("A1")["A1"]; st != "FREE" {
		t.Fatalf("rebuild from postgres should leave the released seat free: %s", st)
	}
}

// A confirm and a release of one booking race: exactly one of the two outcomes
// "confirmed and release refused" / "released and confirm lost" may happen.
func TestConfirmReleaseRaceIsSerializable(t *testing.T) {
	f := newFX(t, 60)
	ctx := context.Background()
	for i := 0; i < 20; i++ {
		s1, s2 := f.seats[2*i], f.seats[2*i+1]
		_, bk, res := f.reserveFor("race-u", s1, s2)
		var cerr, rerr error
		var wg sync.WaitGroup
		wg.Add(2)
		go func() { defer wg.Done(); _, cerr = f.svc.Confirm(ctx, bk, res.Seats) }()
		go func() { defer wg.Done(); _, rerr = f.svc.Release(ctx, bk, res.Seats, "PAYMENT_FAILED") }()
		wg.Wait()
		confirmed := f.q1(`SELECT count(*) FROM seat_booking WHERE booking_id=$1 AND status='CONFIRMED'`, bk)
		switch {
		case cerr == nil && confirmed == 2:
			if rerr == nil {
				// release ran first? then confirm could not have succeeded.
				t.Fatalf("iteration %d: both confirm and release succeeded", i)
			}
			if e := asErr(t, rerr); e.Code != "SEAT_CONFIRMED" {
				t.Fatalf("iteration %d: release error %v", i, rerr)
			}
		case rerr == nil && f.rowsOf(bk) == 0:
			if cerr == nil {
				t.Fatalf("iteration %d: both succeeded", i)
			}
			if e := asErr(t, cerr); e.Code != "RESERVATION_LOST" {
				t.Fatalf("iteration %d: confirm error %v", i, cerr)
			}
		default:
			t.Fatalf("iteration %d: inconsistent outcome confirm=%v release=%v rows=%d confirmed=%d", i, cerr, rerr, f.rowsOf(bk), confirmed)
		}
		// History matches the winner: never both CONFIRMED and RELEASED for a seat.
		if f.hist(bk, "CONFIRMED") > 0 && f.hist(bk, "RELEASED") > 0 {
			t.Fatalf("iteration %d: history has both transitions", i)
		}
	}
	f.assertGapless()
}

func TestReleaseEndpoint(t *testing.T) {
	f := newFX(t, 30)
	env := newJWTEnv(t)
	h := f.router(env, f.svc)
	tok := env.token(t, "service")
	_, bk, res := f.reserveFor("u1", "A1", "A2")
	vers := map[string]int64{}
	for _, s := range res.Seats {
		vers[s.SeatID] = s.OwnershipVersion
	}
	path := "/internal/v1/reservations/" + bk
	body := map[string]any{"ownershipVersions": vers, "reason": "PAYMENT_FAILED"}

	if rec := send(h, "DELETE", path, "", body); rec.Code != 401 {
		t.Fatalf("no token: %d", rec.Code)
	}
	if rec := send(h, "DELETE", path, env.token(t, "customer"), body); rec.Code != 403 {
		t.Fatalf("customer: %d", rec.Code)
	}
	if f.rowsOf(bk) != 2 {
		t.Fatal("unauthorized release deleted rows")
	}
	for name, b := range map[string]any{
		"no reason":     map[string]any{"ownershipVersions": vers},
		"bad reason":    map[string]any{"ownershipVersions": vers, "reason": "nope"},
		"unknown field": map[string]any{"ownershipVersions": vers, "reason": "PAYMENT_FAILED", "x": 1},
		"no versions":   map[string]any{"reason": "PAYMENT_FAILED"},
		"garbage":       "{",
	} {
		if rec := send(h, "DELETE", path, tok, b); rec.Code != 400 {
			t.Errorf("%s: %d %s", name, rec.Code, rec.Body)
		}
	}
	if rec := send(h, "DELETE", "/internal/v1/reservations/bad%20id", tok, body); rec.Code != 400 {
		t.Errorf("bad id: %d", rec.Code)
	}
	stale := map[string]any{"ownershipVersions": map[string]int64{"A1": vers["A1"], "A2": vers["A2"] + 5}, "reason": "PAYMENT_FAILED"}
	rec := send(h, "DELETE", path, tok, stale)
	if rec.Code != 409 || decodeBody(t, rec)["code"] != "STALE_OWNERSHIP" {
		t.Fatalf("stale: %d %s", rec.Code, rec.Body)
	}
	if ids, _ := decodeBody(t, rec)["seatIds"].([]any); len(ids) != 1 || ids[0] != "A2" {
		t.Fatalf("seatIds %v", ids)
	}
	rec = send(h, "DELETE", path, tok, body)
	if rec.Code != 200 {
		t.Fatalf("release: %d %s", rec.Code, rec.Body)
	}
	if m := decodeBody(t, rec); len(m["released"].([]any)) != 2 || len(m["alreadyReleased"].([]any)) != 0 {
		t.Fatalf("%v", m)
	}
	rec = send(h, "DELETE", path, tok, body)
	if m := decodeBody(t, rec); rec.Code != 200 || len(m["released"].([]any)) != 0 || len(m["alreadyReleased"].([]any)) != 2 {
		t.Fatalf("replay: %d %s", rec.Code, rec.Body)
	}
}

// The whole life of a seat: hold, reserve, confirm, cancel (release CANCELLED),
// hold again. History, outbox events and aggregateSeq stay consistent.
func TestSeatLifecycleHoldReserveConfirmCancelHoldAgain(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	_, bk1, res1 := f.reserveFor("u1", "A1", "A2")
	if _, err := f.svc.Confirm(ctx, bk1, res1.Seats); err != nil {
		t.Fatal(err)
	}
	if _, r := f.hold("u2", "A1"); r.OK {
		t.Fatal("confirmed seat could be held")
	}
	if _, err := f.svc.Release(ctx, bk1, res1.Seats, reserve.ReasonCancelled); err != nil {
		t.Fatal(err)
	}
	_, bk2, res2 := f.reserveFor("u2", "A1", "A2")
	if res2.Seats[0].OwnershipVersion <= res1.Seats[1].OwnershipVersion {
		t.Fatalf("ownership_version reused: %v then %v", res1.Seats, res2.Seats)
	}
	if _, err := f.svc.Confirm(ctx, bk2, res2.Seats); err != nil {
		t.Fatal(err)
	}

	var types []string
	for _, e := range f.outboxEvents("") {
		types = append(types, e.Type)
	}
	want := []string{"SeatsReserved", "SeatsConfirmed", "SeatsReleased", "SeatsReserved", "SeatsConfirmed"}
	if len(types) != len(want) {
		t.Fatalf("events %v, want %v", types, want)
	}
	for i := range want {
		if types[i] != want[i] {
			t.Fatalf("events %v, want %v", types, want)
		}
	}
	f.assertGapless()
	for _, c := range []struct {
		bk, tr string
		n      int64
	}{{bk1, "RESERVED", 2}, {bk1, "CONFIRMED", 2}, {bk1, "RELEASED", 2}, {bk2, "RESERVED", 2}, {bk2, "CONFIRMED", 2}, {bk2, "RELEASED", 0}} {
		if got := f.hist(c.bk, c.tr); got != c.n {
			t.Errorf("history %s %s = %d, want %d", c.bk, c.tr, got, c.n)
		}
	}
	if n := f.q1(`SELECT count(*) FROM seat_booking WHERE booking_id=$1 AND status='CONFIRMED'`, bk2); n != 2 {
		t.Fatalf("final rows %d", n)
	}
	if n := f.q1(`SELECT count(*) FROM seat_booking WHERE booking_id=$1`, bk1); n != 0 {
		t.Fatalf("cancelled booking still owns %d rows", n)
	}
}

// --- durable Redis cleanup (redis_cleanup) ---

func (f *fx) cleanupRows() int64 { return f.q1(`SELECT count(*) FROM redis_cleanup`) }

// cleanupDue skips the initial grace of fresh redis_cleanup rows.
func (f *fx) cleanupDue() {
	f.t.Helper()
	if _, err := f.pool.Exec(context.Background(), `UPDATE redis_cleanup SET next_attempt_at = now()`); err != nil {
		f.t.Fatal(err)
	}
}

// A CONFIRMED seat's persistent marker must not be stranded when the Redis
// clear after a CANCELLED release fails: Postgres frees the seat, a durable row
// remains, the sweeper clears Redis later and the seat can be held again.
func TestCancelledReleaseWithRedisDownIsHealedBySweeper(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	healthy := f.svc
	_, bk, res := f.reserveFor("u1", "A1", "A2")
	if _, err := f.svc.Confirm(ctx, bk, res.Seats); err != nil {
		t.Fatal(err)
	}
	f.svc = f.newSvc(&failGate{Gate: f.gate, failClear: true, failRelease: true}, f.gen)
	if _, err := f.svc.Release(ctx, bk, res.Seats, reserve.ReasonCancelled); err != nil {
		t.Fatalf("release must not fail on Redis errors: %v", err)
	}
	if f.rowsOf(bk) != 0 {
		t.Fatal("postgres did not free the seats")
	}
	if f.cleanupRows() != 1 {
		t.Fatalf("redis_cleanup rows = %d, want 1", f.cleanupRows())
	}
	if ttl := f.rdb.PTTL(ctx, f.seatKey("A1")).Val(); ttl != -1 {
		t.Fatalf("precondition: stranded persistent marker expected, PTTL=%v", ttl)
	}
	if _, r := f.hold("u2", "A1"); r.OK {
		t.Fatal("precondition: the stranded marker should still block the seat in Redis")
	}
	// Redis recovers; the sweeper's retry pass heals it.
	f.svc = healthy
	// A fresh row is in its grace period: the sweeper must not race the inline cleanup.
	if n, err := f.newSweeper().RetryCleanups(ctx); err != nil || n != 0 || f.cleanupRows() != 1 {
		t.Fatalf("row retried inside its grace period: n=%d err=%v", n, err)
	}
	f.cleanupDue()
	n, err := f.newSweeper().RetryCleanups(ctx)
	if err != nil || n != 1 {
		t.Fatalf("retry: n=%d err=%v", n, err)
	}
	if f.cleanupRows() != 0 {
		t.Fatal("cleanup row not deleted after success")
	}
	if _, ok := f.marker("A1"); ok {
		t.Fatal("marker still in Redis")
	}
	if _, r := f.hold("u2", "A1", "A2"); !r.OK {
		t.Fatalf("seat cannot be held after the cleanup: %+v", r)
	}
	if f.rdb.Exists(ctx, "uhold:{"+f.show+"}:u1").Val() != 0 {
		t.Fatal("u1's stale hold survived")
	}
}

func TestSuccessfulReleaseLeavesNoCleanupRow(t *testing.T) {
	f := newFX(t, 30)
	_, bk, res := f.reserveFor("u1", "A1")
	if _, err := f.svc.Release(context.Background(), bk, res.Seats, "PAYMENT_FAILED"); err != nil {
		t.Fatal(err)
	}
	if f.cleanupRows() != 0 {
		t.Fatalf("cleanup rows = %d after a successful release", f.cleanupRows())
	}
}

func TestReleaseReplayHealsRedis(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	healthy := f.svc
	_, bk, res := f.reserveFor("u1", "A1")
	if _, err := f.svc.Confirm(ctx, bk, res.Seats); err != nil {
		t.Fatal(err)
	}
	f.svc = f.newSvc(&failGate{Gate: f.gate, failClear: true, failRelease: true}, f.gen)
	if _, err := f.svc.Release(ctx, bk, res.Seats, reserve.ReasonCancelled); err != nil {
		t.Fatal(err)
	}
	f.svc = healthy
	got, err := f.svc.Release(ctx, bk, res.Seats, reserve.ReasonCancelled) // pure replay
	if err != nil || len(got.Released) != 0 {
		t.Fatalf("replay: %+v %v", got, err)
	}
	if _, ok := f.marker("A1"); ok {
		t.Fatal("replay did not heal the stranded marker")
	}
	if f.cleanupRows() != 0 {
		t.Fatal("replay left the cleanup row")
	}
	if _, r := f.hold("u2", "A1"); !r.OK {
		t.Fatalf("hold after heal: %+v", r)
	}
}

// A's retried cleanup must never harm B, who rebooked the seat.
func TestRetriedCleanupNeverHarmsANewOwner(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	healthy := f.svc
	_, bkA, resA := f.reserveFor("u1", "A1")
	if _, err := f.svc.Confirm(ctx, bkA, resA.Seats); err != nil {
		t.Fatal(err)
	}
	f.svc = f.newSvc(&failGate{Gate: f.gate, failClear: true, failRelease: true}, f.gen)
	if _, err := f.svc.Release(ctx, bkA, resA.Seats, reserve.ReasonCancelled); err != nil {
		t.Fatal(err)
	}
	f.svc = healthy
	// A's marker expires/is rebuilt away by other means; B takes the seat.
	f.rdb.Del(ctx, f.seatKey("A1"))
	_, bkB, _ := f.reserveFor("u2", "A1")
	before := f.rdb.Get(ctx, f.seatKey("A1")).Val()
	f.cleanupDue()
	if n, err := f.newSweeper().RetryCleanups(ctx); err != nil || n != 1 {
		t.Fatalf("retry: %d %v", n, err)
	}
	if after := f.rdb.Get(ctx, f.seatKey("A1")).Val(); after != before || before == "" {
		t.Fatalf("B's key changed: %q -> %q", before, after)
	}
	if ttl := f.rdb.PTTL(ctx, f.seatKey("A1")).Val(); ttl <= 0 {
		t.Fatalf("B's key lost its TTL: %v", ttl)
	}
	if b, _, ok := f.statusOf("A1"); !ok || b != bkB {
		t.Fatal("B's Postgres row damaged")
	}
	// B's own hold records are intact too.
	if f.rdb.Exists(ctx, "uhold:{"+f.show+"}:u2").Val() != 1 {
		t.Fatal("B's uhold removed")
	}
}

func TestExpiryWithRedisDownQueuesCleanupAndBacksOff(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	healthy := f.svc
	_, bk, _ := f.reserveFor("u1", "A1")
	f.expire(bk, time.Minute)
	f.svc = f.newSvc(&failGate{Gate: f.gate, failClear: true, failRelease: true}, f.gen)
	if got, err := f.newSweeper().Sweep(ctx); err != nil || got.Seats != 1 {
		t.Fatalf("sweep: %+v %v", got, err)
	}
	if f.cleanupRows() != 1 {
		t.Fatalf("cleanup rows = %d", f.cleanupRows())
	}
	// Retry while Redis is still down: claim counted, row pushed into the future.
	f.cleanupDue()
	if n, err := f.newSweeper().RetryCleanups(ctx); err != nil || n != 0 {
		t.Fatalf("failing retry: %d %v", n, err)
	}
	if a := f.q1(`SELECT attempts FROM redis_cleanup`); a != 1 {
		t.Fatalf("attempts = %d", a)
	}
	f.svc = healthy
	if n, _ := f.newSweeper().RetryCleanups(ctx); n != 0 || f.cleanupRows() != 1 {
		t.Fatal("a backed-off row was retried early")
	}
	if _, err := f.pool.Exec(ctx, `UPDATE redis_cleanup SET next_attempt_at = now()`); err != nil {
		t.Fatal(err)
	}
	if n, err := f.newSweeper().RetryCleanups(ctx); err != nil || n != 1 || f.cleanupRows() != 0 {
		t.Fatalf("healed retry: n=%d err=%v rows=%d", n, err, f.cleanupRows())
	}
	if _, r := f.hold("u1", "A1"); !r.OK {
		t.Fatalf("hold after cleanup: %+v", r)
	}
}

// Double fault: a confirm whose Redis step failed leaves a redis_repair row; the
// booking is then cancelled (Postgres frees the seat, cleanup finds nothing to
// clear), and only afterwards a late attempt of the original Redis step lands
// its marker. The repair pass finds no owned seat, but must still clear the
// stranded marker instead of dropping its row and leaving the seat blocked.
func TestRepairClearsMarkerOfBookingThatNoLongerOwnsSeat(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	healthy := f.svc
	f.svc = f.newSvc(&failGate{Gate: f.gate, failMark: true}, f.gen)
	_, bk, res := f.reserveFor("u1", "A1", "A2")
	if _, err := f.svc.Confirm(ctx, bk, res.Seats); err != nil {
		t.Fatal(err)
	}
	if f.q1(`SELECT count(*) FROM redis_repair WHERE booking_id=$1`, bk) != 1 {
		t.Fatal("precondition: repair row expected")
	}
	f.svc = healthy
	if _, err := f.svc.Release(ctx, bk, res.Seats, reserve.ReasonCancelled); err != nil {
		t.Fatal(err)
	}
	// The late marker write of the original attempt (persistent, this booking's).
	for _, s := range []string{"A1", "A2"} {
		f.rdb.Set(ctx, f.seatKey(s), `{"h":"booking:`+bk+`","u":""}`, 0)
	}
	// A new owner of A2 must not be harmed by the repair.
	f.rdb.Del(ctx, f.seatKey("A2"))
	_, bk2, _ := f.reserveFor("u2", "A2")
	newOwner := f.rdb.Get(ctx, f.seatKey("A2")).Val()

	if n, err := f.newSweeper().RepairRedis(ctx); err != nil || n != 1 {
		t.Fatalf("repair: n=%d err=%v", n, err)
	}
	if _, ok := f.marker("A1"); ok {
		t.Fatal("stranded marker of the cancelled booking survived the repair")
	}
	if got := f.rdb.Get(ctx, f.seatKey("A2")).Val(); got != newOwner || newOwner == "" {
		t.Fatalf("new owner's key changed: %q -> %q", newOwner, got)
	}
	if b, _, ok := f.statusOf("A2"); !ok || b != bk2 {
		t.Fatal("new owner's Postgres row damaged")
	}
	if _, r := f.hold("u3", "A1"); !r.OK {
		t.Fatalf("seat still blocked in Redis: %+v", r)
	}
}

type notReadyGen struct{}

func (notReadyGen) Current() (int64, bool) { return 0, false }

// While the generation is not ready the consumed hold cannot be dropped, and
// that must not count as success: the redis_cleanup row stays and a later sweep
// (generation ready again) removes the stale hold key.
func TestCleanupWhileGenerationNotReadyKeepsRowAndIsRetried(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	healthy := f.svc
	_, bk, res := f.reserveFor("u1", "A1")
	f.svc = f.newSvc(f.gate, notReadyGen{})
	if _, err := f.svc.Release(ctx, bk, res.Seats, "PAYMENT_FAILED"); err != nil {
		t.Fatalf("release must not fail: %v", err)
	}
	if f.rowsOf(bk) != 0 {
		t.Fatal("postgres did not free the seat")
	}
	if f.cleanupRows() != 1 {
		t.Fatalf("redis_cleanup rows = %d, want 1: the row must survive an unverified generation", f.cleanupRows())
	}
	if f.rdb.Exists(ctx, "uhold:{"+f.show+"}:u1").Val() != 1 {
		t.Fatal("precondition: the stale hold key should still exist")
	}
	// Still not ready: the sweeper keeps the row too.
	f.cleanupDue()
	if n, err := f.newSweeper().RetryCleanups(ctx); err != nil || n != 0 || f.cleanupRows() != 1 {
		t.Fatalf("retry while not ready: n=%d err=%v rows=%d", n, err, f.cleanupRows())
	}
	f.svc = healthy
	f.cleanupDue()
	if n, err := f.newSweeper().RetryCleanups(ctx); err != nil || n != 1 || f.cleanupRows() != 0 {
		t.Fatalf("retry when ready: n=%d err=%v rows=%d", n, err, f.cleanupRows())
	}
	if f.rdb.Exists(ctx, "uhold:{"+f.show+"}:u1").Val() != 0 {
		t.Fatal("stale hold key survived the later sweep")
	}
}
