// Package generation owns the Redis fencing generation (project-rules.md invariant 4,
// RFC 0001 section 4).
//
// The durable generation lives in the single-row Postgres table
// redis_generation together with the Redis run_id it belongs to. Whenever the
// observed run_id differs from the stored one (restart, restored snapshot,
// failover) the generation is bumped in one transaction under an advisory
// lock, and only after that commit is sf:gen set in Redis. Until then holds
// fail closed: Current() reports ok=false whenever recovery is in progress,
// Redis or Postgres cannot be reached, or sf:gen in Redis does not equal the
// generation this manager believes in (invariant 5).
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

	"seatflow/services/seat/internal/redisgate"
)

// lockKey is the fixed advisory-lock key serialising generation changes.
const lockKey int64 = 0x5EA7F10A

const genKey = "sf:gen"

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

// Manager keeps Postgres and Redis agreed on the current generation.
type Manager struct {
	pool *pgxpool.Pool
	rdb  *redis.Client
	gate *redisgate.Gate
	log  *slog.Logger
	cfg  Config

	// RunIDFunc reports the Redis run_id; defaults to parsing INFO server.
	// Set before Run/Check; tests inject changing values.
	RunIDFunc func(ctx context.Context) (string, error)

	checkMu sync.Mutex // serialises Check on one instance

	mu  sync.RWMutex
	gen int64
	ok  bool
}

// New builds a Manager. It is not ready until the first successful Check.
func New(pool *pgxpool.Pool, rdb *redis.Client, gate *redisgate.Gate, log *slog.Logger, cfg Config) *Manager {
	if log == nil {
		log = slog.Default()
	}
	m := &Manager{pool: pool, rdb: rdb, gate: gate, log: log, cfg: cfg.withDefaults()}
	m.RunIDFunc = m.infoRunID
	return m
}

// Current returns the generation to fence with. ok is false while recovery is
// in progress or Redis/Postgres cannot be verified; callers answer 503.
func (m *Manager) Current() (int64, bool) {
	m.mu.RLock()
	defer m.mu.RUnlock()
	return m.gen, m.ok
}

// Ready is the readiness-probe view of Current.
func (m *Manager) Ready() bool {
	_, ok := m.Current()
	return ok
}

func (m *Manager) setReady(gen int64) {
	m.mu.Lock()
	m.gen, m.ok = gen, true
	m.mu.Unlock()
}

func (m *Manager) setNotReady() {
	m.mu.Lock()
	m.ok = false
	m.mu.Unlock()
}

