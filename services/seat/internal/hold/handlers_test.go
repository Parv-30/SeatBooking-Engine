package hold_test

import (
	"context"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/prometheus/client_golang/prometheus/testutil"

	"seatflow/services/seat/internal/api"
	"seatflow/services/seat/internal/hold"
	"seatflow/services/seat/internal/layout"
	"seatflow/services/seat/internal/metrics"
	"seatflow/services/seat/internal/redisgate"
)

// ---- fakes (the Gate is faked here ONLY to test error mapping; integration
// tests use the real Gate, Redis and Postgres) ----

type fakeGate struct {
	mu        sync.Mutex
	holds     []redisgate.HoldParams
	holdFn    func(p redisgate.HoldParams, call int) (redisgate.Result, error)
	activeFn  func(show, user string) (redisgate.HoldInfo, bool, error)
	renewFn   func(show, user, hold string) (redisgate.Result, error)
	releaseFn func(show, user, hold string) (redisgate.Result, error)
	calls     atomic.Int32
}

func (g *fakeGate) Hold(_ context.Context, p redisgate.HoldParams) (redisgate.Result, error) {
	g.mu.Lock()
	g.holds = append(g.holds, p)
	n := len(g.holds)
	g.mu.Unlock()
	g.calls.Add(1)
	if g.holdFn != nil {
		return g.holdFn(p, n)
	}
	return redisgate.Result{OK: true, Counter: int64(n)}, nil
}

func (g *fakeGate) ActiveHold(_ context.Context, show, user string) (redisgate.HoldInfo, bool, error) {
	if g.activeFn != nil {
		return g.activeFn(show, user)
	}
	return redisgate.HoldInfo{}, false, nil
}

func (g *fakeGate) Renew(_ context.Context, show, user, id string, _ int64, _ time.Duration) (redisgate.Result, error) {
	g.calls.Add(1)
	if g.renewFn != nil {
		return g.renewFn(show, user, id)
	}
	return redisgate.Result{OK: true}, nil
}

func (g *fakeGate) Release(_ context.Context, show, user, id string, _ int64) (redisgate.Result, error) {
	g.calls.Add(1)
	if g.releaseFn != nil {
		return g.releaseFn(show, user, id)
	}
	return redisgate.Result{OK: true}, nil
}

type fakeShows struct {
	stateCalls atomic.Int32
	delay      time.Duration
	mu         sync.Mutex
	states     map[string]layout.ShowState
	loads      int
	loadFn     func() error
}

func (s *fakeShows) State(_ context.Context, id string) (layout.ShowState, error) {
	s.stateCalls.Add(1)
	if s.delay > 0 {
		time.Sleep(s.delay)
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	st, ok := s.states[id]
	if !ok {
		return layout.ShowState{}, layout.ErrNotFound
	}
	return st, nil
}

func (s *fakeShows) EnsureLoaded(context.Context, string) error {
	s.mu.Lock()
	s.loads++
	fn := s.loadFn
	s.mu.Unlock()
	if fn != nil {
		return fn()
	}
	return nil
}

type fakeGen struct {
	ok  atomic.Bool
	gen int64
}

func (g *fakeGen) Current() (int64, bool) { return g.gen, g.ok.Load() }

type fakeRev struct {
	mu      sync.Mutex
	revoked map[string]bool
	err     error
}

func (r *fakeRev) Revoked(_ context.Context, show, jti string) (bool, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.revoked[show+"/"+jti], r.err
}

// memIdem is an in-memory IdemStore with the same semantics as RedisIdem.
type memIdem struct {
	mu sync.Mutex
	m  map[hold.IdemKey]*memRec
	n  int
}
type memRec struct {
	hash, nonce string
	status      int
	body        []byte
}

func (s *memIdem) Begin(_ context.Context, k hold.IdemKey, hash string) (hold.IdemBegin, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.m == nil {
		s.m = map[hold.IdemKey]*memRec{}
	}
	r, ok := s.m[k]
	if !ok {
		s.n++
		nonce := string(rune('a' + s.n))
		s.m[k] = &memRec{hash: hash, nonce: nonce}
		return hold.IdemBegin{Outcome: hold.IdemStarted, Nonce: nonce}, nil
	}
	if r.hash != hash {
		return hold.IdemBegin{Outcome: hold.IdemReused}, nil
	}
	if r.status == 0 {
		return hold.IdemBegin{Outcome: hold.IdemInProgress}, nil
	}
	return hold.IdemBegin{Outcome: hold.IdemReplay, Status: r.status, Body: r.body}, nil
}

func (s *memIdem) Finish(_ context.Context, k hold.IdemKey, nonce string, status int, body []byte, _ time.Duration) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if r := s.m[k]; r != nil && r.nonce == nonce {
		r.status, r.body, r.nonce = status, body, ""
	}
	return nil
}

func (s *memIdem) Abort(_ context.Context, k hold.IdemKey, nonce string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if r := s.m[k]; r != nil && r.nonce == nonce {
		delete(s.m, k)
	}
	return nil
}

// ---- harness ----

type harness struct {
	t      *testing.T
	env    *jwtEnv
	keys   admissionKeys
	gate   *fakeGate
	shows  *fakeShows
	gen    *fakeGen
	rev    *fakeRev
	idem   *memIdem
	events *memEvents
	h      http.Handler
	now    time.Time
}

type hopt func(*hold.Config, *hold.Deps)

