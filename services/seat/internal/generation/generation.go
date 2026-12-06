// Package generation owns the Redis fencing generation (project-rules.md invariant 4,
// RFC 0001 section 4).
//
// The durable generation lives in the single-row Postgres table
// redis_generation together with the Redis run_id it belongs to. Whenever
// continuity of the Redis data cannot be proven (run_id changed, sf:gen
// missing, unparsable or ahead of the database) the generation is bumped in one
// transaction under an advisory lock, and only after that commit is sf:gen set
// in Redis. As soon as a mismatch is seen sf:gen is deleted and this manager
// goes not-ready, so holds fail closed on every replica at once. Current()
// reports ok=false whenever recovery is in progress, Redis or Postgres cannot be
// reached, or the last full verification is older than 3*Interval (invariant 5).
//
// Logging uses log/slog (the module does not import libs/platform/logx yet).
package generation

import (
	"context"
	_ "embed"
	"errors"
	"fmt"
	"log/slog"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/redis/go-redis/v9"
)

// lockKey is the fixed advisory-lock key serialising generation changes.
const lockKey int64 = 0x5EA7F10A

const (
	genKey       = "sf:gen"
	warnInterval = 30 * time.Second
	staleFactor  = 3
)

//go:embed scripts/set_gen.lua
var setGenSrc string

var setGen = redis.NewScript(setGenSrc)

// Config tunes the manager. Zero values take defaults.
type Config struct {
	Interval    time.Duration // Run tick, default 2s (GEN_CHECK_INTERVAL)
	LockTimeout time.Duration // max wait for the advisory lock, default 3s
	OpTimeout   time.Duration // per Redis / Postgres operation, default 2s
}

func (c Config) withDefaults() Config {
	if c.Interval <= 0 {
		c.Interval = 2 * time.Second
	}
	if c.LockTimeout <= 0 {
		c.LockTimeout = 3 * time.Second
	}
	if c.OpTimeout <= 0 {
		c.OpTimeout = 2 * time.Second
	}
	return c
}

// Manager keeps Postgres and Redis agreed on the current generation. Its pool
// needs MaxConns >= 2 (see lock).
type Manager struct {
	pool *pgxpool.Pool
	rdb  *redis.Client
	log  *slog.Logger
	cfg  Config

	// RunIDFunc reports the Redis run_id; defaults to parsing INFO server.
	// Set before Run/Check; tests inject changing values.
	RunIDFunc func(ctx context.Context) (string, error)
	// Now is the clock (injectable for tests).
	Now func() time.Time

	checkMu sync.Mutex // serialises Check on one instance

	mu           sync.RWMutex
	gen          int64
	ok           bool
	lastVerified time.Time
	lastWarn     map[string]time.Time
}

// New builds a Manager. It is not ready until the first successful Check.
func New(pool *pgxpool.Pool, rdb *redis.Client, log *slog.Logger, cfg Config) *Manager {
	if log == nil {
		log = slog.Default()
	}
	m := &Manager{pool: pool, rdb: rdb, log: log, cfg: cfg.withDefaults(), Now: time.Now, lastWarn: map[string]time.Time{}}
	m.RunIDFunc = m.infoRunID
	return m
}

// Current returns the generation to fence with. ok is false while recovery is
// in progress, Redis/Postgres cannot be verified, or the last successful
// verification is older than 3*Interval (covers a hung or dead Run loop).
func (m *Manager) Current() (int64, bool) {
	m.mu.RLock()
	defer m.mu.RUnlock()
	if !m.ok || m.Now().Sub(m.lastVerified) > staleFactor*m.cfg.Interval {
		return m.gen, false
	}
	return m.gen, true
}

// Ready is the readiness-probe view of Current.
func (m *Manager) Ready() bool {
	_, ok := m.Current()
	return ok
}

func (m *Manager) setReady(gen int64) {
	m.mu.Lock()
	was := m.ok
	m.gen, m.ok, m.lastVerified = gen, true, m.Now()
	m.mu.Unlock()
	if !was {
		m.log.Info("generation manager ready", "generation", gen, "reason", "verified")
	}
}

func (m *Manager) setNotReady(reason string) {
	m.mu.Lock()
	was := m.ok
	m.ok = false
	m.mu.Unlock()
	if was {
		m.log.Info("generation manager not ready", "reason", reason)
	}
}

// warnLimited logs a failed check at most once per warnInterval per error text.
func (m *Manager) warnLimited(err error) {
	key, now := err.Error(), m.Now()
	m.mu.Lock()
	last, seen := m.lastWarn[key]
	if seen && now.Sub(last) < warnInterval {
		m.mu.Unlock()
		return
	}
	m.lastWarn[key] = now
	m.mu.Unlock()
	m.log.Warn("generation check failed; holds fail closed", "err", key)
}

