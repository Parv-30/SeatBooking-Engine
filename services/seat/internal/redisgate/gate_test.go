//go:build integration

package redisgate_test

import (
	"context"
	"fmt"
	"reflect"
	"sort"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/redis/go-redis/v9"

	"seatflow/services/seat/internal/redisgate"
	"seatflow/services/seat/internal/redisgate/redistest"
)

const gen int64 = 41

var seats10 = []string{"A1", "A2", "A3", "A4", "A5", "A6", "A7", "A8", "A9", "A10"}

type env struct {
	rdb  *redis.Client
	g    *redisgate.Gate
	show string
}

func setup(t *testing.T) env {
	t.Helper()
	rdb := redistest.Client(t)
	show := redistest.ShowID(t, rdb)
	g := redisgate.New(rdb)
	ctx := context.Background()
	if err := g.SetGeneration(ctx, gen); err != nil {
		t.Fatal(err)
	}
	if err := g.LoadLayout(ctx, show, seats10); err != nil {
		t.Fatal(err)
	}
	return env{rdb, g, show}
}

func (e env) params(user, hold string, seats ...string) redisgate.HoldParams {
	return redisgate.HoldParams{ShowID: e.show, UserID: user, HoldID: hold, SeatIDs: seats,
		ShowVersion: 3, Generation: gen, TTL: 5 * time.Minute, MaxSeats: 6, Now: time.Now()}
}

func (e env) mustHold(t *testing.T, user, hold string, seats ...string) {
	t.Helper()
	r, err := e.g.Hold(context.Background(), e.params(user, hold, seats...))
	if err != nil || !r.OK {
		t.Fatalf("hold %s: %+v err=%v", hold, r, err)
	}
}

func TestHoldSuccess(t *testing.T) {
	e := setup(t)
	ctx := context.Background()
	r, err := e.g.Hold(ctx, e.params("u1", "h1", "A1", "A2"))
	if err != nil || !r.OK || r.Counter != 1 {
		t.Fatalf("got %+v err=%v", r, err)
	}
	for _, s := range []string{"A1", "A2"} {
		k := fmt.Sprintf("hold:{%s}:%s", e.show, s)
		v := e.rdb.Get(ctx, k).Val()
		if v != `{"h":"h1","u":"u1"}` && v != `{"u":"u1","h":"h1"}` {
			t.Fatalf("%s = %q", k, v)
		}
		if ttl := e.rdb.PTTL(ctx, k).Val(); ttl < 4*time.Minute || ttl > 5*time.Minute {
			t.Fatalf("%s ttl = %v", k, ttl)
		}
	}
	rec := e.rdb.HGetAll(ctx, fmt.Sprintf("holdrec:{%s}:h1", e.show)).Val()
	if rec["userId"] != "u1" || rec["state"] != "HELD" || rec["generation"] != "41" || rec["seats"] != "A1,A2" || rec["renewals"] != "0" || rec["showVersion"] != "3" {
		t.Fatalf("record = %v", rec)
	}
	if ttl := e.rdb.PTTL(ctx, fmt.Sprintf("holdrec:{%s}:h1", e.show)).Val(); ttl <= 0 {
		t.Fatalf("holdrec ttl %v", ttl)
	}
	if got := e.rdb.Get(ctx, fmt.Sprintf("uhold:{%s}:u1", e.show)).Val(); got != "h1" {
		t.Fatalf("uhold = %q", got)
	}
	if ttl := e.rdb.PTTL(ctx, fmt.Sprintf("uhold:{%s}:u1", e.show)).Val(); ttl <= 0 {
		t.Fatalf("uhold ttl %v", ttl)
	}
	r2, _ := e.g.Hold(ctx, e.params("u2", "h2", "A3"))
	if !r2.OK || r2.Counter != 2 {
		t.Fatalf("second counter %+v", r2)
	}
}