func newHarness(t *testing.T, opts ...hopt) *harness {
	t.Helper()
	hs := &harness{t: t, env: newJWTEnv(t), keys: newAdmissionKeys(t), gate: &fakeGate{}, idem: &memIdem{},
		events: &memEvents{}, rev: &fakeRev{revoked: map[string]bool{}}, gen: &fakeGen{gen: 7}}
	hs.gen.ok.Store(true)
	hs.shows = &fakeShows{states: map[string]layout.ShowState{
		"show1": {ShowID: "show1", ShowVersion: 3, Status: layout.StatusOpen},
		"hot1":  {ShowID: "hot1", ShowVersion: 3, Status: layout.StatusOpen, Hot: true},
		"shut":  {ShowID: "shut", ShowVersion: 3, Status: layout.StatusClosed},
		"gone":  {ShowID: "gone", ShowVersion: 4, Status: layout.StatusCancelled},
	}}
	cfg := hold.Config{MaxSeats: 6, HoldTTL: 5 * time.Minute, ConcurrencyPerShow: 512, AdmissionKey: hs.keys.pub}
	deps := hold.Deps{Gate: hs.gate, Shows: hs.shows, Gen: hs.gen, Revocations: hs.rev, Idem: hs.idem, Events: hs.events, Log: discardLog()}
	for _, o := range opts {
		o(&cfg, &deps)
	}
	svc := hold.NewService(cfg, deps)
	// Generous limiter: only TestPerUserRateLimit exercises the real 5/s bucket.
	hs.h = router(t, hs.env, hold.NewHandlers(svc, hold.NewUserLimiter(10000, 10000, nil)), nil)
	return hs
}

const holdPath = "/v1/shows/%s/holds"

func path(show string) string { return strings.Replace(holdPath, "%s", show, 1) }

func (hs *harness) post(show, user string, body any, opts ...reqOpt) *recorder {
	opts = append([]reqOpt{hdr("Idempotency-Key", "k-"+user)}, opts...)
	return do(hs.h, "POST", path(show), hs.env.token(hs.t, user), body, opts...)
}

type recorder = httptest.ResponseRecorder

func validBody() map[string]any {
	return map[string]any{"seatIds": []string{"A1", "A2"}, "showVersion": 3}
}

// ---- tests ----

func TestHoldSuccess(t *testing.T) {
	hs := newHarness(t)
	rec := hs.post("show1", "u1", validBody())
	if rec.Code != 201 {
		t.Fatalf("code=%d body=%s", rec.Code, rec.Body)
	}
	m := decode(t, rec)
	f := m["fencing"].(map[string]any)
	if m["holdId"] == "" || f["generation"].(float64) != 7 || f["counter"].(float64) != 1 {
		t.Fatalf("body %v", m)
	}
	if _, err := time.Parse(time.RFC3339Nano, m["expiresAt"].(string)); err != nil {
		t.Fatal(err)
	}
	if strings.Contains(rec.Body.String(), "u1") {
		t.Fatal("response leaks the user id")
	}
	p := hs.gate.holds[0]
	if p.ShowVersion != 3 || p.Generation != 7 || p.UserID != "u1" || p.MaxSeats != 6 || p.TTL != 5*time.Minute {
		t.Fatalf("gate params %+v", p)
	}
	if len(hs.events.held) != 1 || hs.events.held[0].HoldID != m["holdId"] || hs.events.held[0].ShowVersion != 3 {
		t.Fatalf("events %+v", hs.events.held)
	}
}

func TestEventFailureDoesNotFailRequest(t *testing.T) {
	hs := newHarness(t)
	hs.events.err = errors.New("outbox down")
	if rec := hs.post("show1", "u1", validBody()); rec.Code != 201 {
		t.Fatalf("code=%d", rec.Code)
	}
}

func TestAuthMatrix(t *testing.T) {
	hs := newHarness(t)
	tests := []struct {
		name   string
		bearer string
		want   int
	}{
		{"no token", "", 401},
		{"garbage token", "not-a-jwt", 401},
		{"other audience", hs.env.token(t, "u1", withAud("some-other-api")), 401},
		{"other issuer", hs.env.token(t, "u1", withIssuer("http://evil/realms/x")), 401},
		{"expired", hs.env.token(t, "u1", withExp(time.Now().Add(-time.Minute))), 401},
		{"admin role only", hs.env.token(t, "u1", withRoles("admin")), 403},
		{"support role only", hs.env.token(t, "u1", withRoles("support")), 403},
		{"customer", hs.env.token(t, "u1"), 201},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			rec := do(hs.h, "POST", path("show1"), tt.bearer, validBody(), hdr("Idempotency-Key", "k-"+tt.name))
			if rec.Code != tt.want {
				t.Fatalf("code=%d body=%s", rec.Code, rec.Body)
			}
		})
	}
	// Same matrix for renew and release.
	for _, m := range []string{"POST", "DELETE"} {
		p := "/v1/shows/show1/holds/00000000-0000-4000-8000-000000000001"
		if m == "POST" {
			p += "/renew"
		}
		if rec := do(hs.h, m, p, "", nil); rec.Code != 401 {
			t.Fatalf("%s no token: %d", m, rec.Code)
		}
		if rec := do(hs.h, m, p, hs.env.token(t, "u1", withRoles("admin")), nil); rec.Code != 403 {
			t.Fatalf("%s admin: %d", m, rec.Code)
		}
	}
}

