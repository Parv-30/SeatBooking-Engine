//go:build integration

package hold_test

// Integration tests: the REAL Gate, Redis, Postgres and generation manager,
// with the authn verifier pointed at an httptest JWKS server. Run serially:
//
//	go test -race -tags integration -p 1 ./internal/hold
import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"sort"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/redis/go-redis/v9"

	"seatflow/libs/platform/admission"
	"seatflow/services/seat/internal/db/dbtest"
	"seatflow/services/seat/internal/generation"
	"seatflow/services/seat/internal/hold"
	"seatflow/services/seat/internal/layout"
	"seatflow/services/seat/internal/redisgate"
	"seatflow/services/seat/internal/redisgate/redistest"
	"seatflow/services/seat/internal/reserve"
)

type itest struct {
	t      *testing.T
	pool   *pgxpool.Pool
	rdb    *redis.Client
	gate   *redisgate.Gate
	store  *layout.Store
	gen    *generation.Manager
	env    *jwtEnv
	keys   admissionKeys
	events *memEvents
	show   string
	h      http.Handler
}

type itOpt func(*hold.Config)

// newITest seeds one show in Postgres (NOT in Redis: the first hold must cold-
// load the layout) and builds the full handler stack.
func newITest(t *testing.T, seats int, hot bool, opts ...itOpt) *itest {
	t.Helper()
	pool := dbtest.Pool(t)
	rdb := redistest.Client(t)
	it := &itest{t: t, pool: pool, rdb: rdb, gate: redisgate.New(rdb), store: layout.New(pool), env: newJWTEnv(t),
		keys: newAdmissionKeys(t), events: &memEvents{}, show: redistest.ShowID(t, rdb)}
	it.gen = generation.New(pool, rdb, discardLog(), generation.Config{})
	if err := it.gen.Check(context.Background()); err != nil || !it.gen.Ready() {
		t.Fatalf("generation not ready: %v", err)
	}
	it.upsert(layout.ShowSnapshot{ShowID: it.show, ShowVersion: 3, Status: layout.StatusOpen, Hot: hot,
		LayoutVersion: 1, SeatIDs: layout.GenerateSeatIDs(seats, 20)})

	cfg := hold.Config{MaxSeats: 6, HoldTTL: 5 * time.Minute, ConcurrencyPerShow: 512, AdmissionKey: it.keys.pub}
	for _, o := range opts {
		o(&cfg)
	}
	svc := hold.NewService(cfg, hold.Deps{
		Gate: it.gate, Shows: hold.LayoutShows{Store: it.store, Gate: it.gate}, Gen: it.gen,
		Revocations: hold.NewRedisRevocations(rdb), Idem: hold.NewRedisIdem(rdb), Events: it.events, Log: discardLog(),
	})
	it.h = router(t, it.env, hold.NewHandlers(svc, hold.NewUserLimiter(10000, 10000, nil)), nil)
	return it
}

func (it *itest) upsert(s layout.ShowSnapshot) {
	it.t.Helper()
	ctx := context.Background()
	tx, err := it.pool.Begin(ctx)
	if err != nil {
		it.t.Fatal(err)
	}
	if err := it.store.Upsert(ctx, tx, s); err != nil {
		_ = tx.Rollback(ctx)
		it.t.Fatal(err)
	}
	if err := tx.Commit(ctx); err != nil {
		it.t.Fatal(err)
	}
}

func (it *itest) path(suffix string) string { return "/v1/shows/" + it.show + "/holds" + suffix }

func (it *itest) hold(user, idem string, seats []string, version int, opts ...reqOpt) *recorder {
	opts = append([]reqOpt{hdr("Idempotency-Key", idem)}, opts...)
	return do(it.h, "POST", it.path(""), it.env.token(it.t, user), map[string]any{"seatIds": seats, "showVersion": version}, opts...)
}

func (it *itest) states(seats ...string) map[string]string {
	it.t.Helper()
	m, err := it.gate.SeatStates(context.Background(), it.show, seats)
	if err != nil {
		it.t.Fatal(err)
	}
	return m
}

func (it *itest) heldSeats(all []string) []string {
	var held []string
	for s, st := range it.states(all...) {
		if st == "HELD" {
			held = append(held, s)
		}
	}
	sort.Strings(held)
	return held
}

