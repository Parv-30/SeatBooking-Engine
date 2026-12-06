// Package redistest is the integration-test harness for the waiting room.
// Settings come from REDIS_ADDR / REDIS_PASSWORD; when absent they are built
// from deploy/compose/.env (gitignored) against the local Compose stack. The
// dev Redis may hold other data: tests only delete keys of the unique show
// ids they created and never FLUSHDB/FLUSHALL.
package redistest

import (
	"bufio"
	"context"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/redis/go-redis/v9"

	"seatflow/services/waiting-room/internal/queue"
)

// Client returns a connected client.
func Client(t testing.TB) *redis.Client {
	t.Helper()
	env := loadDotEnv()
	addr := first(os.Getenv("REDIS_ADDR"), "127.0.0.1:6379")
	pw := first(os.Getenv("REDIS_PASSWORD"), env["REDIS_PASSWORD"])
	rdb := redis.NewClient(&redis.Options{Addr: addr, Password: pw, DialTimeout: 3 * time.Second, PoolSize: 64})
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	if err := rdb.Ping(ctx).Err(); err != nil {
		t.Fatalf("redistest: ping failed (set REDIS_ADDR/REDIS_PASSWORD or deploy/compose/.env): %v", err)
	}
	t.Cleanup(func() { rdb.Close() })
	return rdb
}

// ShowID returns a fresh canonical show UUID and deletes only that show's keys
// (and its registry entry) when the test ends.
func ShowID(t testing.TB, rdb *redis.Client) string {
	t.Helper()
	id := uuid.NewString()
	t.Cleanup(func() {
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		rdb.SRem(ctx, queue.ActiveKey, id)
		var cursor uint64
		for {
			keys, next, err := rdb.Scan(ctx, cursor, "*{"+id+"}*", 500).Result()
			if err != nil {
				return
			}
			if len(keys) > 0 {
				rdb.Del(ctx, keys...)
			}
			if cursor = next; cursor == 0 {
				return
			}
		}
	})
	return id
}

func first(vs ...string) string {
	for _, v := range vs {
		if v != "" {
			return v
		}
	}
	return ""
}

// loadDotEnv reads deploy/compose/.env from the nearest ancestor. Values are never logged.
func loadDotEnv() map[string]string {
	out := map[string]string{}
	dir, err := os.Getwd()
	if err != nil {
		return out
	}
	for {
		f, err := os.Open(filepath.Join(dir, "deploy", "compose", ".env"))
		if err == nil {
			defer f.Close()
			sc := bufio.NewScanner(f)
			for sc.Scan() {
				line := strings.TrimSpace(sc.Text())
				if line == "" || strings.HasPrefix(line, "#") {
					continue
				}
				if k, v, ok := strings.Cut(line, "="); ok {
					out[strings.TrimSpace(k)] = strings.Trim(strings.TrimSpace(v), `"'`)
				}
			}
			return out
		}
		parent := filepath.Dir(dir)
		if parent == dir {
			return out
		}
		dir = parent
	}
}
