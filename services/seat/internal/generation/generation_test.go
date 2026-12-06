//go:build integration

package generation

import (
	"context"
	"errors"
	"io"
	"log/slog"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/redis/go-redis/v9"

	"seatflow/services/seat/internal/db/dbtest"
	"seatflow/services/seat/internal/redisgate"
	"seatflow/services/seat/internal/redisgate/redistest"
)

var quiet = slog.New(slog.NewJSONHandler(io.Discard, nil))

type fixture struct {
	pool  *pgxpool.Pool
	rdb   *redis.Client
	gate  *redisgate.Gate
	runID atomic.Value
}

func setup(t *testing.T) *fixture {
	t.Helper()
	f := &fixture{pool: dbtest.Pool(t), rdb: redistest.Client(t)}
	f.gate = redisgate.New(f.rdb)
	f.runID.Store("run-A")
	f.rdb.Del(context.Background(), genKey)
	return f
}

func (f *fixture) mgr() *Manager {
	m := New(f.pool, f.rdb, quiet, Config{LockTimeout: 400 * time.Millisecond, OpTimeout: 2 * time.Second})
	m.RunIDFunc = func(context.Context) (string, error) { return f.runID.Load().(string), nil }
	return m
}

func (f *fixture) dbGen(t *testing.T) (int64, string) {
	t.Helper()
	var g int64
	var r string
	if err := f.pool.QueryRow(context.Background(), `SELECT generation, run_id FROM redis_generation`).Scan(&g, &r); err != nil {
		t.Fatal(err)
	}
	return g, r
}

func (f *fixture) redisGen(t *testing.T) string {
	t.Helper()
	s, err := f.rdb.Get(context.Background(), genKey).Result()
	if err != nil {
		return ""
	}
	return s
}

func mustCheck(t *testing.T, m *Manager) {
	t.Helper()
	if err := m.Check(context.Background()); err != nil {
		t.Fatalf("Check: %v", err)
	}
}

func TestFreshDBCreatesGenerationOne(t *testing.T) {
	f := setup(t)
	m := f.mgr()
	if m.Ready() {
		t.Fatal("ready before first check")
	}
	mustCheck(t, m)
	if g, ok := m.Current(); !ok || g != 1 {
		t.Fatalf("Current = %d,%v", g, ok)
	}
	if g, r := f.dbGen(t); g != 1 || r != "run-A" {
		t.Fatalf("row = %d,%s", g, r)
	}
	if got := f.redisGen(t); got != "1" {
		t.Fatalf("sf:gen = %q", got)
	}
	// Steady state: no further bump.
	mustCheck(t, m)
	if g, _ := f.dbGen(t); g != 1 {
		t.Fatalf("needless bump: %d", g)
	}
}

func TestRedisRestartBumpsExactlyOnceAcrossReplicas(t *testing.T) {
	f := setup(t)
	mustCheck(t, f.mgr())

	// Simulated restart: new run_id and the key is gone.
	f.runID.Store("run-B")
	f.rdb.Del(context.Background(), genKey)

	ms := make([]*Manager, 5)
	for i := range ms {
		ms[i] = f.mgr()
	}
	var wg sync.WaitGroup
	errs := make([]error, len(ms))
	for i, m := range ms {
		wg.Add(1)
		go func() {
			defer wg.Done()
			errs[i] = m.Check(context.Background())
		}()
	}
	wg.Wait()
	// Losers may see a transient error; one more Check each must settle them
	// at the new generation with ok=true.
	for i, m := range ms {
		mustCheck(t, m)
		if g, ok := m.Current(); !ok || g != 2 {
			t.Fatalf("manager %d Current = %d,%v firstErr=%v", i, g, ok, errs[i])
		}
	}
	if g, r := f.dbGen(t); g != 2 || r != "run-B" {
		t.Fatalf("row = %d,%s (want exactly one bump)", g, r)
	}
	if got := f.redisGen(t); got != "2" {
		t.Fatalf("sf:gen = %q", got)
	}
}

