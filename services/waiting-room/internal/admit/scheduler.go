// Package admit runs the per-show admission scheduler. Any number of replicas
// run it; for each show only the replica holding the Redis leader lock admits
// (the lock is checked inside the same Lua script that pops and writes leases,
// so a deposed leader cannot admit anyone).
package admit

import (
	"context"
	"log/slog"
	"sync"
	"time"

	"github.com/google/uuid"

	"seatflow/services/waiting-room/internal/queue"
)

// Store is the slice of queue.Queue the scheduler needs.
type Store interface {
	ActiveShows(ctx context.Context) ([]string, error)
	Admit(ctx context.Context, show, owner string, batch int, leaderTTL time.Duration, jtis []string) (queue.AdmitResult, error)
	ReleaseLeader(ctx context.Context, show, owner string) error
	Deactivate(ctx context.Context, show string) error
}

// MaxBatch bounds one tick's admissions (and the script's runtime).
const MaxBatch = 1000

// Config tunes the scheduler.
type Config struct {
	Owner       string // unique per replica; fences the leader lock
	RatePerSec  int
	Tick        time.Duration
	LeaderTTL   time.Duration
	Parallel    int // shows processed concurrently per tick (default 16)
	CallTimeout time.Duration

	// Now is the budget clock (injectable). Admission time itself is always
	// Redis TIME. Ticks, when non-nil, replaces the real ticker (tests).
	Now   func() time.Time
	Ticks <-chan time.Time
	Log   *slog.Logger
}

type showState struct {
	last time.Time
	acc  int64 // admission budget in micro-users
}

// Scheduler admits users from every active show's queue at RatePerSec.
type Scheduler struct {
	q   Store
	cfg Config

	mu     sync.Mutex
	shows  map[string]*showState
	closed bool
}

// New builds a Scheduler. An empty Owner is replaced by a random id.
func New(q Store, cfg Config) *Scheduler {
	if cfg.Owner == "" {
		cfg.Owner = uuid.NewString()
	}
	if cfg.Now == nil {
		cfg.Now = time.Now
	}
	if cfg.Parallel < 1 {
		cfg.Parallel = 16
	}
	if cfg.Tick <= 0 {
		cfg.Tick = 100 * time.Millisecond
	}
	if cfg.CallTimeout <= 0 {
		cfg.CallTimeout = 2 * time.Second
	}
	if cfg.Log == nil {
		cfg.Log = slog.Default()
	}
	return &Scheduler{q: q, cfg: cfg, shows: map[string]*showState{}}
}

// Owner returns this replica's leader-lock owner id.
func (s *Scheduler) Owner() string { return s.cfg.Owner }

// Run ticks until ctx ends, then releases every leader lock it holds.
func (s *Scheduler) Run(ctx context.Context) {
	ticks := s.cfg.Ticks
	if ticks == nil {
		t := time.NewTicker(s.cfg.Tick)
		defer t.Stop()
		ticks = t.C
	}
	for {
		select {
		case <-ctx.Done():
			s.releaseAll()
			return
		case <-ticks:
			s.Tick(ctx)
		}
	}
}

func (s *Scheduler) releaseAll() {
	s.mu.Lock()
	var led []string
	for show, st := range s.shows {
		if !st.last.IsZero() {
			led = append(led, show)
		}
	}
	s.shows = map[string]*showState{}
	s.mu.Unlock()
	for _, show := range led {
		ctx, cancel := context.WithTimeout(context.Background(), s.cfg.CallTimeout)
		if err := s.q.ReleaseLeader(ctx, show, s.cfg.Owner); err != nil {
			s.cfg.Log.Warn("release leader failed", "showId", show, "error", err.Error())
		}
		cancel()
	}
}

// Tick runs one scheduler pass over all active shows and waits for it.
func (s *Scheduler) Tick(ctx context.Context) {
	cctx, cancel := context.WithTimeout(ctx, s.cfg.CallTimeout)
	shows, err := s.q.ActiveShows(cctx)
	cancel()
	if err != nil {
		s.cfg.Log.Warn("list active shows failed", "error", err.Error())
		return
	}
	now := s.cfg.Now()
	sem := make(chan struct{}, s.cfg.Parallel)
	var wg sync.WaitGroup
	for _, show := range shows {
		sem <- struct{}{}
		wg.Add(1)
		go func() {
			defer func() { <-sem; wg.Done() }()
			s.tickShow(ctx, show, now)
		}()
	}
	wg.Wait()
}

func (s *Scheduler) tickShow(ctx context.Context, show string, now time.Time) {
	s.mu.Lock()
	st := s.shows[show]
	if st == nil {
		st = &showState{}
		s.shows[show] = st
	}
	// Budget since the last tick as leader (first tick: one tick interval),
	// capped at one second so a stall or a leadership change never bursts.
	elapsed := s.cfg.Tick
	if !st.last.IsZero() {
		elapsed = now.Sub(st.last)
	}
	if elapsed < 0 {
		elapsed = 0
	}
	if elapsed > time.Second {
		elapsed = time.Second
	}
	acc := st.acc + int64(s.cfg.RatePerSec)*elapsed.Microseconds()
	if max := int64(s.cfg.RatePerSec) * 1_000_000; acc > max {
		acc = max
	}
	batch := int(acc / 1_000_000)
	if batch > MaxBatch {
		batch = MaxBatch
	}
	s.mu.Unlock()

	jtis := make([]string, batch)
	for i := range jtis {
		jtis[i] = uuid.NewString()
	}
	cctx, cancel := context.WithTimeout(ctx, s.cfg.CallTimeout)
	res, err := s.q.Admit(cctx, show, s.cfg.Owner, batch, s.cfg.LeaderTTL, jtis)
	cancel()

	s.mu.Lock()
	switch {
	case err != nil:
		// Outcome unknown: keep the budget, do not advance the clock.
		s.mu.Unlock()
		s.cfg.Log.Warn("admit failed", "showId", show, "error", err.Error())
		return
	case !res.Leader:
		delete(s.shows, show)
	default:
		st.last = now
		st.acc = acc - int64(len(res.Admitted))*1_000_000
		if len(res.Admitted) < batch || st.acc < 0 { // queue ran dry: no banked burst
			st.acc = 0
		}
	}
	s.mu.Unlock()

	if res.Leader {
		if n := len(res.Admitted) + res.Reaped; n > 0 {
			s.cfg.Log.Info("admission tick", "showId", show, "admitted", len(res.Admitted), "reaped", res.Reaped, "queueSize", res.Size)
		}
		if res.Size == 0 {
			dctx, dcancel := context.WithTimeout(ctx, s.cfg.CallTimeout)
			if err := s.q.Deactivate(dctx, show); err != nil {
				s.cfg.Log.Warn("deactivate show failed", "showId", show, "error", err.Error())
			}
			dcancel()
		}
	}
}