func TestHoldValidationErrors(t *testing.T) {
	ctx := context.Background()
	tests := []struct {
		name    string
		prepare func(e env)
		mutate  func(p *redisgate.HoldParams)
		seats   []string
		want    string
	}{
		{"stale generation", nil, func(p *redisgate.HoldParams) { p.Generation = gen - 1 }, []string{"A1"}, "STALE_GENERATION"},
		{"missing sf:gen", func(e env) { e.rdb.Del(ctx, "sf:gen") }, nil, []string{"A1"}, "STALE_GENERATION"},
		{"layout not loaded", func(e env) { e.rdb.Del(ctx, fmt.Sprintf("layout:{%s}", e.show)) }, nil, []string{"A1"}, "LAYOUT_NOT_LOADED"},
		{"zero seats", nil, nil, nil, "CAP_EXCEEDED"},
		{"seven seats", nil, nil, seats10[:7], "CAP_EXCEEDED"},
		{"duplicate seat", nil, nil, []string{"A1", "A2", "A1"}, "DUPLICATE_SEAT"},
		{"unknown seat", nil, nil, []string{"A1", "Z99"}, "UNKNOWN_SEAT"},
		{"user already holding", func(e env) { e.mustHold(t, "u1", "h0", "A9") }, nil, []string{"A1"}, "ACTIVE_HOLD_EXISTS"},
	}
	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			e := setup(t)
			if tc.prepare != nil {
				tc.prepare(e)
			}
			before := len(redistest.KeysOf(t, e.rdb, e.show))
			p := e.params("u1", "h1", tc.seats...)
			if tc.mutate != nil {
				tc.mutate(&p)
			}
			r, err := e.g.Hold(ctx, p)
			if err != nil {
				t.Fatal(err)
			}
			if r.OK || r.Err != tc.want {
				t.Fatalf("got %+v want %s", r, tc.want)
			}
			if after := len(redistest.KeysOf(t, e.rdb, e.show)); after != before {
				t.Fatalf("validation failure wrote keys: %d -> %d", before, after)
			}
		})
	}
}

func TestHoldConflictWritesNothing(t *testing.T) {
	// Conflicts on the LAST seat (and on several) leave zero new keys and the
	// counter untouched: all-or-nothing.
	tests := []struct {
		name   string
		taken  []string
		req    []string
		failed []string
	}{
		{"last seat only", []string{"A4"}, []string{"A1", "A2", "A3", "A4"}, []string{"A4"}},
		{"first and last", []string{"A1", "A3"}, []string{"A1", "A2", "A3"}, []string{"A1", "A3"}},
		{"single seat", []string{"A5"}, []string{"A5"}, []string{"A5"}},
	}
	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			e := setup(t)
			ctx := context.Background()
			e.mustHold(t, "owner", "h-owner", tc.taken...)
			ctr := e.rdb.Get(ctx, fmt.Sprintf("ctr:{%s}", e.show)).Val()
			keysBefore := redistest.KeysOf(t, e.rdb, e.show)
			sort.Strings(keysBefore)

			r, err := e.g.Hold(ctx, e.params("u2", "h2", tc.req...))
			if err != nil {
				t.Fatal(err)
			}
			if r.OK || r.Err != "SEAT_HELD" {
				t.Fatalf("got %+v", r)
			}
			got := append([]string(nil), r.FailedSeats...)
			sort.Strings(got)
			if !reflect.DeepEqual(got, tc.failed) {
				t.Fatalf("failed seats = %v want %v", got, tc.failed)
			}
			keysAfter := redistest.KeysOf(t, e.rdb, e.show)
			sort.Strings(keysAfter)
			if !reflect.DeepEqual(keysBefore, keysAfter) {
				t.Fatalf("keys changed:\nbefore %v\nafter  %v", keysBefore, keysAfter)
			}
			if c := e.rdb.Get(ctx, fmt.Sprintf("ctr:{%s}", e.show)).Val(); c != ctr {
				t.Fatalf("counter %s -> %s", ctr, c)
			}
			// u2 can still hold a free seat afterwards: no uhold left behind.
			e.mustHold(t, "u2", "h2b", "A10")
		})
	}
}