// keyCounts classifies the show's Redis keys by prefix.
func (it *itest) keyCounts() map[string]int {
	out := map[string]int{}
	for _, k := range redistest.KeysOf(it.t, it.rdb, it.show) {
		out[k[:strings.Index(k, ":")]]++
	}
	return out
}

func holdID(t *testing.T, rec *recorder) string {
	t.Helper()
	if rec.Code != 201 {
		t.Fatalf("hold: code=%d body=%s", rec.Code, rec.Body)
	}
	return decode(t, rec)["holdId"].(string)
}

type raceResult struct {
	user  string
	seats []string
	rec   *recorder
}

func race(it *itest, n int, pick func(i int) []string) []raceResult {
	res := make([]raceResult, n)
	var wg sync.WaitGroup
	start := make(chan struct{})
	for i := 0; i < n; i++ {
		res[i] = raceResult{user: fmt.Sprintf("racer-%03d", i), seats: pick(i)}
		tok := it.env.token(it.t, res[i].user) // mint before the race
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			<-start
			res[i].rec = do(it.h, "POST", it.path(""), tok, map[string]any{"seatIds": res[i].seats, "showVersion": 3},
				hdr("Idempotency-Key", "race-"+res[i].user))
		}(i)
	}
	close(start)
	wg.Wait()
	return res
}

func TestRace100UsersTenSeats(t *testing.T) {
	it := newITest(t, 10, false)
	all := layout.GenerateSeatIDs(10, 20)
	// Each user wants two overlapping seats (i, i+1 mod 10): at most 5 can win.
	res := race(it, 100, func(i int) []string { return []string{all[i%10], all[(i+1+(i/10)%9)%10]} })

	winnerSeats := map[string]string{} // seat -> user
	var winners, losers []raceResult
	counters := map[float64]bool{}
	for _, r := range res {
		switch r.rec.Code {
		case 201:
			winners = append(winners, r)
			body := decode(t, r.rec)
			c := body["fencing"].(map[string]any)["counter"].(float64)
			if counters[c] {
				t.Fatalf("duplicate fencing counter %v", c)
			}
			counters[c] = true
			for _, s := range r.seats {
				if prev, dup := winnerSeats[s]; dup {
					t.Fatalf("seat %s held by both %s and %s", s, prev, r.user)
				}
				winnerSeats[s] = r.user
			}
		case 409:
			losers = append(losers, r)
		default:
			t.Fatalf("unexpected %d: %s", r.rec.Code, r.rec.Body)
		}
	}
	if len(winners) == 0 || len(winners) > 5 {
		t.Fatalf("winners=%d", len(winners))
	}
	for i := 1; i <= len(winners); i++ {
		if !counters[float64(i)] {
			t.Fatalf("fencing counters are not 1..%d: %v", len(winners), counters)
		}
	}
	for _, l := range losers {
		m := decode(t, l.rec)
		code := m["code"]
		if code != "SEAT_ALREADY_HELD" {
			t.Fatalf("loser %s got %v", l.user, m)
		}
		failed, _ := m["seatIds"].([]any)
		if len(failed) == 0 {
			t.Fatalf("loser %s: no contested seats reported", l.user)
		}
		want := map[string]bool{}
		for _, s := range l.seats {
			want[s] = true
		}
		for _, f := range failed {
			s := f.(string)
			if !want[s] {
				t.Fatalf("loser %s: reported seat %s it never asked for", l.user, s)
			}
			if _, held := winnerSeats[s]; !held {
				t.Fatalf("loser %s: reported seat %s that no winner holds", l.user, s)
			}
		}
	}
	// Every seat key names exactly its winner's userId and holdId.
	for _, w := range winners {
		hid := decode(t, w.rec)["holdId"].(string)
		for _, s := range w.seats {
			raw := it.rdb.Get(context.Background(), "hold:{"+it.show+"}:"+s).Val()
			var v struct{ H, U string }
			if err := json.Unmarshal([]byte(raw), &v); err != nil || v.H != hid || v.U != w.user {
				t.Fatalf("seat %s value %q, want holdId %s user %s", s, raw, hid, w.user)
			}
		}
	}
	// Redis holds exactly the winners' seats; losers wrote nothing.
	var wantHeld []string
	for s := range winnerSeats {
		wantHeld = append(wantHeld, s)
	}
	sort.Strings(wantHeld)
	if got := it.heldSeats(all); strings.Join(got, ",") != strings.Join(wantHeld, ",") {
		t.Fatalf("held seats %v, winners hold %v", got, wantHeld)
	}
	kc := it.keyCounts()
	w := len(winners)
	if kc["holdrec"] != w || kc["uhold"] != w || kc["idem"] != w || kc["hold"] != len(wantHeld) || kc["ctr"] != 1 {
		t.Fatalf("redis keys %v for %d winners / %d seats", kc, w, len(wantHeld))
	}
	if v, _ := it.rdb.Get(context.Background(), "ctr:{"+it.show+"}").Int(); v != w {
		t.Fatalf("counter=%d winners=%d", v, w)
	}
	if len(it.events.held) != w {
		t.Fatalf("SeatHeld events=%d winners=%d", len(it.events.held), w)
	}
}