func TestValidation(t *testing.T) {
	long := strings.Repeat("k", 129)
	seven := []string{"A1", "A2", "A3", "A4", "A5", "A6", "A7"}
	tests := []struct {
		name string
		body any
		hdrs []reqOpt
		want int
		code string
	}{
		{"missing idempotency key", validBody(), []reqOpt{hdr("Idempotency-Key", "")}, 400, "IDEMPOTENCY_KEY_REQUIRED"},
		{"key too long", validBody(), []reqOpt{hdr("Idempotency-Key", long)}, 400, "IDEMPOTENCY_KEY_INVALID"},
		{"key bad charset", validBody(), []reqOpt{hdr("Idempotency-Key", "a b")}, 400, "IDEMPOTENCY_KEY_INVALID"},
		{"key 128 ok", validBody(), []reqOpt{hdr("Idempotency-Key", strings.Repeat("k", 128))}, 201, ""},
		{"empty seats", map[string]any{"seatIds": []string{}, "showVersion": 3}, nil, 400, "VALIDATION_ERROR"},
		{"null seats", `{"seatIds":null,"showVersion":3}`, nil, 400, "VALIDATION_ERROR"},
		{"seven seats", map[string]any{"seatIds": seven, "showVersion": 3}, nil, 400, "CAP_EXCEEDED"},
		{"six seats ok", map[string]any{"seatIds": seven[:6], "showVersion": 3}, nil, 201, ""},
		{"duplicate seat", map[string]any{"seatIds": []string{"A1", "A1"}, "showVersion": 3}, nil, 400, "DUPLICATE_SEAT"},
		{"empty seat id", map[string]any{"seatIds": []string{""}, "showVersion": 3}, nil, 400, "VALIDATION_ERROR"},
		{"seat id charset", map[string]any{"seatIds": []string{"A,1"}, "showVersion": 3}, nil, 400, "VALIDATION_ERROR"},
		{"seat id brace", map[string]any{"seatIds": []string{"A{1}"}, "showVersion": 3}, nil, 400, "VALIDATION_ERROR"},
		{"seat id 17 chars", map[string]any{"seatIds": []string{strings.Repeat("A", 17)}, "showVersion": 3}, nil, 400, "VALIDATION_ERROR"},
		{"seat id 16 chars ok", map[string]any{"seatIds": []string{strings.Repeat("A", 16)}, "showVersion": 3}, nil, 201, ""},
		{"missing showVersion", map[string]any{"seatIds": []string{"A1"}}, nil, 400, "VALIDATION_ERROR"},
		{"negative showVersion", map[string]any{"seatIds": []string{"A1"}, "showVersion": -1}, nil, 400, "VALIDATION_ERROR"},
		{"string showVersion", `{"seatIds":["A1"],"showVersion":"3"}`, nil, 400, "VALIDATION_ERROR"},
		{"unknown field", `{"seatIds":["A1"],"showVersion":3,"userId":"x"}`, nil, 400, "VALIDATION_ERROR"},
		{"trailing data", `{"seatIds":["A1"],"showVersion":3} {}`, nil, 400, "VALIDATION_ERROR"},
		{"not json", `nope`, nil, 400, "VALIDATION_ERROR"},
		{"empty body", ``, nil, 400, "VALIDATION_ERROR"},
		{"body over 8KiB", `{"seatIds":["A1"],"showVersion":3,"pad":"` + strings.Repeat("x", 9000) + `"}`, nil, 413, "BODY_TOO_LARGE"},
		{"bad show id", validBody(), nil, 404, "SHOW_NOT_FOUND"},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			hs := newHarness(t)
			show := "show1"
			if tt.name == "bad show id" {
				show = "sh%7Bow"
			}
			rec := do(hs.h, "POST", path(show), hs.env.token(t, "u1"), tt.body, append([]reqOpt{hdr("Idempotency-Key", "k1")}, tt.hdrs...)...)
			if rec.Code != tt.want {
				t.Fatalf("code=%d body=%s", rec.Code, rec.Body)
			}
			if tt.code != "" && decode(t, rec)["code"] != tt.code {
				t.Fatalf("code=%v want %s", decode(t, rec)["code"], tt.code)
			}
			if tt.want >= 400 && hs.gate.calls.Load() != 0 {
				t.Fatal("rejected request must not reach Redis")
			}
		})
	}
}

func TestShowChecks(t *testing.T) {
	tests := []struct {
		name    string
		show    string
		version int
		want    int
		code    string
	}{
		{"unknown show", "nope", 3, 404, "SHOW_NOT_FOUND"},
		{"closed show", "shut", 3, 409, "SHOW_NOT_BOOKABLE"},
		{"cancelled show", "gone", 4, 409, "SHOW_NOT_BOOKABLE"},
		{"old version", "show1", 2, 409, "SHOW_VERSION_MISMATCH"},
		{"future version", "show1", 4, 409, "SHOW_VERSION_MISMATCH"},
		{"current version", "show1", 3, 201, ""},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			hs := newHarness(t)
			rec := hs.post(tt.show, "u1", map[string]any{"seatIds": []string{"A1"}, "showVersion": tt.version})
			if rec.Code != tt.want {
				t.Fatalf("code=%d body=%s", rec.Code, rec.Body)
			}
			if tt.code != "" && decode(t, rec)["code"] != tt.code {
				t.Fatalf("body %s", rec.Body)
			}
			if tt.want != 201 && hs.gate.calls.Load() != 0 {
				t.Fatal("must not reach Redis")
			}
		})
	}
}

func TestVersionBumpIsVisibleImmediately(t *testing.T) {
	hs := newHarness(t)
	if rec := hs.post("show1", "u1", validBody()); rec.Code != 201 {
		t.Fatal(rec.Code)
	}
	hs.shows.mu.Lock()
	hs.shows.states["show1"] = layout.ShowState{ShowID: "show1", ShowVersion: 4, Status: layout.StatusOpen}
	hs.shows.mu.Unlock()
	rec := hs.post("show1", "u2", validBody())
	if rec.Code != 409 || decode(t, rec)["code"] != "SHOW_VERSION_MISMATCH" {
		t.Fatalf("code=%d body=%s", rec.Code, rec.Body)
	}
	rec = hs.post("show1", "u2", map[string]any{"seatIds": []string{"A1"}, "showVersion": 4})
	if rec.Code != 201 || hs.gate.holds[1].ShowVersion != 4 {
		t.Fatalf("code=%d", rec.Code)
	}
}