// Run performs the start-up check, then re-checks every Interval until ctx ends.
func (m *Manager) Run(ctx context.Context) {
	tick := time.NewTicker(m.cfg.Interval)
	defer tick.Stop()
	for {
		if err := m.Check(ctx); err != nil && ctx.Err() == nil {
			m.warnLimited(err)
		}
		select {
		case <-ctx.Done():
			m.setNotReady("stopped")
			return
		case <-tick.C:
		}
	}
}

type row struct {
	gen   int64
	runID string
}

type state int

const (
	stMatch   state = iota // sf:gen equals the DB generation
	stMissing              // key absent
	stOlder                // lower than the DB generation (publish pending or stale)
	stForeign              // higher than the DB generation
	stBad                  // unparsable
)

type observation struct {
	row     row
	created bool // row created by this very Check (first start)
	st      state
	val     int64
}

// Check verifies, and if needed repairs, the generation. On any error the
// manager is left not-ready (fail closed).
func (m *Manager) Check(ctx context.Context) (err error) {
	m.checkMu.Lock()
	defer m.checkMu.Unlock()
	defer func() {
		if err != nil {
			m.setNotReady(err.Error())
		}
	}()

	runID, err := m.runID(ctx)
	if err != nil {
		return fmt.Errorf("redis run_id: %w", err)
	}
	r, created, err := m.readOrCreate(ctx, runID)
	if err != nil {
		return err
	}
	st, v, err := m.redisState(ctx, r.gen)
	if err != nil {
		return err
	}
	if r.runID == runID && st == stMatch {
		m.setReady(r.gen)
		return nil
	}
	// Fail closed everywhere first: not ready here, and sf:gen removed so every
	// replica's holds get STALE_GENERATION before the bump transaction starts.
	// Only a pending publish of the same generation (older value) keeps the key.
	m.setNotReady("recovering")
	if st != stMissing && !(r.runID == runID && st == stOlder) {
		c, cancel := m.opCtx(ctx)
		err := m.rdb.Del(c, genKey).Err()
		cancel()
		if err != nil {
			return fmt.Errorf("redis del %s: %w", genKey, err)
		}
	}
	return m.repair(ctx, runID, observation{row: r, created: created, st: st, val: v})
}

func (m *Manager) opCtx(ctx context.Context) (context.Context, context.CancelFunc) {
	return context.WithTimeout(ctx, m.cfg.OpTimeout)
}

func (m *Manager) infoRunID(ctx context.Context) (string, error) {
	s, err := m.rdb.Info(ctx, "server").Result()
	if err != nil {
		return "", err
	}
	for _, line := range strings.Split(s, "\n") {
		if v, ok := strings.CutPrefix(strings.TrimSpace(line), "run_id:"); ok && v != "" {
			return v, nil
		}
	}
	return "", errors.New("run_id not found in INFO server")
}

func (m *Manager) runID(ctx context.Context) (string, error) {
	c, cancel := m.opCtx(ctx)
	defer cancel()
	return m.RunIDFunc(c)
}

// redisState compares sf:gen with dbGen and returns its numeric value.
func (m *Manager) redisState(ctx context.Context, dbGen int64) (state, int64, error) {
	c, cancel := m.opCtx(ctx)
	defer cancel()
	s, err := m.rdb.Get(c, genKey).Result()
	if errors.Is(err, redis.Nil) {
		return stMissing, 0, nil
	}
	if err != nil {
		return 0, 0, fmt.Errorf("redis get %s: %w", genKey, err)
	}
	v, perr := strconv.ParseInt(s, 10, 64)
	switch {
	case perr != nil:
		return stBad, 0, nil
	case v == dbGen:
		return stMatch, v, nil
	case v < dbGen:
		return stOlder, v, nil
	default:
		return stForeign, v, nil
	}
}

func scanRow(r pgx.Row) (row, error) {
	var out row
	err := r.Scan(&out.gen, &out.runID)
	return out, err
}

// readOrCreate reads the single row, creating generation 1 when absent.
func (m *Manager) readOrCreate(ctx context.Context, runID string) (row, bool, error) {
	c, cancel := m.opCtx(ctx)
	defer cancel()
	const sel = `SELECT generation, run_id FROM redis_generation WHERE id`
	r, err := scanRow(m.pool.QueryRow(c, sel))
	created := false
	if errors.Is(err, pgx.ErrNoRows) {
		tag, err2 := m.pool.Exec(c, `INSERT INTO redis_generation (generation, run_id) VALUES (1, $1) ON CONFLICT (id) DO NOTHING`, runID)
		if err2 != nil {
			return row{}, false, fmt.Errorf("create generation row: %w", err2)
		}
		created = tag.RowsAffected() == 1
		r, err = scanRow(m.pool.QueryRow(c, sel))
	}
	if err != nil {
		return row{}, false, fmt.Errorf("read generation row: %w", err)
	}
	return r, created, nil
}