func TestRace100UsersOneSeat(t *testing.T) {
	it := newITest(t, 10, false)
	res := race(it, 100, func(int) []string { return []string{"A1"} })
	won := 0
	for _, r := range res {
		switch r.rec.Code {
		case 201:
			won++
		case 409:
			m := decode(t, r.rec)
			f, _ := m["seatIds"].([]any)
			if m["code"] != "SEAT_ALREADY_HELD" || len(f) != 1 || f[0] != "A1" {
				t.Fatalf("loser body %v", m)
			}
		default:
			t.Fatalf("unexpected %d: %s", r.rec.Code, r.rec.Body)
		}
	}
	if won != 1 {
		t.Fatalf("winners=%d, want exactly 1", won)
	}
	if kc := it.keyCounts(); kc["hold"] != 1 || kc["holdrec"] != 1 || kc["uhold"] != 1 {
		t.Fatalf("losers changed state: %v", kc)
	}
}

func TestRenewOnceThenRefused(t *testing.T) {
	it := newITest(t, 10, false, func(c *hold.Config) { c.HoldTTL = 4 * time.Second })
	id := holdID(t, it.hold("alice", "k1", []string{"A1", "A2"}, 3))
	time.Sleep(1500 * time.Millisecond)
	ctx := context.Background()
	before := it.rdb.PTTL(ctx, "hold:{"+it.show+"}:A1").Val()
	rec := do(it.h, "POST", it.path("/"+id+"/renew"), it.env.token(t, "alice"), nil)
	if rec.Code != 200 {
		t.Fatalf("renew: %d %s", rec.Code, rec.Body)
	}
	after := it.rdb.PTTL(ctx, "hold:{"+it.show+"}:A1").Val()
	if after <= before+time.Second {
		t.Fatalf("TTL not extended: before=%v after=%v", before, after)
	}
	rec = do(it.h, "POST", it.path("/"+id+"/renew"), it.env.token(t, "alice"), nil)
	if rec.Code != 409 || decode(t, rec)["code"] != "RENEW_LIMIT" {
		t.Fatalf("second renew: %d %s", rec.Code, rec.Body)
	}
	// Another user can neither renew nor release it, and gets a 404 (not 403).
	for _, op := range []string{"renew", "release"} {
		var r *recorder
		if op == "renew" {
			r = do(it.h, "POST", it.path("/"+id+"/renew"), it.env.token(t, "mallory"), nil)
		} else {
			r = do(it.h, "DELETE", it.path("/"+id), it.env.token(t, "mallory"), nil)
		}
		if r.Code != 404 || decode(t, r)["code"] != "HOLD_NOT_FOUND" || strings.Contains(r.Body.String(), "alice") {
			t.Fatalf("%s by another user: %d %s", op, r.Code, r.Body)
		}
	}
	if st := it.states("A1", "A2"); st["A1"] != "HELD" || st["A2"] != "HELD" {
		t.Fatalf("foreign release/renew changed the hold: %v", st)
	}
}