func TestAdmissionMatrix(t *testing.T) {
	hs := newHarness(t)
	other := newAdmissionKeys(t)
	hs.rev.revoked["hot1/revoked-jti"] = true
	tests := []struct {
		name  string
		show  string
		token string
		want  int
		code  string
	}{
		{"hot, missing token", "hot1", "", 403, "ADMISSION_REQUIRED"},
		{"hot, valid token", "hot1", hs.keys.token(t, "u1", "hot1", "j1", time.Minute), 201, ""},
		{"hot, garbage token", "hot1", "abc.def", 403, "ADMISSION_INVALID"},
		{"hot, wrong signing key", "hot1", other.token(t, "u1", "hot1", "j2", time.Minute), 403, "ADMISSION_INVALID"},
		{"hot, expired", "hot1", hs.keys.token(t, "u1", "hot1", "j3", -time.Minute), 403, "ADMISSION_INVALID"},
		{"hot, token for another user", "hot1", hs.keys.token(t, "someone-else", "hot1", "j4", time.Minute), 403, "ADMISSION_INVALID"},
		{"hot, token for another show", "hot1", hs.keys.token(t, "u1", "show1", "j5", time.Minute), 403, "ADMISSION_INVALID"},
		{"hot, revoked", "hot1", hs.keys.token(t, "u1", "hot1", "revoked-jti", time.Minute), 403, "ADMISSION_INVALID"},
		{"not hot, no token", "show1", "", 201, ""},
		{"not hot, garbage token ignored", "show1", "abc.def", 201, ""},
	}
	for i, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			// A fresh idempotency key per case; a fresh user hold is not tracked by the fake gate.
			rec := do(hs.h, "POST", path(tt.show), hs.env.token(t, "u1"), map[string]any{"seatIds": []string{"A1"}, "showVersion": 3},
				hdr("Idempotency-Key", "adm-"+string(rune('a'+i))), hdr("X-Admission-Token", tt.token))
			if rec.Code != tt.want {
				t.Fatalf("code=%d body=%s", rec.Code, rec.Body)
			}
			if tt.code != "" && decode(t, rec)["code"] != tt.code {
				t.Fatalf("body %s", rec.Body)
			}
		})
	}
}

func TestAdmissionRevocationRedisErrorFailsClosed(t *testing.T) {
	hs := newHarness(t)
	hs.rev.err = errors.New("redis down")
	tok := hs.keys.token(t, "u1", "hot1", "j1", time.Minute)
	rec := hs.post("hot1", "u1", validBody(), hdr("X-Admission-Token", tok))
	if rec.Code != 503 || decode(t, rec)["code"] != "REDIS_UNAVAILABLE" || hs.gate.calls.Load() != 0 {
		t.Fatalf("code=%d body=%s", rec.Code, rec.Body)
	}
}

func TestFailedHoldDoesNotConsumeAdmissionLease(t *testing.T) {
	hs := newHarness(t)
	hs.gate.holdFn = func(_ redisgate.HoldParams, call int) (redisgate.Result, error) {
		if call == 1 {
			return redisgate.Result{Err: "SEAT_HELD", FailedSeats: []string{"A1"}}, nil
		}
		return redisgate.Result{OK: true, Counter: 9}, nil
	}
	tok := hs.keys.token(t, "u1", "hot1", "lease-1", time.Minute)
	if rec := hs.post("hot1", "u1", validBody(), hdr("X-Admission-Token", tok)); rec.Code != 409 {
		t.Fatalf("first: %d", rec.Code)
	}
	if rec := hs.post("hot1", "u1", validBody(), hdr("X-Admission-Token", tok)); rec.Code != 201 {
		t.Fatalf("retry with the same lease: %d %s", rec.Code, rec.Body)
	}
}

func TestGateErrorMapping(t *testing.T) {
	tests := []struct {
		name   string
		res    redisgate.Result
		err    error
		want   int
		code   string
		seats  []any
		header string
	}{
		{"seat held", redisgate.Result{Err: "SEAT_HELD", FailedSeats: []string{"A2"}}, nil, 409, "SEAT_ALREADY_HELD", []any{"A2"}, ""},
		{"active hold", redisgate.Result{Err: "ACTIVE_HOLD_EXISTS"}, nil, 409, "ACTIVE_HOLD_EXISTS", nil, ""},
		{"cap", redisgate.Result{Err: "CAP_EXCEEDED"}, nil, 400, "CAP_EXCEEDED", nil, ""},
		{"duplicate", redisgate.Result{Err: "DUPLICATE_SEAT"}, nil, 400, "DUPLICATE_SEAT", nil, ""},
		{"unknown seat", redisgate.Result{Err: "UNKNOWN_SEAT"}, nil, 400, "UNKNOWN_SEAT", nil, ""},
		{"stale generation", redisgate.Result{Err: "STALE_GENERATION"}, nil, 503, "GENERATION_RECOVERING", nil, "Retry-After"},
		{"redis error", redisgate.Result{}, errors.New("dial tcp: refused"), 503, "REDIS_UNAVAILABLE", nil, "Retry-After"},
		{"bad identifier", redisgate.Result{}, redisgate.ErrBadIdentifier, 400, "VALIDATION_ERROR", nil, ""},
		{"unmapped code", redisgate.Result{Err: "WAT"}, nil, 500, "INTERNAL", nil, ""},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			hs := newHarness(t)
			hs.gate.holdFn = func(redisgate.HoldParams, int) (redisgate.Result, error) { return tt.res, tt.err }
			rec := hs.post("show1", "u1", validBody())
			if rec.Code != tt.want {
				t.Fatalf("code=%d body=%s", rec.Code, rec.Body)
			}
			m := decode(t, rec)
			if m["code"] != tt.code {
				t.Fatalf("body %s", rec.Body)
			}
			if tt.seats != nil {
				got, _ := m["seatIds"].([]any)
				if len(got) != len(tt.seats) || got[0] != tt.seats[0] {
					t.Fatalf("seatIds %v", m["seatIds"])
				}
			}
			if tt.header != "" && rec.Header().Get(tt.header) == "" {
				t.Fatalf("missing %s", tt.header)
			}
			if strings.Contains(rec.Body.String(), "refused") {
				t.Fatal("internal error text leaked")
			}
		})
	}
}

