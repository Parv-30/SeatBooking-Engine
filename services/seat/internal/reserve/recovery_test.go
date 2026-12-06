//go:build integration

package reserve_test

import (
	"context"
	"encoding/json"
	"errors"
	"strconv"
	"sync/atomic"
	"testing"
	"time"

	"seatflow/services/seat/internal/outbox"
	"seatflow/services/seat/internal/redisgate"
	"seatflow/services/seat/internal/redisgate/redistest"
	"seatflow/services/seat/internal/reserve"
)

// wipeRedis deletes every key of the show (never FLUSHDB) and reloads its layout,
// i.e. a Redis that lost all data of this show.
func (f *fx) wipeRedis() {
	f.t.Helper()
	keys := redistest.KeysOf(f.t, f.rdb, f.show)
	if len(keys) > 0 {
		f.rdb.Del(context.Background(), keys...)
	}
	if err := f.gate.LoadLayout(context.Background(), f.show, f.seats); err != nil {
		f.t.Fatal(err)
	}
}

func (f *fx) bump(run string) int64 {
	f.t.Helper()
	f.runID.Store(run)
	if err := f.gen.Check(context.Background()); err != nil {
		f.t.Fatal(err)
	}
	g, ok := f.gen.Current()
	if !ok {
		f.t.Fatal("generation not ready after bump")
	}
	return g
}

func (f *fx) insertOwned(seat, booking, status string, minutes int) {
	f.t.Helper()
	if _, err := f.pool.Exec(context.Background(),
		`INSERT INTO seat_booking (show_id, seat_id, booking_id, ownership_version, status, reserved_until)
		 VALUES ($1,$2,$3,nextval('ownership_seq'),$4, now() + ($5 * interval '1 minute'))`, f.show, seat, booking, status, minutes); err != nil {
		f.t.Fatal(err)
	}
}

func (f *fx) marker(seat string) (string, bool) {
	f.t.Helper()
	v, err := f.rdb.Get(context.Background(), f.seatKey(seat)).Result()
	if err != nil {
		return "", false
	}
	var m struct{ H, U string }
	if err := json.Unmarshal([]byte(v), &m); err != nil {
		// keys written by Hold use {"h","u"} too; field names are case-insensitive in encoding/json
		f.t.Fatalf("seat %s value %q: %v", seat, v, err)
	}
	return m.H, true
}

func TestRebuildRedisRestoresSeatKeysFromPostgres(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	h := f.mustHold("u1", "A1", "A2")
	bk := newBooking()
	if _, err := f.svc.Reserve(ctx, f.req(h, bk)); err != nil {
		t.Fatal(err)
	}
	f.insertOwned("B1", "confirmed-bk", "CONFIRMED", 1)
	f.insertOwned("B2", "pending-bk", "PENDING_PAYMENT", 5)

	f.wipeRedis()
	gen := f.bump("reserve-test-run-rebuild")
	for s, st := range f.states("A1", "A2", "B1", "B2") {
		if st != "FREE" {
			t.Fatalf("precondition: %s should be FREE after the wipe, got %s", s, st)
		}
	}
	if err := f.rec.RebuildRedis(ctx, f.show); err != nil {
		t.Fatal(err)
	}
	for s, st := range f.states("A1", "A2", "B1", "B2") {
		if st != "HELD" {
			t.Fatalf("seat %s not marked after rebuild: %s", s, st)
		}
	}
	for seat, want := range map[string]string{"A1": "booking:" + bk, "A2": "booking:" + bk, "B1": "booking:confirmed-bk", "B2": "booking:pending-bk"} {
		if got, ok := f.marker(seat); !ok || got != want {
			t.Fatalf("seat %s marker %q (ok=%v), want %q", seat, got, ok, want)
		}
	}
	if raw, _ := f.rdb.Get(ctx, f.seatKey("A1")).Result(); raw != `{"h":"booking:`+bk+`","u":""}` {
		t.Fatalf("marker value %s", raw)
	}
	if ttl := f.rdb.PTTL(ctx, f.seatKey("A1")).Val(); ttl < 9*time.Minute || ttl > 10*time.Minute+3*time.Second {
		t.Fatalf("PENDING_PAYMENT ttl %v, want ~ reserved_until", ttl)
	}
	if ttl := f.rdb.PTTL(ctx, f.seatKey("B2")).Val(); ttl < 4*time.Minute || ttl > 5*time.Minute+3*time.Second {
		t.Fatalf("B2 ttl %v", ttl)
	}
	if ttl := f.rdb.PTTL(ctx, f.seatKey("B1")).Val(); ttl != -1 {
		t.Fatalf("CONFIRMED seat must have no TTL, got %v", ttl)
	}
	if got := f.rdb.Get(ctx, "rebuilt:{"+f.show+"}").Val(); got != strconv.FormatInt(gen, 10) {
		t.Fatalf("rebuilt marker %q, want %d", got, gen)
	}
	// A Hold on a reserved seat now reports SEAT_HELD, and a free seat still works.
	if _, res := f.hold("u9", "A1", "A3"); res.OK || res.Err != "SEAT_HELD" || len(res.FailedSeats) != 1 || res.FailedSeats[0] != "A1" {
		t.Fatalf("hold on reserved seat: %+v", res)
	}
	if _, res := f.hold("u9", "A3"); !res.OK {
		t.Fatalf("hold on a free seat: %+v", res)
	}
}