func TestOldGenerationHoldIsStaleAfterBump(t *testing.T) {
	f := setup(t)
	m := f.mgr()
	mustCheck(t, m)
	old, _ := m.Current()

	ctx := context.Background()
	show := redistest.ShowID(t, f.rdb)
	if err := f.gate.LoadLayout(ctx, show, []string{"A1", "A2"}); err != nil {
		t.Fatal(err)
	}
	hold := func(gen int64, user, id string) redisgate.Result {
		r, err := f.gate.Hold(ctx, redisgate.HoldParams{ShowID: show, UserID: user, HoldID: id, SeatIDs: []string{"A1"},
			ShowVersion: 1, Generation: gen, TTL: time.Minute, MaxSeats: 6, Now: time.Now()})
		if err != nil {
			t.Fatal(err)
		}
		return r
	}
	if r := hold(old, "u0", "h0"); !r.OK {
		t.Fatalf("hold under current generation: %+v", r)
	}

	f.runID.Store("run-B")
	mustCheck(t, m)
	cur, ok := m.Current()
	if !ok || cur != old+1 {
		t.Fatalf("Current = %d,%v", cur, ok)
	}
	if r := hold(old, "u1", "h1"); r.OK || r.Err != "STALE_GENERATION" {
		t.Fatalf("old-generation hold = %+v", r)
	}
}