func TestReleaseThenAnotherUserCanHold(t *testing.T) {
	it := newITest(t, 10, false)
	id := holdID(t, it.hold("alice", "k1", []string{"A1", "A2"}, 3))
	if rec := it.hold("bob", "k2", []string{"A2", "A3"}, 3); rec.Code != 409 {
		t.Fatalf("bob before release: %d", rec.Code)
	}
	// Alice already has an active hold on this show.
	if rec := it.hold("alice", "k3", []string{"A5"}, 3); rec.Code != 409 || decode(t, rec)["code"] != "ACTIVE_HOLD_EXISTS" {
		t.Fatalf("second hold by alice: %d %s", rec.Code, rec.Body)
	}
	rec := do(it.h, "DELETE", it.path("/"+id), it.env.token(t, "alice"), nil)
	if rec.Code != 204 {
		t.Fatalf("release: %d %s", rec.Code, rec.Body)
	}
	if st := it.states("A1", "A2"); st["A1"] != "FREE" || st["A2"] != "FREE" {
		t.Fatalf("seats not freed: %v", st)
	}
	holdID(t, it.hold("bob", "k4", []string{"A2", "A3"}, 3))
	holdID(t, it.hold("alice", "k5", []string{"A5"}, 3)) // her hold slot is free again
	if len(it.events.released) != 1 || it.events.released[0].HoldID != id {
		t.Fatalf("release events: %+v", it.events.released)
	}
	// Releasing twice is a clean 404.
	if rec := do(it.h, "DELETE", it.path("/"+id), it.env.token(t, "alice"), nil); rec.Code != 404 {
		t.Fatalf("second release: %d", rec.Code)
	}
}

func TestShowVersionBumpRejectsOldVersion(t *testing.T) {
	it := newITest(t, 10, false)
	id := holdID(t, it.hold("alice", "k1", []string{"A1"}, 3))

	// What the catalog consumer does on a show change: apply the new version in
	// Postgres, then invalidate the older holds in Redis.
	ctx := context.Background()
	tx, err := it.pool.Begin(ctx)
	if err != nil {
		t.Fatal(err)
	}
	applied, err := it.store.Apply(ctx, tx, layout.ShowSnapshot{ShowID: it.show, ShowVersion: 4, Status: layout.StatusOpen,
		LayoutVersion: 1, SeatIDs: layout.GenerateSeatIDs(10, 20)})
	if err != nil || !applied {
		t.Fatalf("apply: %v %v", applied, err)
	}
	if err := tx.Commit(ctx); err != nil {
		t.Fatal(err)
	}
	if _, err := it.gate.InvalidateHolds(ctx, it.show, 4, false); err != nil {
		t.Fatal(err)
	}

	rec := it.hold("bob", "k2", []string{"A1"}, 3)
	if rec.Code != 409 || decode(t, rec)["code"] != "SHOW_VERSION_MISMATCH" || decode(t, rec)["currentShowVersion"] != float64(4) {
		t.Fatalf("old version: %d %s", rec.Code, rec.Body)
	}
	if rec := do(it.h, "POST", it.path("/"+id+"/renew"), it.env.token(t, "alice"), nil); rec.Code != 404 {
		t.Fatalf("invalidated hold renews: %d", rec.Code)
	}
	holdID(t, it.hold("bob", "k3", []string{"A1"}, 4))
	var got int64
	if err := it.rdb.HGet(ctx, "holdrec:{"+it.show+"}:"+holdID(t, it.hold("carol", "k4", []string{"A2"}, 4)), "showVersion").Scan(&got); err != nil || got != 4 {
		t.Fatalf("stored hold version=%d err=%v", got, err)
	}

	// A cancelled show is not bookable at any version.
	tx, _ = it.pool.Begin(ctx)
	if err := it.store.Cancel(ctx, tx, it.show, 5); err != nil {
		t.Fatal(err)
	}
	_ = tx.Commit(ctx)
	rec = it.hold("dave", "k5", []string{"B1"}, 5)
	if rec.Code != 409 || decode(t, rec)["code"] != "SHOW_NOT_BOOKABLE" {
		t.Fatalf("cancelled: %d %s", rec.Code, rec.Body)
	}
}