// The markers name a booking, never a holdId: a stale hold's Release,
// AbortReserving, and show invalidation must not delete them.
func TestRebuiltSeatSurvivesStaleHoldCleanup(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	// A hold H exists on A1 (Redis thought it was free), but Postgres says booking X owns A1.
	h := f.mustHold("u1", "A1", "A2")
	f.insertOwned("A1", "bk-x", "PENDING_PAYMENT", 10)
	if err := f.rec.RebuildRedis(ctx, f.show); err != nil {
		t.Fatal(err)
	}
	if got, _ := f.marker("A1"); got != "booking:bk-x" {
		t.Fatalf("marker not written over the stale hold's key: %q", got)
	}
	if res, err := f.gate.Release(ctx, f.show, "u1", h.id, h.gen); err != nil || !res.OK {
		t.Fatalf("release: %+v %v", res, err)
	}
	if got, ok := f.marker("A1"); !ok || got != "booking:bk-x" {
		t.Fatalf("stale Release deleted the rebuilt seat key: %q ok=%v", got, ok)
	}
	// The same for AbortReserving, via a hold that is RESERVING.
	h2 := f.mustHold("u2", "A5")
	f.insertOwned("A5", "bk-y", "PENDING_PAYMENT", 10)
	if r, err := f.gate.ToReserving(ctx, f.show, "u2", h2.id, h2.gen, time.Minute); err != nil || !r.OK {
		t.Fatalf("to reserving: %+v %v", r, err)
	}
	if err := f.rec.RebuildRedis(ctx, f.show); err != nil {
		t.Fatal(err)
	}
	if res, err := f.gate.AbortReserving(ctx, f.show, "u2", h2.id, h2.gen); err != nil || !res.OK {
		t.Fatalf("abort: %+v %v", res, err)
	}
	if got, ok := f.marker("A5"); !ok || got != "booking:bk-y" {
		t.Fatalf("stale AbortReserving deleted the rebuilt seat key: %q ok=%v", got, ok)
	}
	// And show-wide invalidation (catalog change) leaves booking markers alone.
	if _, err := f.gate.InvalidateHolds(ctx, f.show, 99, true); err != nil {
		t.Fatal(err)
	}
	if got, ok := f.marker("A1"); !ok || got != "booking:bk-x" {
		t.Fatalf("InvalidateHolds deleted a booking marker: %q ok=%v", got, ok)
	}
	// ToReserving of the dead hold must now fail (its seat is owned by someone else).
	if r, err := f.gate.ToReserving(ctx, f.show, "u1", h.id, h.gen, time.Minute); err == nil && r.OK {
		t.Fatal("a hold whose seat key was taken over by Postgres must not reach RESERVING")
	}
}

func TestEnsureRebuiltRunsOncePerGeneration(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	f.insertOwned("A1", "bk-1", "PENDING_PAYMENT", 10)
	if err := f.rec.EnsureRebuilt(ctx, f.show); err != nil {
		t.Fatal(err)
	}
	if st := f.states("A1")["A1"]; st != "HELD" {
		t.Fatalf("A1 %s", st)
	}
	f.rdb.Del(ctx, f.seatKey("A1"))
	if err := f.rec.EnsureRebuilt(ctx, f.show); err != nil { // replica-local cache
		t.Fatal(err)
	}
	fresh := reserve.NewRecovery(f.pool, f.gate, f.gen, quiet()) // another replica: sees rebuilt:{S}
	if err := fresh.EnsureRebuilt(ctx, f.show); err != nil {
		t.Fatal(err)
	}
	if st := f.states("A1")["A1"]; st != "FREE" {
		t.Fatalf("rebuilt twice for one generation: %s", st)
	}
	f.bump("reserve-test-run-once")
	if err := fresh.EnsureRebuilt(ctx, f.show); err != nil {
		t.Fatal(err)
	}
	if st := f.states("A1")["A1"]; st != "HELD" {
		t.Fatalf("no rebuild after a generation bump: %s", st)
	}
}