// lock takes the advisory lock as a SESSION lock on a dedicated connection and
// holds it until after the Redis publish, so a replica that deleted sf:gen or
// observed a half-finished bump can never trigger a second bump for the same
// event. try-lock with retries bounds the wait (LockTimeout) and honours ctx.
// It needs TWO pool connections at once (this dedicated session plus the
// ordinary queries run while it is held), so the pool must have MaxConns >= 2
// (the pgxpool default is max(4, NumCPU)).
// release drops the connection if the unlock fails, which frees the lock.
func (m *Manager) lock(ctx context.Context) (release func(), err error) {
	// Bounded: with every pool connection busy (or Postgres down) Acquire would
	// otherwise wait for as long as the caller's ctx allows.
	actx, acancel := m.opCtx(ctx)
	conn, err := m.pool.Acquire(actx)
	acancel()
	if err != nil {
		return nil, fmt.Errorf("acquire conn: %w", err)
	}
	deadline := time.Now().Add(m.cfg.LockTimeout)
	for {
		var got bool
		c, cancel := m.opCtx(ctx)
		err := conn.QueryRow(c, `SELECT pg_try_advisory_lock($1)`, lockKey).Scan(&got)
		cancel()
		if err != nil {
			conn.Release()
			return nil, fmt.Errorf("advisory lock: %w", err)
		}
		if got {
			break
		}
		if time.Now().After(deadline) {
			conn.Release()
			return nil, errors.New("advisory lock: timed out (another replica is recovering)")
		}
		select {
		case <-ctx.Done():
			conn.Release()
			return nil, ctx.Err()
		case <-time.After(20 * time.Millisecond):
		}
	}
	return func() {
		c, cancel := context.WithTimeout(context.Background(), m.cfg.OpTimeout)
		defer cancel()
		var ok bool
		if err := conn.QueryRow(c, `SELECT pg_advisory_unlock($1)`, lockKey).Scan(&ok); err != nil || !ok {
			_ = conn.Hijack().Close(c) // closing the session releases the lock
			return
		}
		conn.Release()
	}, nil
}

// repair runs the slow path under the advisory lock. A replica that lost the
// race re-reads the row under the lock and adopts the new value without
// bumping. The Redis publish happens after the commit but before the lock is
// released, via a monotonic script, so it can never lower sf:gen.
func (m *Manager) repair(ctx context.Context, runID string, obs observation) error {
	release, err := m.lock(ctx)
	if err != nil {
		return err
	}
	defer release()

	// Re-read everything under the lock.
	st, v, err := m.redisState(ctx, obs.row.gen)
	if err != nil {
		return err
	}
	c, cancel := context.WithTimeout(ctx, 2*m.cfg.OpTimeout)
	defer cancel()
	tx, err := m.pool.Begin(c)
	if err != nil {
		return fmt.Errorf("begin: %w", err)
	}
	defer tx.Rollback(context.Background()) //nolint:errcheck
	cur, err := scanRow(tx.QueryRow(c, `SELECT generation, run_id FROM redis_generation WHERE id FOR UPDATE`))
	if err != nil {
		return fmt.Errorf("re-read generation row: %w", err)
	}
	// redisState compared against the pre-lock generation; redo against cur.
	if cur.gen != obs.row.gen {
		if st, v, err = m.redisState(ctx, cur.gen); err != nil {
			return err
		}
	}

	bump := false
	reason := ""
	var floor int64
	switch {
	case cur.runID != runID:
		bump, reason = true, "run_id changed"
	case cur.gen != obs.row.gen:
		// Another replica already repaired it: adopt, never bump twice.
	case st == stMatch, st == stOlder:
		// Complete a pending publish of the same generation.
	case st == stForeign || obs.st == stForeign: // obs.st: we already deleted the foreign value
		bump, reason, floor = true, "sf:gen ahead of database", max(v, obs.val)
	case obs.created:
		// First start: no earlier generation exists, publish generation 1.
	default: // missing or unparsable with unchanged run_id
		bump, reason = true, "sf:gen missing or unreadable, continuity unproven"
	}
	gen := cur.gen
	if bump {
		gen = max(cur.gen, floor) + 1
		if _, err = tx.Exec(c, `UPDATE redis_generation SET generation = $1, run_id = $2, updated_at = now() WHERE id`, gen, runID); err != nil {
			return fmt.Errorf("bump generation: %w", err)
		}
	}
	if err = tx.Commit(c); err != nil {
		return fmt.Errorf("commit: %w", err)
	}

	if st != stMatch || bump {
		pc, pcancel := m.opCtx(ctx)
		got, err := setGen.Run(pc, m.rdb, []string{genKey}, strconv.FormatInt(gen, 10)).Text()
		pcancel()
		if err != nil {
			return fmt.Errorf("publish %s=%d: %w", genKey, gen, err)
		}
		if got != strconv.FormatInt(gen, 10) {
			return fmt.Errorf("generation %d superseded by %s; re-checking", gen, got)
		}
	}
	m.setReady(gen)
	if bump {
		m.log.Info("redis generation bumped", "generation", gen, "previousGeneration", cur.gen, "runId", runID, "reason", reason)
	}
	return nil
}