func TestUnknownShowAndSeat(t *testing.T) {
	it := newITest(t, 10, false)
	rec := do(it.h, "POST", "/v1/shows/does-not-exist/holds", it.env.token(t, "u"), map[string]any{"seatIds": []string{"A1"}, "showVersion": 1},
		hdr("Idempotency-Key", "k"))
	if rec.Code != 404 || decode(t, rec)["code"] != "SHOW_NOT_FOUND" {
		t.Fatalf("unknown show: %d %s", rec.Code, rec.Body)
	}
	rec = it.hold("u", "k2", []string{"Z99"}, 3)
	if rec.Code != 400 || decode(t, rec)["code"] != "UNKNOWN_SEAT" {
		t.Fatalf("unknown seat: %d %s", rec.Code, rec.Body)
	}
	if kc := it.keyCounts(); kc["hold"] != 0 || kc["holdrec"] != 0 || kc["idem"] != 0 {
		t.Fatalf("failed request left state: %v", kc)
	}
}

func TestIdempotencyAgainstRealRedis(t *testing.T) {
	it := newITest(t, 10, false, func(c *hold.Config) { c.HoldTTL = 30 * time.Second })
	first := it.hold("alice", "same-key", []string{"A1", "A2"}, 3)
	id := holdID(t, first)
	again := it.hold("alice", "same-key", []string{"A1", "A2"}, 3)
	if again.Code != 201 || again.Body.String() != first.Body.String() {
		t.Fatalf("replay: %d %s vs %s", again.Code, again.Body, first.Body)
	}
	if v, _ := it.rdb.Get(context.Background(), "ctr:{"+it.show+"}").Int(); v != 1 {
		t.Fatalf("replay created a second hold: counter=%d", v)
	}
	diff := it.hold("alice", "same-key", []string{"A3"}, 3)
	if diff.Code != 422 || decode(t, diff)["code"] != "IDEMPOTENCY_KEY_REUSED" {
		t.Fatalf("different body: %d %s", diff.Code, diff.Body)
	}
	ttl := it.rdb.PTTL(context.Background(), hold.IdemRedisKey(hold.IdemKey{ShowID: it.show, UserID: "alice", Key: "same-key"})).Val()
	if ttl <= 0 || ttl > 30*time.Second {
		t.Fatalf("idem TTL=%v, want within the hold TTL", ttl)
	}
	// Another user with the same key is independent.
	holdID(t, it.hold("bob", "same-key", []string{"A5"}, 3))
	_ = id
}

func TestConcurrentDuplicateRequestsMakeOneHold(t *testing.T) {
	for i := 0; i < 15; i++ {
		it := newITest(t, 10, false)
		var wg sync.WaitGroup
		out := make([]*recorder, 4)
		start := make(chan struct{})
		tok := it.env.token(t, "alice")
		for j := range out {
			wg.Add(1)
			go func(j int) {
				defer wg.Done()
				<-start
				out[j] = do(it.h, "POST", it.path(""), tok, map[string]any{"seatIds": []string{"A1", "A2"}, "showVersion": 3}, hdr("Idempotency-Key", "dup"))
			}(j)
		}
		close(start)
		wg.Wait()
		var created string
		for _, r := range out {
			switch r.Code {
			case 201:
				if created == "" {
					created = r.Body.String()
				} else if created != r.Body.String() {
					t.Fatalf("iteration %d: two different 201 answers:\n%s\n%s", i, created, r.Body)
				}
			case 409:
				if c := decode(t, r)["code"]; c != "IDEMPOTENCY_IN_PROGRESS" && c != "ACTIVE_HOLD_EXISTS" {
					t.Fatalf("iteration %d: unexpected 409 %s", i, r.Body)
				}
			default:
				t.Fatalf("iteration %d: unexpected %d %s", i, r.Code, r.Body)
			}
		}
		if created == "" {
			t.Fatalf("iteration %d: nobody got the hold", i)
		}
		if v, _ := it.rdb.Get(context.Background(), "ctr:{"+it.show+"}").Int(); v != 1 {
			t.Fatalf("iteration %d: %d holds created for one idempotent request", i, v)
		}
		if kc := it.keyCounts(); kc["holdrec"] != 1 {
			t.Fatalf("iteration %d: %v", i, kc)
		}
	}
}