func TestRebuildFailsClosedAndDoesNotRecordOnGenerationChange(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	f.insertOwned("A1", "bk-1", "PENDING_PAYMENT", 10)

	notReady := reserve.NewRecovery(f.pool, f.gate, notOK{}, quiet())
	if err := notReady.RebuildRedis(ctx, f.show); !errors.Is(err, reserve.ErrNotReady) {
		t.Fatalf("want ErrNotReady, got %v", err)
	}
	if err := notReady.EnsureRebuilt(ctx, f.show); !errors.Is(err, reserve.ErrNotReady) {
		t.Fatalf("want ErrNotReady, got %v", err)
	}
	if st := f.states("A1")["A1"]; st != "FREE" {
		t.Fatal("rebuild wrote keys while not ready")
	}

	flip := &flipGen{}
	r := reserve.NewRecovery(f.pool, f.gate, flip, quiet())
	if err := r.RebuildRedis(ctx, f.show); !errors.Is(err, reserve.ErrGenerationChanged) {
		t.Fatalf("want ErrGenerationChanged, got %v", err)
	}
	if _, found, _ := f.gate.RebuiltGeneration(ctx, f.show); found {
		t.Fatal("rebuilt marker recorded although the generation changed mid-rebuild")
	}
}

type flipGen struct{ n atomic.Int64 }

func (g *flipGen) Current() (int64, bool) { return 100 + g.n.Add(1), true }

func TestOwnerMarksGateOps(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	h := f.mustHold("u1", "A1") // a live hold's key must never be cleared by a marker clear
	if err := f.gate.MarkOwned(ctx, f.show, []redisgate.OwnerMark{
		{SeatID: "B1", BookingID: "bk-1", TTL: time.Minute}, {SeatID: "B2", BookingID: "bk-2"}}); err != nil {
		t.Fatal(err)
	}
	n, err := f.gate.ClearOwnerMarks(ctx, f.show, []redisgate.OwnerMark{
		{SeatID: "B1", BookingID: "bk-WRONG"}, // another booking's marker
		{SeatID: "A1", BookingID: "bk-1"},     // a hold's key
		{SeatID: "B2", BookingID: "bk-2"},     // exact match
		{SeatID: "B3", BookingID: "bk-3"},     // missing key
	})
	if err != nil || n != 1 {
		t.Fatalf("cleared %d err=%v, want 1", n, err)
	}
	if st := f.states("A1", "B1", "B2"); st["A1"] != "HELD" || st["B1"] != "HELD" || st["B2"] != "FREE" {
		t.Fatalf("states %v", st)
	}
	_ = h
	for _, bad := range []string{"a{b", "a,b", ""} {
		if err := f.gate.MarkOwned(ctx, f.show, []redisgate.OwnerMark{{SeatID: "B1", BookingID: bad}}); err == nil {
			t.Fatalf("booking id %q must be rejected", bad)
		}
	}
}

// A Reserve (replay or fresh) lazily rebuilds the show when the generation moved on.
func TestReserveTriggersLazyRebuild(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	f.insertOwned("A5", "bk-old", "PENDING_PAYMENT", 10)
	f.wipeRedis()
	f.bump("reserve-test-run-lazy")
	svc, err := reserve.NewService(f.cfg, reserve.Deps{Pool: f.pool, Gate: f.gate, Gen: f.gen, Outbox: outbox.New(), Rebuilder: f.rec, Log: quiet()})
	if err != nil {
		t.Fatal(err)
	}
	h := f.mustHold("u1", "A1")
	if _, err := svc.Reserve(ctx, f.req(h, newBooking())); err != nil {
		t.Fatal(err)
	}
	if st := f.states("A5")["A5"]; st != "HELD" {
		t.Fatalf("A5 not marked by the lazy rebuild: %s", st)
	}
}
