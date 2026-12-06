// Package db opens Postgres connection pools for the Seat Service.
package db

import (
	"context"
	"expvar"
	"fmt"
	"log/slog"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"
)

// Open creates a pool with the pgx default size and verifies connectivity.
func Open(ctx context.Context, url string) (*pgxpool.Pool, error) {
	return OpenSized(ctx, url, 0)
}

// OpenSized is Open with an explicit MaxConns (0 keeps the default). A
// connection above the server's max_connections fails at use, so the sum over
// every pool and replica must stay below Postgres max_connections.
func OpenSized(ctx context.Context, url string, maxConns int32) (*pgxpool.Pool, error) {
	cfg, err := pgxpool.ParseConfig(url)
	if err != nil {
		return nil, fmt.Errorf("db config: %w", err)
	}
	if maxConns > 0 {
		cfg.MaxConns = maxConns
	}
	pool, err := pgxpool.NewWithConfig(ctx, cfg)
	if err != nil {
		return nil, fmt.Errorf("db open: %w", err)
	}
	if err := pool.Ping(ctx); err != nil {
		pool.Close()
		return nil, fmt.Errorf("db ping: %w", err)
	}
	return pool, nil
}

// WatchPool publishes the pool's counters as the expvar "seat_pg_pool_<name>"
// (cheap, read on demand; mount expvar.Handler to scrape it) and logs them at
// info level every interval until ctx ends (a few lines a minute), so a load run can show how long callers waited for a connection
// (EmptyAcquireCount, AcquireDurationMs) and how saturated the pool was.
func WatchPool(ctx context.Context, name string, pool *pgxpool.Pool, log *slog.Logger, interval time.Duration) {
	snap := func() map[string]any {
		s := pool.Stat()
		return map[string]any{
			"maxConns": s.MaxConns(), "acquiredConns": s.AcquiredConns(), "idleConns": s.IdleConns(),
			"acquireCount": s.AcquireCount(), "emptyAcquireCount": s.EmptyAcquireCount(),
			"canceledAcquireCount": s.CanceledAcquireCount(), "acquireDurationMs": s.AcquireDuration().Milliseconds(),
		}
	}
	if v := "seat_pg_pool_" + name; expvar.Get(v) == nil {
		expvar.Publish(v, expvar.Func(func() any { return snap() }))
	}
	t := time.NewTicker(interval)
	defer t.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-t.C:
			{
				s := snap()
				log.Info("postgres pool", "pool", name, "maxConns", s["maxConns"], "acquired", s["acquiredConns"], "idle", s["idleConns"],
					"acquireCount", s["acquireCount"], "emptyAcquire", s["emptyAcquireCount"], "acquireWaitMs", s["acquireDurationMs"])
			}
		}
	}
}
