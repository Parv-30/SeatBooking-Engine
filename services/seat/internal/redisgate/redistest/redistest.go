// Package redistest is the integration-test harness for the Redis gate.
//
// Settings come from REDIS_ADDR / REDIS_PASSWORD; when absent they are built
// from deploy/compose/.env (gitignored) against the local Compose stack. The
// dev Redis may hold other data: tests only ever delete keys of the unique
// show IDs they created, and restore sf:gen, never FLUSHDB/FLUSHALL.
package redistest

import (
	"bufio"
	"context"
	"crypto/rand"
	"encoding/hex"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/redis/go-redis/v9"
)

const genKey = "sf:gen"

// Client returns a connected client and restores sf:gen when the test ends.
func Client(t testing.TB) *redis.Client {
	t.Helper()
	env := loadDotEnv()
	addr := first(os.Getenv("REDIS_ADDR"), "127.0.0.1:6379")
	pw := first(os.Getenv("REDIS_PASSWORD"), env["REDIS_PASSWORD"])
	rdb := redis.NewClient(&redis.Options{Addr: addr, Password: pw, DialTimeout: 3 * time.Second})
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	if err := rdb.Ping(ctx).Err(); err != nil {
		t.Fatalf("redistest: ping failed (set REDIS_ADDR/REDIS_PASSWORD or deploy/compose/.env): %v", err)
	}
	prev, err := rdb.Get(ctx, genKey).Result()
	hadGen := err == nil
	t.Cleanup(func() {
		c, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		if hadGen {
			rdb.Set(c, genKey, prev, 0)
		} else {
			rdb.Del(c, genKey)
		}
		rdb.Close()
	})
	return rdb
}

// ShowID returns a unique show id and deletes only that show's keys when the
// test ends (all show keys embed the hash tag {showID}).
func ShowID(t testing.TB, rdb *redis.Client) string {
	t.Helper()
	b := make([]byte, 6)
	_, _ = rand.Read(b)
	id := "t-" + hex.EncodeToString(b)
	t.Cleanup(func() {
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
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

// KeysOf lists the keys that exist for a show (for "wrote nothing" asserts).
func KeysOf(t testing.TB, rdb *redis.Client, showID string) []string {
	t.Helper()
	ctx := context.Background()
	var out []string
	var cursor uint64
	for {
		keys, next, err := rdb.Scan(ctx, cursor, "*{"+showID+"}*", 500).Result()
		if err != nil {
			t.Fatalf("redistest: scan: %v", err)
		}
		out = append(out, keys...)
		if cursor = next; cursor == 0 {
			return out
		}
	}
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
