//go:build integration

package redisgate_test

import (
	"context"
	"encoding/json"
	"testing"
	"time"

	"seatflow/services/seat/internal/redisgate"
)

func TestMarkOwnedIfOnlyReplacesOwnOrAbsentKeys(t *testing.T) {
	e := setup(t)
	ctx := context.Background()
	e.mustHold(t, "u1", "h-mine", "A1")  // booking's own hold
	e.mustHold(t, "u2", "h-other", "A2") // somebody else's hold
	if err := e.g.MarkOwned(ctx, e.show, []redisgate.OwnerMark{{SeatID: "A3", BookingID: "other-bk", TTL: time.Minute}}); err != nil {
		t.Fatal(err)
	}
	if err := e.g.MarkOwned(ctx, e.show, []redisgate.OwnerMark{{SeatID: "A4", BookingID: "mine", TTL: time.Minute}}); err != nil {
		t.Fatal(err)
	}
	marks := []redisgate.OwnerMark{
		{SeatID: "A1", BookingID: "mine"}, // key names the booking's own hold: replaced
		{SeatID: "A2", BookingID: "mine"}, // another hold: untouched
		{SeatID: "A3", BookingID: "mine"}, // another booking's marker: untouched
		{SeatID: "A4", BookingID: "mine"}, // own marker: rewritten (persistent)
		{SeatID: "A5", BookingID: "mine"}, // absent: written
	}
	n, err := e.g.MarkOwnedIf(ctx, e.show, "h-mine", marks)
	if err != nil || n != 3 {
		t.Fatalf("written=%d err=%v, want 3", n, err)
	}
	h := func(seat string) string { return e.holder(t, seat) }
	if h("A1") != "booking:mine" || h("A4") != "booking:mine" || h("A5") != "booking:mine" {
		t.Fatalf("own/absent keys not marked: %q %q %q", h("A1"), h("A4"), h("A5"))
	}
	if h("A2") != "h-other" || h("A3") != "booking:other-bk" {
		t.Fatalf("another owner's key was overwritten: %q %q", h("A2"), h("A3"))
	}
	for _, s := range []string{"A1", "A4", "A5"} {
		if ttl := e.rdb.PTTL(ctx, "hold:{"+e.show+"}:"+s).Val(); ttl != -1 {
			t.Fatalf("%s should be persistent, PTTL=%v", s, ttl)
		}
	}
	// A TTL mark sets that expiry; no holdID means a hold's key is not replaceable.
	n, err = e.g.MarkOwnedIf(ctx, e.show, "", []redisgate.OwnerMark{{SeatID: "A5", BookingID: "mine", TTL: time.Minute}, {SeatID: "A2", BookingID: "mine", TTL: time.Minute}})
	if err != nil || n != 1 {
		t.Fatalf("written=%d err=%v, want 1", n, err)
	}
	if ttl := e.rdb.PTTL(ctx, "hold:{"+e.show+"}:A5").Val(); ttl <= 0 || ttl > time.Minute {
		t.Fatalf("PTTL=%v", ttl)
	}
	if _, err := e.g.MarkOwnedIf(ctx, e.show, "bad{id", marks); err == nil {
		t.Fatal("unsafe holdID accepted")
	}
}

// holder returns the "h" field of a seat key ("" when absent).
func (e env) holder(t *testing.T, seat string) string {
	t.Helper()
	v, err := e.rdb.Get(context.Background(), "hold:{"+e.show+"}:"+seat).Result()
	if err != nil {
		return ""
	}
	var m struct{ H string }
	if err := json.Unmarshal([]byte(v), &m); err != nil {
		t.Fatalf("seat %s value %q: %v", seat, v, err)
	}
	return m.H
}