func TestHoldRace200(t *testing.T) {
	const workers = 200
	for round := 0; round < 3; round++ {
		t.Run(fmt.Sprintf("round%d", round), func(t *testing.T) {
			e := setup(t)
			ctx := context.Background()
			// Overlapping 3-seat windows over 10 seats: contention on every seat.
			type outcome struct {
				hold  string
				seats []string
				res   redisgate.Result
				err   error
			}
			out := make([]outcome, workers)
			var wg sync.WaitGroup
			start := make(chan struct{})
			for i := 0; i < workers; i++ {
				wg.Add(1)
				go func(i int) {
					defer wg.Done()
					s := []string{seats10[i%10], seats10[(i+1)%10], seats10[(i+2)%10]}
					h := fmt.Sprintf("hold-%d", i)
					<-start
					r, err := e.g.Hold(ctx, e.params(fmt.Sprintf("user-%d", i), h, s...))
					out[i] = outcome{h, s, r, err}
				}(i)
			}
			close(start)
			wg.Wait()

			owners := map[string]string{} // seat -> holdId from the winners' claims
			winners := 0
			for _, o := range out {
				if o.err != nil {
					t.Fatal(o.err)
				}
				if !o.res.OK {
					if o.res.Err != "SEAT_HELD" {
						t.Fatalf("unexpected err %+v", o.res)
					}
					continue
				}
				winners++
				for _, s := range o.seats {
					if prev, dup := owners[s]; dup {
						t.Fatalf("seat %s won by both %s and %s", s, prev, o.hold)
					}
					owners[s] = o.hold
				}
			}
			if winners == 0 {
				t.Fatal("no winners")
			}
			// Redis agrees: every seat key names exactly the winner that claimed it,
			// and no key names a loser (no partial holds).
			for _, s := range seats10 {
				v := e.rdb.Get(ctx, fmt.Sprintf("hold:{%s}:%s", e.show, s)).Val()
				want, claimed := owners[s]
				if !claimed {
					if v != "" {
						t.Fatalf("seat %s unclaimed by winners but holds %q", s, v)
					}
					continue
				}
				if !strings.Contains(v, `"`+want+`"`) {
					t.Fatalf("seat %s = %q want holder %s", s, v, want)
				}
			}
			if c := e.rdb.Get(ctx, fmt.Sprintf("ctr:{%s}", e.show)).Val(); c != fmt.Sprint(winners) {
				t.Fatalf("counter %s != winners %d", c, winners)
			}
			// A winner owns ALL three of its seats in Redis.
			for _, o := range out {
				if !o.res.OK {
					continue
				}
				for _, s := range o.seats {
					if owners[s] != o.hold {
						t.Fatalf("partial hold: %s lacks %s", o.hold, s)
					}
				}
			}
		})
	}
}

func TestStateMachine(t *testing.T) {
	ctx := context.Background()
	type step func(e env) redisgate.Result
	renew := func(e env) redisgate.Result {
		r, err := e.g.Renew(ctx, e.show, "u1", "h1", gen, 5*time.Minute)
		if err != nil {
			t.Fatal(err)
		}
		return r
	}
	toReserving := func(e env) redisgate.Result {
		r, err := e.g.ToReserving(ctx, e.show, "u1", "h1", gen, 2*time.Minute)
		if err != nil {
			t.Fatal(err)
		}
		return r
	}
	toReserved := func(e env) redisgate.Result {
		r, err := e.g.ToReserved(ctx, e.show, "u1", "h1", gen, time.Now().Add(15*time.Minute))
		if err != nil {
			t.Fatal(err)
		}
		return r
	}
	abort := func(e env) redisgate.Result {
		r, err := e.g.AbortReserving(ctx, e.show, "u1", "h1", gen)
		if err != nil {
			t.Fatal(err)
		}
		return r
	}
	release := func(e env) redisgate.Result {
		r, err := e.g.Release(ctx, e.show, "u1", "h1", gen)
		if err != nil {
			t.Fatal(err)
		}
		return r
	}
	tests := []struct {
		name  string
		steps []step
		want  []string // expected Err per step ("" = ok)
	}{
		{"renew once ok, twice fails", []step{renew, renew}, []string{"", "RENEW_LIMIT"}},
		{"toReserving from HELD ok", []step{toReserving}, []string{""}},
		{"toReserving twice fails", []step{toReserving, toReserving}, []string{"", "BAD_STATE"}},
		{"toReserved requires RESERVING", []step{toReserved}, []string{"BAD_STATE"}},
		{"full path", []step{toReserving, toReserved}, []string{"", ""}},
		{"toReserving from RESERVED fails", []step{toReserving, toReserved, toReserving}, []string{"", "", "BAD_STATE"}},
		{"renew after RESERVING fails", []step{toReserving, renew}, []string{"", "BAD_STATE"}},
		{"abort only from RESERVING", []step{abort}, []string{"BAD_STATE"}},
		{"abort from RESERVING ok", []step{toReserving, abort}, []string{"", ""}},
		{"abort from RESERVED fails", []step{toReserving, toReserved, abort}, []string{"", "", "BAD_STATE"}},
		{"release after release is not found", []step{release, release}, []string{"", "HOLD_NOT_FOUND"}},
		{"renew after release fails", []step{release, renew}, []string{"", "HOLD_NOT_FOUND"}},
	}
	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			e := setup(t)
			e.mustHold(t, "u1", "h1", "A1", "A2")
			for i, s := range tc.steps {
				r := s(e)
				if r.Err != tc.want[i] || r.OK != (tc.want[i] == "") {
					t.Fatalf("step %d: %+v want err=%q", i, r, tc.want[i])
				}
			}
		})
	}
}