func TestLayoutNotLoadedRetriesExactlyOnce(t *testing.T) {
	t.Run("loads then succeeds", func(t *testing.T) {
		hs := newHarness(t)
		hs.gate.holdFn = func(_ redisgate.HoldParams, call int) (redisgate.Result, error) {
			if call == 1 {
				return redisgate.Result{Err: "LAYOUT_NOT_LOADED"}, nil
			}
			return redisgate.Result{OK: true, Counter: 1}, nil
		}
		if rec := hs.post("show1", "u1", validBody()); rec.Code != 201 {
			t.Fatalf("code=%d body=%s", rec.Code, rec.Body)
		}
		if hs.shows.loads != 1 || hs.gate.calls.Load() != 2 {
			t.Fatalf("loads=%d holds=%d", hs.shows.loads, hs.gate.calls.Load())
		}
	})
	t.Run("still not loaded gives up after one retry", func(t *testing.T) {
		hs := newHarness(t)
		hs.gate.holdFn = func(redisgate.HoldParams, int) (redisgate.Result, error) {
			return redisgate.Result{Err: "LAYOUT_NOT_LOADED"}, nil
		}
		rec := hs.post("show1", "u1", validBody())
		if rec.Code != 503 || hs.shows.loads != 1 || hs.gate.calls.Load() != 2 {
			t.Fatalf("code=%d loads=%d holds=%d", rec.Code, hs.shows.loads, hs.gate.calls.Load())
		}
	})
	t.Run("load failure is a 503, no retry", func(t *testing.T) {
		hs := newHarness(t)
		hs.shows.loadFn = func() error { return errors.New("pg down") }
		hs.gate.holdFn = func(redisgate.HoldParams, int) (redisgate.Result, error) {
			return redisgate.Result{Err: "LAYOUT_NOT_LOADED"}, nil
		}
		if rec := hs.post("show1", "u1", validBody()); rec.Code != 503 || hs.gate.calls.Load() != 1 {
			t.Fatalf("code=%d holds=%d", rec.Code, hs.gate.calls.Load())
		}
	})
}

func TestFailClosedWhenGenerationNotOK(t *testing.T) {
	hs := newHarness(t)
	hs.gen.ok.Store(false)
	rec := hs.post("show1", "u1", validBody())
	if rec.Code != 503 || decode(t, rec)["code"] != "GENERATION_RECOVERING" || rec.Header().Get("Retry-After") == "" {
		t.Fatalf("hold: code=%d body=%s", rec.Code, rec.Body)
	}
	id := "00000000-0000-4000-8000-000000000001"
	r1 := do(hs.h, "POST", path("show1")+"/"+id+"/renew", hs.env.token(t, "u1"), nil)
	r2 := do(hs.h, "DELETE", path("show1")+"/"+id, hs.env.token(t, "u1"), nil)
	if r1.Code != 503 || r2.Code != 503 {
		t.Fatalf("renew=%d release=%d", r1.Code, r2.Code)
	}
	if hs.gate.calls.Load() != 0 || len(hs.shows.states) == 0 {
		t.Fatal("no Redis call may happen while the generation is not ok")
	}
	hs.gen.ok.Store(true)
	if rec := hs.post("show1", "u1", validBody()); rec.Code != 201 {
		t.Fatalf("recovered: %d", rec.Code)
	}
}

func TestIdempotentReplay(t *testing.T) {
	hs := newHarness(t)
	first := hs.post("show1", "u1", validBody())
	again := hs.post("show1", "u1", validBody())
	if first.Code != 201 || again.Code != 201 || first.Body.String() != again.Body.String() {
		t.Fatalf("first=%d %s again=%d %s", first.Code, first.Body, again.Code, again.Body)
	}
	if hs.gate.calls.Load() != 1 || len(hs.events.held) != 1 {
		t.Fatalf("a replay must not hold again: gate=%d events=%d", hs.gate.calls.Load(), len(hs.events.held))
	}
	// Same key, different body.
	diff := hs.post("show1", "u1", map[string]any{"seatIds": []string{"B1"}, "showVersion": 3})
	if diff.Code != 422 || decode(t, diff)["code"] != "IDEMPOTENCY_KEY_REUSED" {
		t.Fatalf("code=%d body=%s", diff.Code, diff.Body)
	}
	// Seat order is part of the body; a different user with the same key is independent.
	other := hs.post("show1", "u2", validBody(), hdr("Idempotency-Key", "k-u1"))
	if other.Code != 201 || hs.gate.calls.Load() != 2 {
		t.Fatalf("other user: code=%d gate=%d", other.Code, hs.gate.calls.Load())
	}
}

func TestFailedAttemptIsNotStored(t *testing.T) {
	hs := newHarness(t)
	hs.gate.holdFn = func(_ redisgate.HoldParams, call int) (redisgate.Result, error) {
		if call == 1 {
			return redisgate.Result{Err: "SEAT_HELD", FailedSeats: []string{"A1"}}, nil
		}
		return redisgate.Result{OK: true, Counter: 2}, nil
	}
	if rec := hs.post("show1", "u1", validBody()); rec.Code != 409 {
		t.Fatalf("first: %d", rec.Code)
	}
	if rec := hs.post("show1", "u1", validBody()); rec.Code != 201 {
		t.Fatalf("retry after a failed attempt must be evaluated afresh: %d", rec.Code)
	}
}

func TestConcurrentIdenticalRequestsMakeOneHold(t *testing.T) {
	hs := newHarness(t)
	release := make(chan struct{})
	started := make(chan struct{})
	hs.gate.holdFn = func(redisgate.HoldParams, int) (redisgate.Result, error) {
		close(started)
		<-release
		return redisgate.Result{OK: true, Counter: 1}, nil
	}
	done := make(chan *recorder, 1)
	go func() { done <- hs.post("show1", "u1", validBody()) }()
	<-started
	second := hs.post("show1", "u1", validBody())
	if second.Code != 409 || decode(t, second)["code"] != "IDEMPOTENCY_IN_PROGRESS" || second.Header().Get("Retry-After") == "" {
		t.Fatalf("second: code=%d body=%s", second.Code, second.Body)
	}
	close(release)
	first := <-done
	if first.Code != 201 || hs.gate.calls.Load() != 1 {
		t.Fatalf("first=%d gate=%d", first.Code, hs.gate.calls.Load())
	}
	third := hs.post("show1", "u1", validBody())
	if third.Code != 201 || third.Body.String() != first.Body.String() {
		t.Fatalf("after completion the retry replays: %d", third.Code)
	}
}