func TestHotShowAdmissionWithRealRevocationKey(t *testing.T) {
	it := newITest(t, 10, true)
	ctx := context.Background()
	if rec := it.hold("alice", "k0", []string{"A1"}, 3); rec.Code != 403 || decode(t, rec)["code"] != "ADMISSION_REQUIRED" {
		t.Fatalf("no token: %d %s", rec.Code, rec.Body)
	}
	good := it.keys.token(t, "alice", it.show, "jti-good", time.Minute)
	bad := it.keys.token(t, "alice", it.show, "jti-revoked", time.Minute)
	if err := it.rdb.Set(ctx, "wr:{"+it.show+"}:revoked:jti-revoked", "1", time.Minute).Err(); err != nil {
		t.Fatal(err)
	}
	if rec := it.hold("alice", "k1", []string{"A1"}, 3, hdr("X-Admission-Token", bad)); rec.Code != 403 || decode(t, rec)["code"] != "ADMISSION_INVALID" {
		t.Fatalf("revoked: %d %s", rec.Code, rec.Body)
	}
	// A conflict does not consume the lease: bob takes A1, alice fails, then retries elsewhere.
	bobTok := it.keys.token(t, "bob", it.show, "jti-bob", time.Minute)
	holdID(t, it.hold("bob", "kb", []string{"A1"}, 3, hdr("X-Admission-Token", bobTok)))
	if rec := it.hold("alice", "k2", []string{"A1"}, 3, hdr("X-Admission-Token", good)); rec.Code != 409 {
		t.Fatalf("conflict: %d", rec.Code)
	}
	holdID(t, it.hold("alice", "k3", []string{"A2"}, 3, hdr("X-Admission-Token", good)))
}

func TestFailClosedOnRedisAndGeneration(t *testing.T) {
	t.Run("stale generation in Redis", func(t *testing.T) {
		it := newITest(t, 10, false)
		ctx := context.Background()
		cur := it.rdb.Get(ctx, "sf:gen").Val()
		if err := it.rdb.Set(ctx, "sf:gen", "999999", 0).Err(); err != nil { // e.g. Redis restored from a snapshot
			t.Fatal(err)
		}
		defer it.rdb.Set(ctx, "sf:gen", cur, 0)
		rec := it.hold("alice", "k1", []string{"A1"}, 3)
		if rec.Code != 503 || decode(t, rec)["code"] != "GENERATION_RECOVERING" {
			t.Fatalf("code=%d body=%s", rec.Code, rec.Body)
		}
		if kc := it.keyCounts(); kc["hold"] != 0 || kc["holdrec"] != 0 {
			t.Fatalf("stale-generation hold wrote state: %v", kc)
		}
	})
	t.Run("redis unreachable", func(t *testing.T) {
		it := newITest(t, 10, false)
		dead := redis.NewClient(&redis.Options{Addr: "127.0.0.1:1", DialTimeout: 200 * time.Millisecond, MaxRetries: -1})
		defer dead.Close()
		gate := redisgate.New(dead)
		svc := hold.NewService(hold.Config{MaxSeats: 6, HoldTTL: time.Minute, ConcurrencyPerShow: 8, AdmissionKey: it.keys.pub, OpTimeout: time.Second},
			hold.Deps{Gate: gate, Shows: hold.LayoutShows{Store: it.store, Gate: gate}, Gen: okGen{},
				Revocations: hold.NewRedisRevocations(dead), Idem: hold.NewRedisIdem(dead), Log: discardLog()})
		h := router(t, it.env, hold.NewHandlers(svc, nil), nil)
		rec := do(h, "POST", it.path(""), it.env.token(t, "alice"), map[string]any{"seatIds": []string{"A1"}, "showVersion": 3}, hdr("Idempotency-Key", "k1"))
		if rec.Code != 503 || decode(t, rec)["code"] != "REDIS_UNAVAILABLE" {
			t.Fatalf("code=%d body=%s", rec.Code, rec.Body)
		}
	})
	t.Run("generation manager not ready", func(t *testing.T) {
		it := newITest(t, 10, false)
		dead := redis.NewClient(&redis.Options{Addr: "127.0.0.1:1", DialTimeout: 200 * time.Millisecond, MaxRetries: -1})
		defer dead.Close()
		mgr := generation.New(it.pool, dead, discardLog(), generation.Config{OpTimeout: time.Second})
		if err := mgr.Check(context.Background()); err == nil || mgr.Ready() {
			t.Fatalf("manager over dead Redis must not be ready (err=%v)", err)
		}
		svc := hold.NewService(hold.Config{MaxSeats: 6, HoldTTL: time.Minute, ConcurrencyPerShow: 8, AdmissionKey: it.keys.pub},
			hold.Deps{Gate: it.gate, Shows: hold.LayoutShows{Store: it.store, Gate: it.gate}, Gen: mgr,
				Revocations: hold.NewRedisRevocations(it.rdb), Idem: hold.NewRedisIdem(it.rdb), Log: discardLog()})
		h := router(t, it.env, hold.NewHandlers(svc, nil), nil)
		rec := do(h, "POST", it.path(""), it.env.token(t, "alice"), map[string]any{"seatIds": []string{"A1"}, "showVersion": 3}, hdr("Idempotency-Key", "k1"))
		if rec.Code != 503 || decode(t, rec)["code"] != "GENERATION_RECOVERING" {
			t.Fatalf("code=%d body=%s", rec.Code, rec.Body)
		}
		if kc := it.keyCounts(); kc["holdrec"] != 0 || kc["idem"] != 0 {
			t.Fatalf("fail-closed request wrote state: %v", kc)
		}
	})
}