func TestTTLTransitions(t *testing.T) {
	e := setup(t)
	ctx := context.Background()
	e.mustHold(t, "u1", "h1", "A1", "A2")
	ttl := func() time.Duration { return e.rdb.PTTL(ctx, fmt.Sprintf("hold:{%s}:A2", e.show)).Val() }
	if _, err := e.g.ToReserving(ctx, e.show, "u1", "h1", gen, 90*time.Second); err != nil {
		t.Fatal(err)
	}
	if d := ttl(); d <= 60*time.Second || d > 90*time.Second {
		t.Fatalf("reserving ttl %v", d)
	}
	if d := e.rdb.PTTL(ctx, fmt.Sprintf("holdrec:{%s}:h1", e.show)).Val(); d <= 60*time.Second || d > 90*time.Second {
		t.Fatalf("holdrec ttl %v", d)
	}
	if r, _ := e.g.ToReserved(ctx, e.show, "u1", "h1", gen, time.Now().Add(20*time.Minute)); !r.OK {
		t.Fatalf("toReserved %+v", r)
	}
	if d := ttl(); d < 19*time.Minute || d > 20*time.Minute {
		t.Fatalf("reserved ttl %v", d)
	}
	if st := e.rdb.HGet(ctx, fmt.Sprintf("holdrec:{%s}:h1", e.show), "state").Val(); st != "RESERVED" {
		t.Fatalf("state %s", st)
	}
}

func TestOwnershipChecks(t *testing.T) {
	ctx := context.Background()
	tests := []struct {
		name string
		call func(e env) (redisgate.Result, error)
		want string
	}{
		{"wrong user", func(e env) (redisgate.Result, error) {
			return e.g.Renew(ctx, e.show, "intruder", "h1", gen, time.Minute)
		}, "NOT_OWNER"},
		{"wrong holdId", func(e env) (redisgate.Result, error) { return e.g.Release(ctx, e.show, "u1", "nope", gen) }, "HOLD_NOT_FOUND"},
		{"stale generation", func(e env) (redisgate.Result, error) { return e.g.Release(ctx, e.show, "u1", "h1", gen-1) }, "STALE_GENERATION"},
		{"stale generation reserving", func(e env) (redisgate.Result, error) {
			return e.g.ToReserving(ctx, e.show, "u1", "h1", gen-1, time.Minute)
		}, "STALE_GENERATION"},
	}
	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			e := setup(t)
			e.mustHold(t, "u1", "h1", "A1", "A2")
			r, err := tc.call(e)
			if err != nil {
				t.Fatal(err)
			}
			if r.OK || r.Err != tc.want {
				t.Fatalf("got %+v want %s", r, tc.want)
			}
			// Nothing was deleted or changed.
			if n := e.rdb.Exists(ctx, fmt.Sprintf("hold:{%s}:A1", e.show), fmt.Sprintf("hold:{%s}:A2", e.show),
				fmt.Sprintf("holdrec:{%s}:h1", e.show), fmt.Sprintf("uhold:{%s}:u1", e.show)).Val(); n != 4 {
				t.Fatalf("only %d of 4 keys remain", n)
			}
		})
	}
}

func TestOwnerMismatchRecord(t *testing.T) {
	// A caller with the right holdId but another userId must not act on it.
	e := setup(t)
	e.mustHold(t, "u1", "h1", "A1")
	// Make holdrec exist under the intruder's view: same holdId, other user.
	r, err := e.g.Release(context.Background(), e.show, "u2", "h1", gen)
	if err != nil {
		t.Fatal(err)
	}
	if r.OK || (r.Err != "NOT_OWNER" && r.Err != "HOLD_NOT_FOUND") {
		t.Fatalf("got %+v", r)
	}
	if e.rdb.Exists(context.Background(), fmt.Sprintf("hold:{%s}:A1", e.show)).Val() != 1 {
		t.Fatal("seat key deleted by non-owner")
	}
}