func TestRenewAndRelease(t *testing.T) {
	id := "00000000-0000-4000-8000-000000000001"
	renew := "/v1/shows/show1/holds/" + id + "/renew"
	del := "/v1/shows/show1/holds/" + id

	t.Run("renew ok", func(t *testing.T) {
		hs := newHarness(t)
		rec := do(hs.h, "POST", renew, hs.env.token(t, "u1"), nil)
		m := decode(t, rec)
		if rec.Code != 200 || m["holdId"] != id || m["expiresAt"] == "" {
			t.Fatalf("code=%d body=%s", rec.Code, rec.Body)
		}
	})
	t.Run("release ok emits event", func(t *testing.T) {
		hs := newHarness(t)
		rec := do(hs.h, "DELETE", del, hs.env.token(t, "u1"), nil)
		if rec.Code != 204 || rec.Body.Len() != 0 || len(hs.events.released) != 1 || hs.events.released[0].HoldID != id {
			t.Fatalf("code=%d events=%+v", rec.Code, hs.events.released)
		}
	})
	errCases := []struct {
		name string
		res  redisgate.Result
		err  error
		want int
		code string
	}{
		{"not found", redisgate.Result{Err: "HOLD_NOT_FOUND"}, nil, 404, "HOLD_NOT_FOUND"},
		{"another user's hold is a 404 not a 403", redisgate.Result{Err: "NOT_OWNER"}, nil, 404, "HOLD_NOT_FOUND"},
		{"mismatch", redisgate.Result{Err: "HOLD_MISMATCH"}, nil, 404, "HOLD_NOT_FOUND"},
		{"renew twice", redisgate.Result{Err: "RENEW_LIMIT"}, nil, 409, "RENEW_LIMIT"},
		{"hold lost", redisgate.Result{Err: "HOLD_LOST"}, nil, 409, "HOLD_LOST"},
		{"reserving", redisgate.Result{Err: "BAD_STATE"}, nil, 409, "HOLD_NOT_RENEWABLE"},
		{"stale generation", redisgate.Result{Err: "STALE_GENERATION"}, nil, 503, "GENERATION_RECOVERING"},
		{"redis error", redisgate.Result{}, errors.New("boom"), 503, "REDIS_UNAVAILABLE"},
	}
	for _, tt := range errCases {
		for _, op := range []string{"renew", "release"} {
			t.Run(op+" "+tt.name, func(t *testing.T) {
				if op == "release" && (tt.res.Err == "RENEW_LIMIT" || tt.res.Err == "BAD_STATE" || tt.res.Err == "HOLD_LOST") {
					t.Skip("renew-only outcome")
				}
				hs := newHarness(t)
				fn := func(string, string, string) (redisgate.Result, error) { return tt.res, tt.err }
				hs.gate.renewFn, hs.gate.releaseFn = fn, fn
				var rec *recorder
				if op == "renew" {
					rec = do(hs.h, "POST", renew, hs.env.token(t, "u1"), nil)
				} else {
					rec = do(hs.h, "DELETE", del, hs.env.token(t, "u1"), nil)
				}
				if rec.Code != tt.want || decode(t, rec)["code"] != tt.code {
					t.Fatalf("code=%d body=%s", rec.Code, rec.Body)
				}
				if strings.Contains(rec.Body.String(), "u1") || strings.Contains(rec.Body.String(), "u2") {
					t.Fatal("response reveals a user id")
				}
				if tt.want != 204 && len(hs.events.released) != 0 {
					t.Fatal("failed release must not emit an event")
				}
			})
		}
	}
	t.Run("bad hold id", func(t *testing.T) {
		hs := newHarness(t)
		rec := do(hs.h, "DELETE", "/v1/shows/show1/holds/not-a-uuid", hs.env.token(t, "u1"), nil)
		if rec.Code != 404 || hs.gate.calls.Load() != 0 {
			t.Fatalf("code=%d", rec.Code)
		}
	})
	t.Run("unknown show", func(t *testing.T) {
		hs := newHarness(t)
		rec := do(hs.h, "DELETE", "/v1/shows/nope/holds/"+id, hs.env.token(t, "u1"), nil)
		if rec.Code != 404 || decode(t, rec)["code"] != "SHOW_NOT_FOUND" {
			t.Fatalf("code=%d", rec.Code)
		}
	})
	t.Run("release passes the caller's identity to the gate", func(t *testing.T) {
		hs := newHarness(t)
		var gotUser string
		hs.gate.releaseFn = func(_, user, _ string) (redisgate.Result, error) {
			gotUser = user
			return redisgate.Result{OK: true}, nil
		}
		do(hs.h, "DELETE", del, hs.env.token(t, "mallory"), nil)
		if gotUser != "mallory" {
			t.Fatalf("gate user %q: ownership must come from the JWT only", gotUser)
		}
	})
}