func TestNotReadyWhileAdvisoryLockHeld(t *testing.T) {
	f := setup(t)
	m := f.mgr()
	mustCheck(t, m)

	ctx := context.Background()
	conn, err := f.pool.Acquire(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := conn.Exec(ctx, `SELECT pg_advisory_lock($1)`, lockKey); err != nil {
		t.Fatal(err)
	}
	released := false
	release := func() {
		if !released {
			released = true
			_, _ = conn.Exec(ctx, `SELECT pg_advisory_unlock($1)`, lockKey)
			conn.Release()
		}
	}
	defer release()

	f.runID.Store("run-B") // forces the slow path
	start := time.Now()
	err = m.Check(ctx)
	if err == nil {
		t.Fatal("Check succeeded while the lock was held")
	}
	if d := time.Since(start); d > 5*time.Second {
		t.Fatalf("Check blocked %v (lock timeout not honoured)", d)
	}
	if _, ok := m.Current(); ok {
		t.Fatal("Current ok while recovery blocked")
	}
	if g, _ := f.dbGen(t); g != 1 {
		t.Fatalf("bumped without the lock: %d", g)
	}

	release()
	mustCheck(t, m)
	if g, ok := m.Current(); !ok || g != 2 {
		t.Fatalf("after release Current = %d,%v", g, ok)
	}
}

func TestRedisUnreachableFailsClosed(t *testing.T) {
	f := setup(t)
	m := f.mgr()
	mustCheck(t, m)

	bad := redis.NewClient(&redis.Options{Addr: "127.0.0.1:1", DialTimeout: 200 * time.Millisecond, MaxRetries: -1})
	defer bad.Close()
	m2 := New(f.pool, bad, quiet, Config{OpTimeout: 500 * time.Millisecond})
	if err := m2.Check(context.Background()); err == nil {
		t.Fatal("Check succeeded against unreachable Redis")
	}
	if _, ok := m2.Current(); ok || m2.Ready() {
		t.Fatal("ok with unreachable Redis")
	}

	// An already-ready manager flips to not-ready when Redis goes away.
	m.rdb = bad
	m.RunIDFunc = m.infoRunID
	if err := m.Check(context.Background()); err == nil {
		t.Fatal("expected error")
	}
	if _, ok := m.Current(); ok {
		t.Fatal("still ok after Redis failure")
	}
}

func TestPostgresErrorFailsClosed(t *testing.T) {
	f := setup(t)
	m := f.mgr()
	mustCheck(t, m)
	f.pool.Close()
	if err := m.Check(context.Background()); err == nil {
		t.Fatal("expected error with closed pool")
	}
	if _, ok := m.Current(); ok {
		t.Fatal("ok with Postgres down")
	}
}

// A vanished sf:gen with an unchanged run_id cannot prove Redis continuity
// (RFC: bump whenever continuity cannot be proven), so it bumps. Only the very
// first start (row created in this Check) publishes generation 1 without a bump.
func TestGenKeyDeletedBumps(t *testing.T) {
	f := setup(t)
	m := f.mgr()
	mustCheck(t, m)
	f.rdb.Del(context.Background(), genKey)
	mustCheck(t, m)
	if g, ok := m.Current(); !ok || g != 2 {
		t.Fatalf("Current = %d,%v", g, ok)
	}
	if g, _ := f.dbGen(t); g != 2 {
		t.Fatalf("generation = %d", g)
	}
	if got := f.redisGen(t); got != "2" {
		t.Fatalf("sf:gen = %q", got)
	}
}

// Snapshot-style restart: sf:gen survives (restored data) but run_id changes.
func TestSnapshotRestartKeepingGenKeyBumpsOnce(t *testing.T) {
	f := setup(t)
	mustCheck(t, f.mgr())
	f.runID.Store("run-B") // sf:gen still "1"
	ms := []*Manager{f.mgr(), f.mgr(), f.mgr()}
	var wg sync.WaitGroup
	for _, m := range ms {
		wg.Add(1)
		go func() { defer wg.Done(); _ = m.Check(context.Background()) }()
	}
	wg.Wait()
	for i, m := range ms {
		mustCheck(t, m)
		if g, ok := m.Current(); !ok || g != 2 {
			t.Fatalf("manager %d = %d,%v", i, g, ok)
		}
	}
	if g, r := f.dbGen(t); g != 2 || r != "run-B" {
		t.Fatalf("row = %d,%s", g, r)
	}
}

// While the bump is blocked, sf:gen is already deleted so every replica's holds fail closed.
func TestGenKeyDeletedBeforeBumpTransaction(t *testing.T) {
	f := setup(t)
	m := f.mgr()
	mustCheck(t, m)
	old, _ := m.Current()
	ctx := context.Background()
	show := redistest.ShowID(t, f.rdb)
	if err := f.gate.LoadLayout(ctx, show, []string{"A1"}); err != nil {
		t.Fatal(err)
	}
	conn, err := f.pool.Acquire(ctx)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Release()
	if _, err := conn.Exec(ctx, `SELECT pg_advisory_lock($1)`, lockKey); err != nil {
		t.Fatal(err)
	}
	defer conn.Exec(ctx, `SELECT pg_advisory_unlock($1)`, lockKey) //nolint:errcheck

	f.runID.Store("run-B")
	if err := m.Check(ctx); err == nil {
		t.Fatal("Check succeeded while blocked")
	}
	if got := f.redisGen(t); got != "" {
		t.Fatalf("sf:gen = %q, want deleted before the bump", got)
	}
	r, err := f.gate.Hold(ctx, redisgate.HoldParams{ShowID: show, UserID: "u", HoldID: "h", SeatIDs: []string{"A1"},
		ShowVersion: 1, Generation: old, TTL: time.Minute, MaxSeats: 6, Now: time.Now()})
	if err != nil || r.OK || r.Err != "STALE_GENERATION" {
		t.Fatalf("hold = %+v, %v", r, err)
	}
}

func TestContextCancelMidCheckFailsClosed(t *testing.T) {
	f := setup(t)
	m := f.mgr()
	mustCheck(t, m)
	ctx := context.Background()
	conn, err := f.pool.Acquire(ctx)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Release()
	if _, err := conn.Exec(ctx, `SELECT pg_advisory_lock($1)`, lockKey); err != nil {
		t.Fatal(err)
	}
	defer conn.Exec(ctx, `SELECT pg_advisory_unlock($1)`, lockKey) //nolint:errcheck
	f.runID.Store("run-B")
	cctx, cancel := context.WithCancel(ctx)
	go func() { time.Sleep(100 * time.Millisecond); cancel() }()
	m.cfg.LockTimeout = 10 * time.Second
	if err := m.Check(cctx); err == nil {
		t.Fatal("expected error")
	}
	if _, ok := m.Current(); ok {
		t.Fatal("ok after cancelled check")
	}
}

func TestStalenessGuardUsesInjectedClock(t *testing.T) {
	f := setup(t)
	m := f.mgr()
	m.cfg.Interval = time.Second
	now := time.Now()
	m.Now = func() time.Time { return now }
	mustCheck(t, m)
	if _, ok := m.Current(); !ok {
		t.Fatal("not ok after check")
	}
	now = now.Add(3 * time.Second)
	if _, ok := m.Current(); !ok {
		t.Fatal("ok expected at exactly 3*Interval")
	}
	now = now.Add(time.Millisecond)
	if _, ok := m.Current(); ok {
		t.Fatal("stale verification still ok")
	}
	mustCheck(t, m)
	if _, ok := m.Current(); !ok {
		t.Fatal("not ok after re-verify")
	}
}

func TestFailedCheckWarnIsRateLimited(t *testing.T) {
	f := setup(t)
	var buf lockedBuf
	m := New(f.pool, f.rdb, slog.New(slog.NewJSONHandler(&buf, nil)), Config{})
	now := time.Now()
	m.Now = func() time.Time { return now }
	e := errors.New("boom")
	m.warnLimited(e)
	m.warnLimited(e)
	now = now.Add(31 * time.Second)
	m.warnLimited(e)
	m.warnLimited(errors.New("other"))
	if n := strings.Count(buf.String(), "generation check failed"); n != 3 {
		t.Fatalf("warns = %d, want 3", n)
	}
}

type lockedBuf struct {
	mu sync.Mutex
	b  strings.Builder
}

func (l *lockedBuf) Write(p []byte) (int, error) {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.b.Write(p)
}
func (l *lockedBuf) String() string { l.mu.Lock(); defer l.mu.Unlock(); return l.b.String() }

func TestMismatchedGenKeyDetectedWithinOneCheck(t *testing.T) {
	f := setup(t)
	m := f.mgr()
	mustCheck(t, m)

	// Someone rewinds sf:gen: repaired in place, never trusted meanwhile.
	f.rdb.Set(context.Background(), genKey, "0", 0)
	mustCheck(t, m)
	if got := f.redisGen(t); got != "1" {
		t.Fatalf("sf:gen = %q", got)
	}

	// sf:gen ahead of the DB (restored DB backup): bump past it, never lower it.
	f.rdb.Set(context.Background(), genKey, "7", 0)
	mustCheck(t, m)
	if g, ok := m.Current(); !ok || g != 8 {
		t.Fatalf("Current = %d,%v", g, ok)
	}
	if got := f.redisGen(t); got != "8" {
		t.Fatalf("sf:gen = %q", got)
	}
	f.rdb.Set(context.Background(), genKey, "garbage", 0)
	mustCheck(t, m)
	// Unparsable value: continuity unproven, bump.
	if got := f.redisGen(t); got != strconv.Itoa(9) {
		t.Fatalf("sf:gen after garbage = %q", got)
	}
}

func TestRunStopsOnCancel(t *testing.T) {
	f := setup(t)
	m := f.mgr()
	m.cfg.Interval = 20 * time.Millisecond
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() { m.Run(ctx); close(done) }()
	deadline := time.Now().Add(3 * time.Second)
	for !m.Ready() {
		if time.Now().After(deadline) {
			t.Fatal("never became ready")
		}
		time.Sleep(10 * time.Millisecond)
	}
	// Key vanishes: the ticker bumps and republishes.
	f.rdb.Del(context.Background(), genKey)
	for f.redisGen(t) != "2" {
		if time.Now().After(deadline) {
			t.Fatal("key not restored by Run")
		}
		time.Sleep(10 * time.Millisecond)
	}
	cancel()
	select {
	case <-done:
	case <-time.After(3 * time.Second):
		t.Fatal("Run did not stop")
	}
	if m.Ready() {
		t.Fatal("ready after stop")
	}
}

// With every pool connection busy, taking the advisory lock fails after
// OpTimeout instead of waiting for the caller's context (which has no deadline).
func TestLockAcquireIsBoundedWhenPoolIsExhausted(t *testing.T) {
	f := setup(t)
	appURL, _ := dbtest.URLs(t)
	cfg, err := pgxpool.ParseConfig(appURL)
	if err != nil {
		t.Fatal(err)
	}
	cfg.MaxConns = 1
	small, err := pgxpool.NewWithConfig(context.Background(), cfg)
	if err != nil {
		t.Fatal(err)
	}
	defer small.Close()
	busy, err := small.Acquire(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	defer busy.Release()

	m := New(small, f.rdb, quiet, Config{LockTimeout: 400 * time.Millisecond, OpTimeout: 300 * time.Millisecond})
	start := time.Now()
	release, err := m.lock(context.Background())
	if err == nil {
		release()
		t.Fatal("lock succeeded on an exhausted pool")
	}
	if d := time.Since(start); d > 2*time.Second {
		t.Fatalf("lock waited %v for a connection (OpTimeout 300ms)", d)
	}
}