func TestReleaseDeletesOwnKeys(t *testing.T) {
	e := setup(t)
	ctx := context.Background()
	e.mustHold(t, "u1", "h1", "A1", "A2")
	r, err := e.g.Release(ctx, e.show, "u1", "h1", gen)
	if err != nil || !r.OK {
		t.Fatalf("%+v %v", r, err)
	}
	if left := redistest.KeysOf(t, e.rdb, e.show); len(left) != 2 { // layout + ctr only
		t.Fatalf("keys left: %v", left)
	}
	// Seats are free again for another user.
	e.mustHold(t, "u2", "h2", "A1", "A2")
}

func TestStaleReleaseKeepsNewOwner(t *testing.T) {
	// h1 holds A1,A2. A1 expires (simulated by deleting its key) and h2 takes
	// it. A late Release from h1 must not delete h2's key, but still clears
	// h1's own remaining key and records.
	e := setup(t)
	ctx := context.Background()
	e.mustHold(t, "u1", "h1", "A1", "A2")
	a1 := fmt.Sprintf("hold:{%s}:A1", e.show)
	e.rdb.Del(ctx, a1)
	e.mustHold(t, "u2", "h2", "A1")

	r, err := e.g.Release(ctx, e.show, "u1", "h1", gen)
	if err != nil || !r.OK {
		t.Fatalf("release: %+v %v", r, err)
	}
	if v := e.rdb.Get(ctx, a1).Val(); !strings.Contains(v, `"h2"`) {
		t.Fatalf("new owner's key was clobbered: %q", v)
	}
	if e.rdb.Exists(ctx, fmt.Sprintf("hold:{%s}:A2", e.show)).Val() != 0 {
		t.Fatal("h1's own seat key should be gone")
	}
	if e.rdb.Exists(ctx, fmt.Sprintf("holdrec:{%s}:h1", e.show), fmt.Sprintf("uhold:{%s}:u1", e.show)).Val() != 0 {
		t.Fatal("h1 records should be gone")
	}
	if e.rdb.Get(ctx, fmt.Sprintf("uhold:{%s}:u2", e.show)).Val() != "h2" {
		t.Fatal("h2's uhold clobbered")
	}
}

func TestStateChangeRequiresAllSeatKeys(t *testing.T) {
	// If any seat key was lost/taken, Renew/ToReserving must refuse and change nothing.
	tests := []struct {
		name string
		call func(e env) (redisgate.Result, error)
	}{
		{"renew", func(e env) (redisgate.Result, error) {
			return e.g.Renew(context.Background(), e.show, "u1", "h1", gen, time.Minute)
		}},
		{"toReserving", func(e env) (redisgate.Result, error) {
			return e.g.ToReserving(context.Background(), e.show, "u1", "h1", gen, time.Minute)
		}},
	}
	for _, tc := range tests {
		for _, takeover := range []bool{false, true} {
			t.Run(fmt.Sprintf("%s/takeover=%v", tc.name, takeover), func(t *testing.T) {
				e := setup(t)
				ctx := context.Background()
				e.mustHold(t, "u1", "h1", "A1", "A2")
				a2 := fmt.Sprintf("hold:{%s}:A2", e.show)
				e.rdb.Del(ctx, a2)
				if takeover {
					e.mustHold(t, "u2", "h2", "A2")
				}
				r, err := tc.call(e)
				if err != nil {
					t.Fatal(err)
				}
				if r.OK || r.Err != "HOLD_LOST" {
					t.Fatalf("got %+v", r)
				}
				if st := e.rdb.HGet(ctx, fmt.Sprintf("holdrec:{%s}:h1", e.show), "state").Val(); st != "HELD" {
					t.Fatalf("state changed to %s", st)
				}
			})
		}
	}
}

func TestSeatStatesAndLayout(t *testing.T) {
	e := setup(t)
	ctx := context.Background()
	e.mustHold(t, "u1", "h1", "A2")
	got, err := e.g.SeatStates(ctx, e.show, []string{"A1", "A2", "A3"})
	if err != nil {
		t.Fatal(err)
	}
	want := map[string]string{"A1": "FREE", "A2": "HELD", "A3": "FREE"}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("got %v", got)
	}
	// Reloading the layout replaces the set.
	if err := e.g.LoadLayout(ctx, e.show, []string{"B1"}); err != nil {
		t.Fatal(err)
	}
	if r, _ := e.g.Hold(ctx, e.params("u2", "h2", "A1")); r.Err != "UNKNOWN_SEAT" {
		t.Fatalf("got %+v", r)
	}
}