func TestPerShowConcurrencyBound(t *testing.T) {
	hs := newHarness(t, func(c *hold.Config, _ *hold.Deps) { c.ConcurrencyPerShow = 1 })
	release := make(chan struct{})
	started := make(chan struct{})
	hs.gate.holdFn = func(redisgate.HoldParams, int) (redisgate.Result, error) {
		close(started)
		<-release
		return redisgate.Result{OK: true, Counter: 1}, nil
	}
	done := make(chan *recorder, 1)
	go func() { done <- hs.post("show1", "u1", validBody()) }()
	<-started
	begin := time.Now()
	rec := hs.post("show1", "u2", validBody())
	if rec.Code != 503 || decode(t, rec)["code"] != "SEAT_SERVICE_OVERLOADED" || rec.Header().Get("Retry-After") == "" {
		t.Fatalf("code=%d body=%s", rec.Code, rec.Body)
	}
	if time.Since(begin) > time.Second {
		t.Fatal("over-bound must fail immediately, not queue")
	}
	// Another show is unaffected by this show's bound.
	other := hs.post("hot1", "u3", validBody(), hdr("X-Admission-Token", hs.keys.token(t, "u3", "hot1", "j", time.Minute)))
	if other.Code == 503 {
		t.Fatalf("bound must be per show: %s", other.Body)
	}
	close(release)
	if first := <-done; first.Code != 201 {
		t.Fatalf("first=%d", first.Code)
	}
	// Capacity returns after completion.
	hs.gate.holdFn = nil
	if rec := hs.post("show1", "u2", validBody()); rec.Code != 201 {
		t.Fatalf("after release: %d", rec.Code)
	}
}

func TestPerUserRateLimit(t *testing.T) {
	hs := newHarness(t)
	now := time.Unix(1_700_000_000, 0)
	lim := hold.NewUserLimiter(5, 5, func() time.Time { return now })
	svc := hold.NewService(hold.Config{MaxSeats: 6, HoldTTL: time.Minute, ConcurrencyPerShow: 8, AdmissionKey: hs.keys.pub},
		hold.Deps{Gate: hs.gate, Shows: hs.shows, Gen: hs.gen, Revocations: hs.rev, Idem: hs.idem, Log: discardLog()})
	h := router(t, hs.env, hold.NewHandlers(svc, lim), nil)
	id := "00000000-0000-4000-8000-000000000001"
	call := func(user string) *recorder {
		return do(h, "DELETE", "/v1/shows/show1/holds/"+id, hs.env.token(t, user), nil)
	}
	for i := 0; i < 5; i++ {
		if rec := call("u1"); rec.Code == 429 {
			t.Fatalf("request %d limited too early", i)
		}
	}
	rec := call("u1")
	if rec.Code != 429 || decode(t, rec)["code"] != "TOO_MANY_REQUESTS" || rec.Header().Get("Retry-After") == "" {
		t.Fatalf("code=%d body=%s hdr=%v", rec.Code, rec.Body, rec.Header())
	}
	if rec := call("u2"); rec.Code == 429 {
		t.Fatal("limit is per user")
	}
	now = now.Add(250 * time.Millisecond) // one token refills at 5/s
	if rec := call("u1"); rec.Code == 429 {
		t.Fatal("token should have refilled")
	}
}

func TestHealthAndReadiness(t *testing.T) {
	hs := newHarness(t)
	var ready atomic.Bool
	ready.Store(true)
	h := router(t, hs.env, hold.NewHandlers(hold.NewService(hold.Config{MaxSeats: 6, HoldTTL: time.Minute, AdmissionKey: hs.keys.pub},
		hold.Deps{Gate: hs.gate, Shows: hs.shows, Gen: hs.gen, Revocations: hs.rev, Idem: hs.idem}), nil),
		map[string]api.Check{
			"postgres": func(context.Context) error { return nil },
			"redis": func(context.Context) error {
				if !ready.Load() {
					return errors.New("down")
				}
				return nil
			},
		})
	if rec := do(h, "GET", "/healthz", "", nil); rec.Code != 200 {
		t.Fatalf("healthz %d", rec.Code)
	}
	if rec := do(h, "GET", "/readyz", "", nil); rec.Code != 200 {
		t.Fatalf("readyz %d", rec.Code)
	}
	ready.Store(false)
	rec := do(h, "GET", "/readyz", "", nil)
	if rec.Code != 503 || do(h, "GET", "/healthz", "", nil).Code != 200 {
		t.Fatalf("readyz=%d (healthz must stay 200)", rec.Code)
	}
}