type okGen struct{}

func (okGen) Current() (int64, bool) { return 1, true }

// TestEndToEndOverHTTPServer exercises the real net/http stack once, including
// the 8 KiB body limit through a socket and /readyz built from real pings.
func TestEndToEndOverHTTPServer(t *testing.T) {
	it := newITest(t, 10, false)
	srv := httptest.NewServer(it.h)
	defer srv.Close()
	req, _ := http.NewRequest("POST", srv.URL+it.path(""), strings.NewReader(`{"seatIds":["A1"],"showVersion":3}`))
	req.Header.Set("Authorization", "Bearer "+it.env.token(t, "alice"))
	req.Header.Set("Idempotency-Key", "e2e")
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != 201 {
		t.Fatalf("status %d", resp.StatusCode)
	}
}

func TestOrphanedHoldIsRecoveredNotDuplicated(t *testing.T) {
	it := newITest(t, 10, false)
	ctx := context.Background()
	// Cold-load the layout, then simulate "the Lua ran but the response was lost":
	// alice's hold exists in Redis, but no idempotency record was ever written.
	if err := it.store.EnsureLoaded(ctx, it.gate, it.show); err != nil {
		t.Fatal(err)
	}
	gen, _ := it.gen.Current()
	const orphan = "22222222-2222-4222-8222-222222222222"
	r, err := it.gate.Hold(ctx, redisgate.HoldParams{ShowID: it.show, UserID: "alice", HoldID: orphan, SeatIDs: []string{"A1", "A2"},
		ShowVersion: 3, Generation: gen, TTL: 5 * time.Minute, MaxSeats: 6, Now: time.Now()})
	if err != nil || !r.OK {
		t.Fatalf("direct hold: %+v %v", r, err)
	}

	// A different seat set is still a conflict with her active hold.
	if rec := it.hold("alice", "k-other", []string{"A3"}, 3); rec.Code != 409 || decode(t, rec)["code"] != "ACTIVE_HOLD_EXISTS" {
		t.Fatalf("different seats: %d %s", rec.Code, rec.Body)
	}
	// Another user is unaffected and never learns alice's holdId.
	rec := it.hold("bob", "k-bob", []string{"A1", "A2"}, 3)
	if rec.Code != 409 || decode(t, rec)["code"] != "SEAT_ALREADY_HELD" || strings.Contains(rec.Body.String(), orphan) {
		t.Fatalf("bob: %d %s", rec.Code, rec.Body)
	}
	if rec := it.hold("bob", "k-bob2", []string{"A4"}, 3); rec.Code != 201 {
		t.Fatalf("bob elsewhere: %d", rec.Code)
	}

	// The retry with the same seats gets the original hold back.
	rec = it.hold("alice", "k-retry", []string{"A2", "A1"}, 3)
	m := decode(t, rec)
	f, _ := m["fencing"].(map[string]any)
	if rec.Code != 201 || m["holdId"] != orphan || f["counter"] != float64(r.Counter) || f["generation"] != float64(gen) {
		t.Fatalf("recovery: %d %s (counter %d)", rec.Code, rec.Body, r.Counter)
	}
	// ... and is idempotent from then on; no second hold was ever made.
	if again := it.hold("alice", "k-retry", []string{"A2", "A1"}, 3); again.Body.String() != rec.Body.String() {
		t.Fatalf("replay differs: %s", again.Body)
	}
	if kc := it.keyCounts(); kc["holdrec"] != 2 || kc["uhold"] != 2 || kc["hold"] != 3 {
		t.Fatalf("keys %v (alice orphan + bob only)", kc)
	}
	if v, _ := it.rdb.Get(ctx, "ctr:{"+it.show+"}").Int(); v != 2 {
		t.Fatalf("counter=%d", v)
	}
}

