//go:build integration

package redisgate_test

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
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
	if rec["userId"] != "u1" || rec["state"] != "HELD" || rec["generation"] != "41" || rec["seats"] != "A1,A2" || rec["renewals"] != "0" || rec["showVersion"] != "3" || rec["counter"] != "1" {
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
	if r.OK || r.Err != "NOT_OWNER" {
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

// runScript executes a script file directly (bypassing the Go wrapper's own
// argument checks) so the Lua-layer validation is tested on its own.
func runScript(t *testing.T, e env, file, user, hold string, gen int64, ms int64, seats ...string) redisgate.Result {
	t.Helper()
	b, err := os.ReadFile("scripts/" + file)
	if err != nil {
		t.Fatal(err)
	}
	keys := []string{"sf:gen", fmt.Sprintf("uhold:{%s}:%s", e.show, user), fmt.Sprintf("holdrec:{%s}:%s", e.show, hold)}
	args := []any{gen, user, hold, ms, time.Now().UnixMilli()}
	for _, s := range seats {
		keys = append(keys, fmt.Sprintf("hold:{%s}:%s", e.show, s))
		args = append(args, s)
	}
	txt, err := redis.NewScript(string(b)).Run(context.Background(), e.rdb, keys, args...).Text()
	if err != nil {
		t.Fatal(err)
	}
	var r redisgate.Result
	if err := json.Unmarshal([]byte(txt), &r); err != nil {
		t.Fatal(err)
	}
	return r
}

func (e env) k(format string, a ...any) string { return fmt.Sprintf(format, a...) }

func TestHoldMismatchScriptLevel(t *testing.T) {
	e := setup(t)
	e.mustHold(t, "u1", "h1", "A1", "A2")
	for _, f := range []string{"renew.lua", "to_reserving.lua", "release.lua"} {
		r := runScript(t, e, f, "u1", "h1", gen, 60000, "A1") // record says A1,A2
		if r.OK || r.Err != "HOLD_MISMATCH" {
			t.Fatalf("%s: %+v", f, r)
		}
	}
	if e.rdb.Exists(context.Background(), e.k("hold:{%s}:A1", e.show), e.k("hold:{%s}:A2", e.show)).Val() != 2 {
		t.Fatal("mismatch must not delete anything")
	}
}

func TestTakeoverKeepsOtherHoldUntouched(t *testing.T) {
	ctx := context.Background()
	for _, op := range []string{"toReserved", "abort", "release"} {
		t.Run(op, func(t *testing.T) {
			e := setup(t)
			e.mustHold(t, "u1", "h1", "A1", "A2")
			if r, _ := e.g.ToReserving(ctx, e.show, "u1", "h1", gen, time.Minute); !r.OK {
				t.Fatalf("%+v", r)
			}
			a2 := e.k("hold:{%s}:A2", e.show)
			e.rdb.Del(ctx, a2)
			e.mustHold(t, "u2", "h2", "A2")
			otherBefore := e.rdb.Get(ctx, a2).Val()

			var r redisgate.Result
			switch op {
			case "toReserved":
				r, _ = e.g.ToReserved(ctx, e.show, "u1", "h1", gen, time.Now().Add(time.Hour))
				if r.OK || r.Err != "HOLD_LOST" {
					t.Fatalf("%+v", r)
				}
			case "abort":
				r, _ = e.g.AbortReserving(ctx, e.show, "u1", "h1", gen)
			case "release":
				r, _ = e.g.Release(ctx, e.show, "u1", "h1", gen)
			}
			if op != "toReserved" && !r.OK {
				t.Fatalf("%+v", r)
			}
			if got := e.rdb.Get(ctx, a2).Val(); got != otherBefore || !strings.Contains(got, `"h2"`) {
				t.Fatalf("h2 seat key changed: %q", got)
			}
			if e.rdb.Exists(ctx, e.k("holdrec:{%s}:h2", e.show), e.k("uhold:{%s}:u2", e.show)).Val() != 2 {
				t.Fatal("h2 records touched")
			}
			if st := e.rdb.HGet(ctx, e.k("holdrec:{%s}:h2", e.show), "state").Val(); st != "HELD" {
				t.Fatalf("h2 state %s", st)
			}
			if op == "toReserved" {
				if st := e.rdb.HGet(ctx, e.k("holdrec:{%s}:h1", e.show), "state").Val(); st != "RESERVING" {
					t.Fatalf("h1 state changed to %s", st)
				}
			} else if e.rdb.Exists(ctx, e.k("hold:{%s}:A1", e.show), e.k("holdrec:{%s}:h1", e.show)).Val() != 0 {
				t.Fatal("h1's own keys should be cleaned")
			}
		})
	}
}

func TestReleaseFromReservingAndReserved(t *testing.T) {
	ctx := context.Background()
	for _, toReserved := range []bool{false, true} {
		t.Run(fmt.Sprintf("reserved=%v", toReserved), func(t *testing.T) {
			e := setup(t)
			e.mustHold(t, "u1", "h1", "A1", "A2")
			e.g.ToReserving(ctx, e.show, "u1", "h1", gen, time.Minute)
			if toReserved {
				if r, _ := e.g.ToReserved(ctx, e.show, "u1", "h1", gen, time.Now().Add(time.Hour)); !r.OK {
					t.Fatalf("%+v", r)
				}
			}
			if r, err := e.g.Release(ctx, e.show, "u1", "h1", gen); err != nil || !r.OK {
				t.Fatalf("%+v %v", r, err)
			}
			if left := redistest.KeysOf(t, e.rdb, e.show); len(left) != 2 {
				t.Fatalf("keys left: %v", left)
			}
		})
	}
}

func TestRenewExtendsTTL(t *testing.T) {
	e := setup(t)
	ctx := context.Background()
	p := e.params("u1", "h1", "A1", "A2")
	p.TTL = 2 * time.Minute
	if r, _ := e.g.Hold(ctx, p); !r.OK {
		t.Fatalf("%+v", r)
	}
	before := e.rdb.PTTL(ctx, e.k("hold:{%s}:A1", e.show)).Val()
	if r, err := e.g.Renew(ctx, e.show, "u1", "h1", gen, 5*time.Minute); err != nil || !r.OK {
		t.Fatalf("%+v %v", r, err)
	}
	for _, k := range []string{e.k("hold:{%s}:A1", e.show), e.k("hold:{%s}:A2", e.show), e.k("holdrec:{%s}:h1", e.show), e.k("uhold:{%s}:u1", e.show)} {
		if after := e.rdb.PTTL(ctx, k).Val(); after <= before+2*time.Minute {
			t.Fatalf("%s ttl %v did not grow from %v", k, after, before)
		}
	}
	if r, _ := e.g.Renew(ctx, e.show, "u1", "h1", gen, 5*time.Minute); r.OK || r.Err != "RENEW_LIMIT" {
		t.Fatalf("second renew %+v", r)
	}
}

func TestBadArgsLeaveStateUnchanged(t *testing.T) {
	ctx := context.Background()
	wrapper := map[string]func(e env) (redisgate.Result, error){
		"renew ttl 0":     func(e env) (redisgate.Result, error) { return e.g.Renew(ctx, e.show, "u1", "h1", gen, 0) },
		"renew ttl<0":     func(e env) (redisgate.Result, error) { return e.g.Renew(ctx, e.show, "u1", "h1", gen, -time.Second) },
		"reserving ttl 0": func(e env) (redisgate.Result, error) { return e.g.ToReserving(ctx, e.show, "u1", "h1", gen, 0) },
		"reserving ttl<0": func(e env) (redisgate.Result, error) { return e.g.ToReserving(ctx, e.show, "u1", "h1", gen, -1) },
	}
	scripts := map[string]func(e env) redisgate.Result{
		"script renew 0":  func(e env) redisgate.Result { return runScript(t, e, "renew.lua", "u1", "h1", gen, 0, "A1", "A2") },
		"script renew -5": func(e env) redisgate.Result { return runScript(t, e, "renew.lua", "u1", "h1", gen, -5, "A1", "A2") },
		"script reserving 0": func(e env) redisgate.Result {
			return runScript(t, e, "to_reserving.lua", "u1", "h1", gen, 0, "A1", "A2")
		},
		"script reserving -1": func(e env) redisgate.Result {
			return runScript(t, e, "to_reserving.lua", "u1", "h1", gen, -1, "A1", "A2")
		},
	}
	snapshot := func(e env) (string, string, time.Duration, time.Duration) {
		return e.rdb.HGet(ctx, e.k("holdrec:{%s}:h1", e.show), "state").Val(),
			e.rdb.HGet(ctx, e.k("holdrec:{%s}:h1", e.show), "renewals").Val(),
			e.rdb.PTTL(ctx, e.k("holdrec:{%s}:h1", e.show)).Val(), e.rdb.PTTL(ctx, e.k("hold:{%s}:A1", e.show)).Val()
	}
	check := func(t *testing.T, e env, r redisgate.Result) {
		t.Helper()
		if r.OK || r.Err != "BAD_ARGS" {
			t.Fatalf("got %+v", r)
		}
		st, ren, recTTL, seatTTL := snapshot(e)
		if st != "HELD" || ren != "0" || recTTL <= 4*time.Minute || seatTTL <= 4*time.Minute {
			t.Fatalf("state changed: %s %s %v %v", st, ren, recTTL, seatTTL)
		}
		if e.rdb.Exists(ctx, e.k("hold:{%s}:A1", e.show), e.k("hold:{%s}:A2", e.show), e.k("uhold:{%s}:u1", e.show)).Val() != 3 {
			t.Fatal("keys lost")
		}
	}
	for name, f := range wrapper {
		t.Run(name, func(t *testing.T) {
			e := setup(t)
			e.mustHold(t, "u1", "h1", "A1", "A2")
			r, err := f(e)
			if err != nil {
				t.Fatal(err)
			}
			check(t, e, r)
		})
	}
	for name, f := range scripts {
		t.Run(name, func(t *testing.T) {
			e := setup(t)
			e.mustHold(t, "u1", "h1", "A1", "A2")
			check(t, e, f(e))
		})
	}
	t.Run("toReserved past until (wrapper and script)", func(t *testing.T) {
		e := setup(t)
		e.mustHold(t, "u1", "h1", "A1", "A2")
		e.g.ToReserving(ctx, e.show, "u1", "h1", gen, 4*time.Minute+50*time.Second)
		past := time.Now().Add(-time.Second)
		r, err := e.g.ToReserved(ctx, e.show, "u1", "h1", gen, past)
		if err != nil || r.OK || r.Err != "BAD_ARGS" {
			t.Fatalf("wrapper %+v %v", r, err)
		}
		for _, ms := range []int64{past.UnixMilli(), 0, -1} {
			if r := runScript(t, e, "to_reserved.lua", "u1", "h1", gen, ms, "A1", "A2"); r.OK || r.Err != "BAD_ARGS" {
				t.Fatalf("script ms=%d %+v", ms, r)
			}
		}
		if st := e.rdb.HGet(ctx, e.k("holdrec:{%s}:h1", e.show), "state").Val(); st != "RESERVING" {
			t.Fatalf("state %s", st)
		}
		if e.rdb.PTTL(ctx, e.k("holdrec:{%s}:h1", e.show)).Val() <= 0 || e.rdb.Exists(ctx, e.k("hold:{%s}:A1", e.show)).Val() != 1 {
			t.Fatal("keys expired or lost")
		}
	})
	t.Run("hold ttl<=0", func(t *testing.T) {
		for _, ttl := range []time.Duration{0, -time.Minute} {
			e := setup(t)
			before := len(redistest.KeysOf(t, e.rdb, e.show))
			p := e.params("u1", "h1", "A1")
			p.TTL = ttl
			r, err := e.g.Hold(ctx, p)
			if err != nil || r.OK || r.Err != "BAD_ARGS" {
				t.Fatalf("%+v %v", r, err)
			}
			if len(redistest.KeysOf(t, e.rdb, e.show)) != before {
				t.Fatal("wrote keys")
			}
		}
	})
	t.Run("hold script ttl<=0", func(t *testing.T) {
		e := setup(t)
		b, _ := os.ReadFile("scripts/hold.lua")
		keys := []string{"sf:gen", e.k("layout:{%s}", e.show), e.k("ctr:{%s}", e.show), e.k("uhold:{%s}:u1", e.show), e.k("holdrec:{%s}:h1", e.show), e.k("hold:{%s}:A1", e.show)}
		for _, ttl := range []int64{0, -5} {
			txt, err := redis.NewScript(string(b)).Run(ctx, e.rdb, keys, gen, "u1", "h1", ttl, time.Now().UnixMilli(), 6, 3, "A1").Text()
			if err != nil || !strings.Contains(txt, "BAD_ARGS") {
				t.Fatalf("%q %v", txt, err)
			}
		}
		if len(redistest.KeysOf(t, e.rdb, e.show)) != 1 { // layout only
			t.Fatal("wrote keys")
		}
	})
}

func TestUnsafeIdentifiersRejected(t *testing.T) {
	ctx := context.Background()
	tests := []struct {
		name   string
		mutate func(p *redisgate.HoldParams)
	}{
		{"empty seat", func(p *redisgate.HoldParams) { p.SeatIDs = []string{"A1", ""} }},
		{"comma in seat", func(p *redisgate.HoldParams) { p.SeatIDs = []string{"A1,A2"} }},
		{"empty show", func(p *redisgate.HoldParams) { p.ShowID = "" }},
		{"brace in show", func(p *redisgate.HoldParams) { p.ShowID = "s{1}" }},
		{"close brace in show", func(p *redisgate.HoldParams) { p.ShowID = "s}" }},
		{"comma in show", func(p *redisgate.HoldParams) { p.ShowID = "s,1" }},
		{"empty user", func(p *redisgate.HoldParams) { p.UserID = "" }},
		{"brace in user", func(p *redisgate.HoldParams) { p.UserID = "u{" }},
		{"comma in user", func(p *redisgate.HoldParams) { p.UserID = "u,1" }},
		{"empty hold", func(p *redisgate.HoldParams) { p.HoldID = "" }},
		{"brace in hold", func(p *redisgate.HoldParams) { p.HoldID = "h}" }},
		{"comma in hold", func(p *redisgate.HoldParams) { p.HoldID = "h,1" }},
	}
	for _, tc := range tests {
		t.Run("hold/"+tc.name, func(t *testing.T) {
			e := setup(t)
			p := e.params("u1", "h1", "A1")
			tc.mutate(&p)
			_, err := e.g.Hold(ctx, p)
			if !errors.Is(err, redisgate.ErrBadIdentifier) {
				t.Fatalf("err = %v", err)
			}
		})
	}
	layouts := []struct {
		name  string
		show  string
		seats []string
	}{
		{"empty seat", "", []string{"A1"}},
		{"empty seat id", "s1", []string{""}},
		{"comma seat", "s1", []string{"A,1"}},
		{"brace show", "s{", []string{"A1"}},
	}
	for _, tc := range layouts {
		t.Run("layout/"+tc.name, func(t *testing.T) {
			e := setup(t)
			if err := e.g.LoadLayout(ctx, tc.show, tc.seats); !errors.Is(err, redisgate.ErrBadIdentifier) {
				t.Fatalf("err = %v", err)
			}
		})
	}
	t.Run("follow-ups", func(t *testing.T) {
		e := setup(t)
		for _, c := range [][3]string{{"s{", "u", "h"}, {"s", "", "h"}, {"s", "u", "h,"}} {
			if _, err := e.g.Release(ctx, c[0], c[1], c[2], gen); !errors.Is(err, redisgate.ErrBadIdentifier) {
				t.Fatalf("%v: %v", c, err)
			}
		}
	})
}

func escGlob(s string) string {
	return strings.NewReplacer(`*`, `\*`, `?`, `\?`, `[`, `\[`, `]`, `\]`).Replace(s)
}

func TestInvalidateHoldsExactShowOnly(t *testing.T) {
	rdb := redistest.Client(t)
	g := redisgate.New(rdb)
	ctx := context.Background()
	if err := g.SetGeneration(ctx, gen); err != nil {
		t.Fatal(err)
	}
	base := redistest.ShowID(t, rdb) // unique suffix; its cleanup only covers {base}
	// weird ids and lookalikes that an unescaped glob would also match
	pairs := [][2]string{
		{"a*" + base, "azz" + base},
		{"c?" + base, "cq" + base},
		{"e[ab]" + base, "ea" + base},
	}
	var all []string
	for _, p := range pairs {
		all = append(all, p[0], p[1])
	}
	t.Cleanup(func() {
		for _, s := range all {
			var cur uint64
			for {
				keys, next, err := rdb.Scan(context.Background(), cur, "*{"+escGlob(s)+"}*", 500).Result()
				if err != nil {
					return
				}
				if len(keys) > 0 {
					rdb.Del(context.Background(), keys...)
				}
				if cur = next; cur == 0 {
					break
				}
			}
		}
	})
	hold := func(show, user string, ver int64, seat string) {
		t.Helper()
		p := redisgate.HoldParams{ShowID: show, UserID: user, HoldID: "h-" + user, SeatIDs: []string{seat},
			ShowVersion: ver, Generation: gen, TTL: 5 * time.Minute, MaxSeats: 6, Now: time.Now()}
		if r, err := g.Hold(ctx, p); err != nil || !r.OK {
			t.Fatalf("hold %s: %+v %v", show, r, err)
		}
	}
	for _, s := range all {
		if err := g.LoadLayout(ctx, s, seats10); err != nil {
			t.Fatal(err)
		}
		hold(s, "u1", 3, "A1")
	}
	exists := func(show string) int64 {
		n, _ := rdb.Exists(ctx, "hold:{"+show+"}:A1", "holdrec:{"+show+"}:h-u1", "uhold:{"+show+"}:u1").Result()
		return n
	}
	for _, p := range pairs {
		if n, err := g.InvalidateHolds(ctx, p[0], 4, false); err != nil || n != 1 {
			t.Fatalf("invalidate %q: n=%d err=%v", p[0], n, err)
		}
		if exists(p[0]) != 0 {
			t.Fatalf("%q keys survived", p[0])
		}
		if exists(p[1]) != 3 {
			t.Fatalf("lookalike %q was touched", p[1])
		}
	}
	if _, err := g.InvalidateHolds(ctx, `a\b`, 1, true); !errors.Is(err, redisgate.ErrBadIdentifier) {
		t.Fatalf("backslash id: %v", err)
	}
}

func TestInvalidateHoldsIsVersionSelective(t *testing.T) {
	e := setup(t)
	ctx := context.Background()
	hold := func(user string, ver int64, seat string) {
		p := e.params(user, "h-"+user, seat)
		p.ShowVersion = ver
		if r, err := e.g.Hold(ctx, p); err != nil || !r.OK {
			t.Fatalf("hold: %+v %v", r, err)
		}
	}
	hold("old", 3, "A1")
	hold("cur", 4, "A2")
	if n, err := e.g.InvalidateHolds(ctx, e.show, 4, false); err != nil || n != 1 {
		t.Fatalf("n=%d err=%v", n, err)
	}
	if n, _ := e.rdb.Exists(ctx, "hold:{"+e.show+"}:A1", "uhold:{"+e.show+"}:old").Result(); n != 0 {
		t.Fatal("stale hold survived")
	}
	if n, _ := e.rdb.Exists(ctx, "hold:{"+e.show+"}:A2", "holdrec:{"+e.show+"}:h-cur", "uhold:{"+e.show+"}:cur").Result(); n != 3 {
		t.Fatal("current-version hold was removed")
	}
	if n, err := e.g.InvalidateHolds(ctx, e.show, 4, false); err != nil || n != 0 {
		t.Fatalf("not idempotent: n=%d err=%v", n, err)
	}
	if n, err := e.g.InvalidateHolds(ctx, e.show, 4, true); err != nil || n != 1 {
		t.Fatalf("all: n=%d err=%v", n, err)
	}
	if _, err := e.rdb.Get(ctx, "ctr:{"+e.show+"}").Result(); err != nil {
		t.Fatal("counter must survive")
	}
}

func TestActiveHoldIsReadOnlyAndOwnerScoped(t *testing.T) {
	e := setup(t)
	ctx := context.Background()
	if _, ok, err := e.g.ActiveHold(ctx, e.show, "u1"); err != nil || ok {
		t.Fatalf("no hold: ok=%v err=%v", ok, err)
	}
	r, _ := e.g.Hold(ctx, e.params("u1", "h1", "A1", "A2"))
	if !r.OK {
		t.Fatal(r)
	}
	before := redistest.KeysOf(t, e.rdb, e.show)
	info, ok, err := e.g.ActiveHold(ctx, e.show, "u1")
	if err != nil || !ok || info.HoldID != "h1" || info.State != "HELD" || info.Counter != r.Counter ||
		info.Generation != 41 || info.ShowVersion != 3 || len(info.SeatIDs) != 2 || info.ExpiresAt.Before(time.Now()) {
		t.Fatalf("info=%+v ok=%v err=%v", info, ok, err)
	}
	if _, ok, _ := e.g.ActiveHold(ctx, e.show, "u2"); ok {
		t.Fatal("another user must not see u1's hold")
	}
	if after := redistest.KeysOf(t, e.rdb, e.show); len(after) != len(before) {
		t.Fatalf("ActiveHold wrote keys: %v -> %v", before, after)
	}
	if _, _, err := e.g.ActiveHold(ctx, e.show, "bad{user"); !errors.Is(err, redisgate.ErrBadIdentifier) {
		t.Fatalf("err=%v", err)
	}
}

// keyTTLs reads the TTL of every key of hold h1 of u1 on A1,A2.
func (e env) keyTTLs() map[string]time.Duration {
	out := map[string]time.Duration{}
	for _, k := range []string{e.k("hold:{%s}:A1", e.show), e.k("hold:{%s}:A2", e.show), e.k("holdrec:{%s}:h1", e.show), e.k("uhold:{%s}:u1", e.show)} {
		out[k] = e.rdb.PTTL(context.Background(), k).Val()
	}
	return out
}

func (e env) mustReserving(t *testing.T) string {
	t.Helper()
	r, err := e.g.ToReserving(context.Background(), e.show, "u1", "h1", gen, 30*time.Second)
	if err != nil || !r.OK || r.Attempt == "" {
		t.Fatalf("toReserving: %+v %v", r, err)
	}
	return r.Attempt
}

func TestRestoreHeldPutsTheOriginalHoldBack(t *testing.T) {
	e := setup(t)
	ctx := context.Background()
	e.mustHold(t, "u1", "h1", "A1", "A2")
	if r, err := e.g.Renew(ctx, e.show, "u1", "h1", gen, 4*time.Minute); err != nil || !r.OK {
		t.Fatalf("renew: %+v %v", r, err)
	}
	rec := e.k("holdrec:{%s}:h1", e.show)
	expiresAt := e.rdb.HGet(ctx, rec, "expiresAt").Val()
	before := e.keyTTLs()
	attempt := e.mustReserving(t)

	r, err := e.g.RestoreHeld(ctx, e.show, "u1", "h1", gen, attempt)
	if err != nil || !r.OK {
		t.Fatalf("restore: %+v %v", r, err)
	}
	got := e.rdb.HGetAll(ctx, rec).Val()
	if got["state"] != "HELD" || got["expiresAt"] != expiresAt || got["renewals"] != "1" {
		t.Fatalf("record %v, want HELD expiresAt=%s renewals=1", got, expiresAt)
	}
	for _, f := range []string{"attempt", "heldUntilMs", "heldExpiresAt"} {
		if _, ok := got[f]; ok {
			t.Fatalf("temporary field %s left in %v", f, got)
		}
	}
	for k, ttl := range e.keyTTLs() {
		if ttl > before[k] || before[k]-ttl > 2*time.Second {
			t.Fatalf("%s ttl %v, was %v before ToReserving", k, ttl, before[k])
		}
	}
	e.mustReserving(t) // the hold is usable again
}

func TestRestoreHeldRefusals(t *testing.T) {
	ctx := context.Background()
	restore := func(t *testing.T, e env, user string, g int64, attempt string) redisgate.Result {
		t.Helper()
		r, err := e.g.RestoreHeld(ctx, e.show, user, "h1", g, attempt)
		if err != nil {
			t.Fatal(err)
		}
		return r
	}
	for _, tc := range []struct {
		name      string
		prepare   func(t *testing.T, e env) string // returns the attempt to restore with
		user      string
		gen       int64
		want      string
		wantState string
	}{
		{"wrong attempt", func(t *testing.T, e env) string { e.mustReserving(t); return "someone-else" }, "u1", gen, "NOT_ATTEMPT", "RESERVING"},
		{"empty attempt", func(t *testing.T, e env) string { e.mustReserving(t); return "" }, "u1", gen, "NOT_ATTEMPT", "RESERVING"},
		{"HELD", func(*testing.T, env) string { return "x" }, "u1", gen, "BAD_STATE", "HELD"},
		{"RESERVED", func(t *testing.T, e env) string {
			a := e.mustReserving(t)
			if r, err := e.g.ToReserved(ctx, e.show, "u1", "h1", gen, time.Now().Add(10*time.Minute)); err != nil || !r.OK {
				t.Fatalf("%+v %v", r, err)
			}
			return a
		}, "u1", gen, "BAD_STATE", "RESERVED"},
		{"stale generation", func(t *testing.T, e env) string { return e.mustReserving(t) }, "u1", gen - 1, "STALE_GENERATION", "RESERVING"},
		{"generation moved on", func(t *testing.T, e env) string {
			a := e.mustReserving(t)
			if err := e.g.SetGeneration(ctx, gen+1); err != nil {
				t.Fatal(err)
			}
			return a
		}, "u1", gen, "STALE_GENERATION", "RESERVING"},
		{"not owner", func(t *testing.T, e env) string { return e.mustReserving(t) }, "u2", gen, "NOT_OWNER", "RESERVING"},
		{"lost seat key", func(t *testing.T, e env) string {
			a := e.mustReserving(t)
			e.rdb.Del(ctx, e.k("hold:{%s}:A2", e.show))
			return a
		}, "u1", gen, "HOLD_LOST", "RESERVING"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			e := setup(t)
			e.mustHold(t, "u1", "h1", "A1", "A2")
			attempt := tc.prepare(t, e)
			rec := e.k("holdrec:{%s}:h1", e.show)
			fields := e.rdb.HGetAll(ctx, rec).Val()
			before := e.keyTTLs()
			if r := restore(t, e, tc.user, tc.gen, attempt); r.OK || r.Err != tc.want {
				t.Fatalf("got %+v want %s", r, tc.want)
			}
			after := e.rdb.HGetAll(ctx, rec).Val()
			if after["state"] != tc.wantState || !reflect.DeepEqual(after, fields) {
				t.Fatalf("record changed: %v -> %v", fields, after)
			}
			for k, ttl := range e.keyTTLs() {
				if ttl > before[k] || before[k]-ttl > 2*time.Second {
					t.Fatalf("%s ttl changed %v -> %v", k, before[k], ttl)
				}
			}
		})
	}
	t.Run("unknown hold", func(t *testing.T) {
		e := setup(t)
		if r := restore(t, e, "u1", gen, "x"); r.OK || r.Err != "HOLD_NOT_FOUND" {
			t.Fatalf("got %+v", r)
		}
	})
	t.Run("seat list mismatch (script level)", func(t *testing.T) {
		e := setup(t)
		e.mustHold(t, "u1", "h1", "A1", "A2")
		attempt := e.mustReserving(t)
		// runScript passes its first "seat" as ARGV[6], which is the attempt id.
		if r := runScript(t, e, "restore_held.lua", "u1", "h1", gen, 0, attempt, "A1"); r.OK || r.Err != "HOLD_MISMATCH" {
			t.Fatalf("got %+v", r)
		}
	})
}

// A hold whose original expiry passed while it was RESERVING is removed, never revived.
func TestRestoreHeldRemovesAnExpiredHold(t *testing.T) {
	e := setup(t)
	ctx := context.Background()
	p := e.params("u1", "h1", "A1", "A2")
	p.TTL = 200 * time.Millisecond
	if r, err := e.g.Hold(ctx, p); err != nil || !r.OK {
		t.Fatalf("hold: %+v %v", r, err)
	}
	attempt := e.mustReserving(t)
	time.Sleep(300 * time.Millisecond)
	r, err := e.g.RestoreHeld(ctx, e.show, "u1", "h1", gen, attempt)
	if err != nil || r.OK || r.Err != "EXPIRED" {
		t.Fatalf("got %+v %v", r, err)
	}
	for k := range e.keyTTLs() {
		if e.rdb.Exists(ctx, k).Val() != 0 {
			t.Fatalf("%s still exists", k)
		}
	}
}

// A client retry re-sends to_reserving.lua with the same attempt id after the
// first send ran: it must answer ok and write nothing. Only a raw script call can
// repeat an attempt id (the Gate makes a new one per call).
func TestToReservingReSendOfTheSameAttempt(t *testing.T) {
	ctx := context.Background()
	b, err := os.ReadFile("scripts/to_reserving.lua")
	if err != nil {
		t.Fatal(err)
	}
	send := func(t *testing.T, e env, attempt string, ttl time.Duration) redisgate.Result {
		t.Helper()
		keys := []string{"sf:gen", e.k("uhold:{%s}:u1", e.show), e.k("holdrec:{%s}:h1", e.show), e.k("hold:{%s}:A1", e.show), e.k("hold:{%s}:A2", e.show)}
		txt, err := redis.NewScript(string(b)).Run(ctx, e.rdb, keys, gen, "u1", "h1", ttl.Milliseconds(), time.Now().UnixMilli(), attempt, "A1", "A2").Text()
		if err != nil {
			t.Fatal(err)
		}
		var r redisgate.Result
		if err := json.Unmarshal([]byte(txt), &r); err != nil {
			t.Fatal(err)
		}
		return r
	}
	first := func(t *testing.T) env {
		t.Helper()
		e := setup(t)
		e.mustHold(t, "u1", "h1", "A1", "A2")
		if r := send(t, e, "att-1", 30*time.Second); !r.OK {
			t.Fatalf("first send: %+v", r)
		}
		return e
	}

	t.Run("same attempt is ok and writes nothing", func(t *testing.T) {
		e := first(t)
		rec := e.k("holdrec:{%s}:h1", e.show)
		fields, before := e.rdb.HGetAll(ctx, rec).Val(), e.keyTTLs()
		time.Sleep(50 * time.Millisecond)
		if r := send(t, e, "att-1", 2*time.Minute); !r.OK {
			t.Fatalf("re-send: %+v", r)
		}
		if after := e.rdb.HGetAll(ctx, rec).Val(); !reflect.DeepEqual(after, fields) {
			t.Fatalf("re-send wrote the record: %v -> %v", fields, after)
		}
		for k, ttl := range e.keyTTLs() {
			if ttl > before[k] {
				t.Fatalf("%s ttl extended %v -> %v", k, before[k], ttl)
			}
		}
	})
	t.Run("another attempt is refused", func(t *testing.T) {
		e := first(t)
		if r := send(t, e, "att-2", 30*time.Second); r.OK || r.Err != "BAD_STATE" {
			t.Fatalf("got %+v", r)
		}
	})
	t.Run("same attempt that lost a key is refused", func(t *testing.T) {
		e := first(t)
		e.rdb.Del(ctx, e.k("hold:{%s}:A2", e.show))
		if r := send(t, e, "att-1", 30*time.Second); r.OK || r.Err != "BAD_STATE" {
			t.Fatalf("got %+v", r)
		}
	})
	t.Run("same attempt after RESERVED is refused", func(t *testing.T) {
		e := first(t)
		if r, err := e.g.ToReserved(ctx, e.show, "u1", "h1", gen, time.Now().Add(10*time.Minute)); err != nil || !r.OK {
			t.Fatalf("%+v %v", r, err)
		}
		if r := send(t, e, "att-1", 30*time.Second); r.OK || r.Err != "BAD_STATE" {
			t.Fatalf("got %+v", r)
		}
	})
}