func TestRecoversOrphanedHoldAfterLostResponse(t *testing.T) {
	exp := time.Now().Add(4 * time.Minute).UTC().Truncate(time.Millisecond)
	info := redisgate.HoldInfo{HoldID: "11111111-1111-4111-8111-111111111111", SeatIDs: []string{"A2", "A1"}, ShowVersion: 3,
		Generation: 7, Counter: 42, State: "HELD", ExpiresAt: exp}
	tests := []struct {
		name   string
		gate   func(*fakeGate)
		seats  []string
		want   int
		code   string
		wantID string
	}{
		{"active hold, same seats in another order", func(g *fakeGate) {
			g.holdFn = func(redisgate.HoldParams, int) (redisgate.Result, error) {
				return redisgate.Result{Err: "ACTIVE_HOLD_EXISTS"}, nil
			}
		}, []string{"A1", "A2"}, 201, "", info.HoldID},
		{"ambiguous redis error on the hold call", func(g *fakeGate) {
			g.holdFn = func(redisgate.HoldParams, int) (redisgate.Result, error) {
				return redisgate.Result{}, context.DeadlineExceeded
			}
		}, []string{"A1", "A2"}, 201, "", info.HoldID},
		{"different seat set stays 409", func(g *fakeGate) {
			g.holdFn = func(redisgate.HoldParams, int) (redisgate.Result, error) {
				return redisgate.Result{Err: "ACTIVE_HOLD_EXISTS"}, nil
			}
		}, []string{"A1", "A3"}, 409, "ACTIVE_HOLD_EXISTS", ""},
		{"subset stays 409", func(g *fakeGate) {
			g.holdFn = func(redisgate.HoldParams, int) (redisgate.Result, error) {
				return redisgate.Result{Err: "ACTIVE_HOLD_EXISTS"}, nil
			}
		}, []string{"A1"}, 409, "ACTIVE_HOLD_EXISTS", ""},
		{"redis really down stays 503", func(g *fakeGate) {
			g.holdFn = func(redisgate.HoldParams, int) (redisgate.Result, error) {
				return redisgate.Result{}, errors.New("down")
			}
			g.activeFn = func(string, string) (redisgate.HoldInfo, bool, error) {
				return redisgate.HoldInfo{}, false, errors.New("down")
			}
		}, []string{"A1", "A2"}, 503, "REDIS_UNAVAILABLE", ""},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			hs := newHarness(t)
			hs.gate.activeFn = func(string, string) (redisgate.HoldInfo, bool, error) { return info, true, nil }
			tt.gate(hs.gate)
			rec := hs.post("show1", "u1", map[string]any{"seatIds": tt.seats, "showVersion": 3})
			if rec.Code != tt.want {
				t.Fatalf("code=%d body=%s", rec.Code, rec.Body)
			}
			if tt.want == 201 {
				m := decode(t, rec)
				f := m["fencing"].(map[string]any)
				if m["holdId"] != tt.wantID || f["counter"] != float64(42) || f["generation"] != float64(7) ||
					m["expiresAt"] != exp.Format(time.RFC3339Nano) {
					t.Fatalf("not the original hold: %v", m)
				}
				// The idempotency record is finished: a replay does not touch Redis again.
				before := hs.gate.calls.Load()
				if again := hs.post("show1", "u1", map[string]any{"seatIds": tt.seats, "showVersion": 3}); again.Body.String() != rec.Body.String() || hs.gate.calls.Load() != before {
					t.Fatalf("replay differs or hit Redis")
				}
			} else if decode(t, rec)["code"] != tt.code {
				t.Fatalf("body %s", rec.Body)
			}
		})
	}
	t.Run("stale or foreign records are not recovered", func(t *testing.T) {
		for name, mod := range map[string]func(*redisgate.HoldInfo){
			"other showVersion": func(i *redisgate.HoldInfo) { i.ShowVersion = 2 },
			"reserving":         func(i *redisgate.HoldInfo) { i.State = "RESERVING" },
			"expired":           func(i *redisgate.HoldInfo) { i.ExpiresAt = time.Now().Add(-time.Second) },
		} {
			hs := newHarness(t)
			i := info
			mod(&i)
			hs.gate.activeFn = func(string, string) (redisgate.HoldInfo, bool, error) { return i, true, nil }
			hs.gate.holdFn = func(redisgate.HoldParams, int) (redisgate.Result, error) {
				return redisgate.Result{Err: "ACTIVE_HOLD_EXISTS"}, nil
			}
			if rec := hs.post("show1", "u1", map[string]any{"seatIds": []string{"A1", "A2"}, "showVersion": 3}); rec.Code != 409 {
				t.Fatalf("%s: code=%d", name, rec.Code)
			}
		}
	})
}

func TestShowStateLookupsAreCoalescedButAccurate(t *testing.T) {
	hs := newHarness(t)
	hs.shows.delay = 30 * time.Millisecond
	const n = 60
	var wg sync.WaitGroup
	start := make(chan struct{})
	codes := make([]int, n)
	for i := 0; i < n; i++ {
		user := "u" + strings.Repeat("x", i%3) + string(rune('A'+i%26)) + string(rune('a'+i/26))
		tok := hs.env.token(t, user)
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			<-start
			codes[i] = do(hs.h, "POST", path("show1"), tok, validBody(), hdr("Idempotency-Key", "k")).Code
		}(i)
	}
	close(start)
	wg.Wait()
	for i, c := range codes {
		if c != 201 {
			t.Fatalf("request %d: %d", i, c)
		}
	}
	if calls := hs.shows.stateCalls.Load(); calls >= n/2 {
		t.Fatalf("%d concurrent holds caused %d State queries, want far fewer", n, calls)
	}
	// No TTL cache: a bump is visible to the very next request.
	hs.shows.mu.Lock()
	hs.shows.states["show1"] = layout.ShowState{ShowID: "show1", ShowVersion: 4, Status: layout.StatusOpen}
	hs.shows.mu.Unlock()
	if rec := hs.post("show1", "late", validBody()); rec.Code != 409 || decode(t, rec)["code"] != "SHOW_VERSION_MISMATCH" {
		t.Fatalf("bump not visible: %d %s", rec.Code, rec.Body)
	}
}

func TestIdemKeyHasNoUserKeyCollision(t *testing.T) {
	a := hold.IdemRedisKey(hold.IdemKey{ShowID: "S", UserID: "a", Key: "b:c"})
	b := hold.IdemRedisKey(hold.IdemKey{ShowID: "S", UserID: "a:b", Key: "c"})
	if a == b {
		t.Fatalf("collision: %s", a)
	}
	if !strings.HasPrefix(a, "idem:{S}:") || !strings.HasPrefix(b, "idem:{S}:") {
		t.Fatalf("keys must stay hash-tagged by show: %s %s", a, b)
	}
	if strings.Contains(a, "{S}:a:") {
		t.Fatal("raw user id must not appear in the key")
	}
}

func TestHoldOutcomesAreCounted(t *testing.T) {
	hs := newHarness(t)
	count := func(outcome string) float64 { return testutil.ToFloat64(metrics.HoldRequests.WithLabelValues(outcome)) }
	expect := func(outcome string, do func()) {
		t.Helper()
		before := count(outcome)
		do()
		if got := count(outcome); got != before+1 {
			t.Errorf("%s: %v -> %v", outcome, before, got)
		}
	}
	expect("held", func() { hs.post("show1", "u1", validBody()) })
	expect("conflict", func() { hs.post("shut", "u2", validBody()) })
	expect("rejected", func() { hs.post("show1", "u3", map[string]any{"seatIds": []string{}, "showVersion": 3}) })
	expect("unavailable", func() {
		hs.gen.ok.Store(false)
		hs.post("show1", "u4", validBody())
		hs.gen.ok.Store(true)
	})
	limited := hold.NewHandlers(nil, hold.NewUserLimiter(0.001, 1, nil))
	h := router(t, hs.env, limited, nil)
	req := func() { do(h, "POST", path("show1"), hs.env.token(t, "u5"), nil) }
	req() // takes the only token; no Idempotency-Key, so the nil service is never reached
	expect("throttled", req)
}