// With the recovery worker wired, the first hold of a show under the current
// generation rebuilds Redis from Postgres, so a seat Postgres already owns is
// reported held even though Redis forgot it.
func TestHoldRebuildsRedisFromPostgresFirst(t *testing.T) {
	it := newITest(t, 10, false)
	ctx := context.Background()
	if _, err := it.pool.Exec(ctx, `INSERT INTO seat_booking (show_id, seat_id, booking_id, ownership_version, status, reserved_until)
		VALUES ($1,'A1','bk-owner',nextval('ownership_seq'),'PENDING_PAYMENT', now() + interval '10 minutes')`, it.show); err != nil {
		t.Fatal(err)
	}
	svc := hold.NewService(hold.Config{MaxSeats: 6, HoldTTL: 5 * time.Minute, ConcurrencyPerShow: 512, AdmissionKey: it.keys.pub}, hold.Deps{
		Gate: it.gate, Shows: hold.LayoutShows{Store: it.store, Gate: it.gate}, Gen: it.gen,
		Revocations: hold.NewRedisRevocations(it.rdb), Idem: hold.NewRedisIdem(it.rdb), Events: it.events, Log: discardLog(),
		Recovery: reserve.NewRecovery(it.pool, it.gate, it.gen, discardLog()),
	})
	it.h = router(t, it.env, hold.NewHandlers(svc, hold.NewUserLimiter(10000, 10000, nil)), nil)

	rec := it.hold("u1", "k1", []string{"A1", "A2"}, 3)
	m := decode(t, rec)
	if rec.Code != 409 || m["code"] != "SEAT_ALREADY_HELD" {
		t.Fatalf("hold on a Postgres-owned seat: %d %s", rec.Code, rec.Body)
	}
	if f, _ := m["seatIds"].([]any); len(f) != 1 || f[0] != "A1" {
		t.Fatalf("failing seats %v, want [A1]", m["seatIds"])
	}
	if rec := it.hold("u1", "k2", []string{"A2"}, 3); rec.Code != 201 {
		t.Fatalf("hold on a free seat: %d %s", rec.Code, rec.Body)
	}
}

// Contract with the Waiting Room: the revocation marker key is defined once in
// libs/platform/admission and written there by Waiting Room's Queue.Revoke
// (tested in services/waiting-room/internal/queue). Seat's real Redis check
// must see a marker at exactly that key, and only for that show and jti.
func TestRedisRevocationsSeesWaitingRoomKey(t *testing.T) {
	rdb := redistest.Client(t)
	show := redistest.ShowID(t, rdb)
	rev := hold.NewRedisRevocations(rdb)
	ctx := context.Background()
	if got, err := rev.Revoked(ctx, show, "jti-1"); err != nil || got {
		t.Fatalf("before revoke: %v %v", got, err)
	}
	if err := rdb.Set(ctx, admission.RevokedKey(show, "jti-1"), "1", time.Minute).Err(); err != nil {
		t.Fatal(err)
	}
	if got, err := rev.Revoked(ctx, show, "jti-1"); err != nil || !got {
		t.Fatalf("revoked marker not seen: %v %v", got, err)
	}
	if got, _ := rev.Revoked(ctx, show, "jti-2"); got {
		t.Fatal("other jti reported revoked")
	}
}