// Run performs the start-up check, then re-checks every Interval until ctx ends.
func (m *Manager) Run(ctx context.Context) {
	tick := time.NewTicker(m.cfg.Interval)
	defer tick.Stop()
	for {
		if err := m.Check(ctx); err != nil && ctx.Err() == nil {
			m.log.Warn("generation check failed; holds fail closed", "err", err)
		}
		select {
		case <-ctx.Done():
			m.setNotReady()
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
	stMissing              // key vanished
	stOlder                // lower than the DB generation (set not yet done, or stale)
	stForeign              // higher than the DB or unparsable: do not trust, bump past it
)

// Check verifies, and if needed repairs, the generation. On any error the
// manager is left not-ready (fail closed).
func (m *Manager) Check(ctx context.Context) (err error) {
	m.checkMu.Lock()
	defer m.checkMu.Unlock()
	defer func() {
		if err != nil {
			m.setNotReady()
		}
	}()

	runID, err := m.runID(ctx)
	if err != nil {
		return fmt.Errorf("redis run_id: %w", err)
	}
	r, err := m.readOrCreate(ctx, runID)
	if err != nil {
		return err
	}
	if r.runID == runID {
		st, _, err := m.redisState(ctx, r.gen)
		if err != nil {
			return err
		}
		if st == stMatch {
			m.setReady(r.gen)
			return nil
		}
	}
	// New run_id, or sf:gen missing/older/foreign: repair under the lock. Not
	// ready until both the commit and the Redis SET have succeeded.
	m.setNotReady()
	return m.repair(ctx, runID)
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

// redisState compares sf:gen with dbGen. It returns the raw numeric value of
// sf:gen when parsable (0 otherwise).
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
		return stForeign, 0, nil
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
func (m *Manager) readOrCreate(ctx context.Context, runID string) (row, error) {
	c, cancel := m.opCtx(ctx)
	defer cancel()
	const sel = `SELECT generation, run_id FROM redis_generation WHERE id`
	r, err := scanRow(m.pool.QueryRow(c, sel))
	if errors.Is(err, pgx.ErrNoRows) {
		if _, err = m.pool.Exec(c, `INSERT INTO redis_generation (generation, run_id) VALUES (1, $1) ON CONFLICT (id) DO NOTHING`, runID); err != nil {
			return row{}, fmt.Errorf("create generation row: %w", err)
		}
		r, err = scanRow(m.pool.QueryRow(c, sel))
	}
	if err != nil {
		return row{}, fmt.Errorf("read generation row: %w", err)
	}
	return r, nil
}

// repair runs the slow path. Locking choice: a transaction-level advisory lock
// (pg_advisory_xact_lock) inside the bump transaction. It is released by
// commit/rollback, so a crashed or cancelled replica can never leave the lock
// held (a session lock on a pooled connection could leak), and lock_timeout
// bounds the wait. The Redis publish happens after commit, outside the lock;
// it is a monotonic script, so a slower replica cannot lower sf:gen after a
// later bump has published.
func (m *Manager) repair(ctx context.Context, runID string) error {
	gen, bumped, err := m.bump(ctx, runID)
	if err != nil {
		return err
	}
	c, cancel := m.opCtx(ctx)
	defer cancel()
	got, err := setGen.Run(c, m.rdb, []string{genKey}, strconv.FormatInt(gen, 10)).Text()
	if err != nil {
		return fmt.Errorf("publish %s=%d: %w", genKey, gen, err)
	}
	if got != strconv.FormatInt(gen, 10) {
		return fmt.Errorf("generation %d superseded by %s; re-checking", gen, got)
	}
	m.setReady(gen)
	if bumped {
		m.log.Info("redis generation bumped", "generation", gen, "runId", runID)
	}
	return nil
}

// bump re-reads the row under the lock and, in one transaction, bumps the
// generation only when still needed. A replica that lost the race finds the
// new run_id already stored and adopts it without bumping.
func (m *Manager) bump(ctx context.Context, runID string) (gen int64, bumped bool, err error) {
	// Peek at sf:gen first so a "foreign" (higher) value is bumped past.
	var floor int64
	if r, err := m.readOrCreate(ctx, runID); err == nil {
		if st, v, err := m.redisState(ctx, r.gen); err != nil {
			return 0, false, err
		} else if st == stForeign {
			floor = v
		}
	} else {
		return 0, false, err
	}

	c, cancel := context.WithTimeout(ctx, m.cfg.LockTimeout+m.cfg.OpTimeout)
	defer cancel()
	tx, err := m.pool.Begin(c)
	if err != nil {
		return 0, false, fmt.Errorf("begin: %w", err)
	}
	defer tx.Rollback(context.Background()) //nolint:errcheck
	if _, err = tx.Exec(c, `SELECT set_config('lock_timeout', $1, true)`, strconv.FormatInt(m.cfg.LockTimeout.Milliseconds(), 10)+"ms"); err != nil {
		return 0, false, fmt.Errorf("set lock_timeout: %w", err)
	}
	if _, err = tx.Exec(c, `SELECT pg_advisory_xact_lock($1)`, lockKey); err != nil {
		return 0, false, fmt.Errorf("advisory lock: %w", err)
	}
	cur, err := scanRow(tx.QueryRow(c, `SELECT generation, run_id FROM redis_generation WHERE id FOR UPDATE`))
	if err != nil {
		return 0, false, fmt.Errorf("re-read generation row: %w", err)
	}
	gen = cur.gen
	// Needs a bump when the run_id moved on, or sf:gen is ahead of the DB.
	if cur.runID != runID || floor > cur.gen {
		next := max(cur.gen, floor) + 1
		if _, err = tx.Exec(c, `UPDATE redis_generation SET generation = $1, run_id = $2, updated_at = now() WHERE id`, next, runID); err != nil {
			return 0, false, fmt.Errorf("bump generation: %w", err)
		}
		gen, bumped = next, true
	}
	if err = tx.Commit(c); err != nil {
		return 0, false, fmt.Errorf("commit: %w", err)
	}
	return gen, bumped, nil
}
