// Package dbtest is the integration-test harness for the Seat Service database.
//
// Integration test packages share one Postgres schema and Pool truncates every
// seat table at test start, so packages MUST run serially: use
// `go test -tags integration -p 1 ./...` (make test-int does this). Tests in
// one package run serially as long as they do not call t.Parallel.
//
// Settings come from SEAT_DB_URL / SEAT_MIGRATE_DB_URL. When absent they are
// built from deploy/compose/.env (gitignored) against the local Compose stack.
package dbtest

import (
	"bufio"
	"context"
	"fmt"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"

	"seatflow/services/seat/internal/db"
)

// Tables lists every seat table that is emptied at test start.
var Tables = []string{
	"reservation", "aggregate_seq", "redis_generation", "show_layout", "show_state", "seat_booking", "seat_hold_history",
	"booking_hold_flag", "processed_event", "outbox", "redis_repair", "redis_cleanup",
}

// URLs returns the app-role and owner-role connection URLs.
func URLs(t testing.TB) (appURL, ownerURL string) {
	t.Helper()
	appURL, ownerURL = os.Getenv("SEAT_DB_URL"), os.Getenv("SEAT_MIGRATE_DB_URL")
	if appURL != "" && ownerURL != "" {
		return appURL, ownerURL
	}
	env := loadDotEnv()
	host := first(os.Getenv("POSTGRES_HOST"), env["POSTGRES_HOST"], "127.0.0.1")
	port := first(os.Getenv("POSTGRES_HOST_PORT"), env["POSTGRES_HOST_PORT"], "5432")
	dbName := first(os.Getenv("POSTGRES_DB"), env["POSTGRES_DB"], "seatflow")
	build := func(user, pw string) string {
		if pw == "" {
			t.Fatalf("dbtest: no password for %s (set SEAT_DB_URL/SEAT_MIGRATE_DB_URL or deploy/compose/.env)", user)
		}
		u := url.URL{Scheme: "postgres", User: url.UserPassword(user, pw), Host: host + ":" + port, Path: "/" + dbName}
		return u.String()
	}
	if appURL == "" {
		appURL = build("seat_app", first(os.Getenv("SEAT_APP_PASSWORD"), env["SEAT_APP_PASSWORD"]))
	}
	if ownerURL == "" {
		ownerURL = build("seat_owner", first(os.Getenv("SEAT_OWNER_PASSWORD"), env["SEAT_OWNER_PASSWORD"]))
	}
	return appURL, ownerURL
}

// Pool migrates the schema, connects as seat_app and empties all seat tables
// (DELETE; sequences are not reset).
func Pool(t testing.TB) *pgxpool.Pool {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	appURL, ownerURL := URLs(t)
	if err := db.Migrate(ctx, ownerURL); err != nil {
		t.Fatalf("dbtest: migrate: %v", err)
	}
	pool, err := db.Open(ctx, appURL)
	if err != nil {
		t.Fatalf("dbtest: open: %v", err)
	}
	t.Cleanup(pool.Close)
	if err := clearTables(ctx, pool); err != nil {
		t.Fatalf("dbtest: truncate: %v", err)
	}
	return pool
}

// DropAll drops every table and sequence in the seat schema as the owner role,
// giving migration tests a genuinely empty schema.
func DropAll(t testing.TB) {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	_, ownerURL := URLs(t)
	conn, err := pgx.Connect(ctx, ownerURL)
	if err != nil {
		t.Fatalf("dbtest: owner connect: %v", err)
	}
	defer conn.Close(ctx)
	for _, q := range []struct{ list, kind string }{
		{`SELECT tablename FROM pg_tables WHERE schemaname = 'seat'`, "TABLE"},
		{`SELECT sequencename FROM pg_sequences WHERE schemaname = 'seat'`, "SEQUENCE"},
	} {
		rows, err := conn.Query(ctx, q.list)
		if err != nil {
			t.Fatalf("dbtest: list: %v", err)
		}
		var names []string
		for rows.Next() {
			var n string
			if err := rows.Scan(&n); err != nil {
				t.Fatal(err)
			}
			names = append(names, n)
		}
		rows.Close()
		for _, n := range names {
			if _, err := conn.Exec(ctx, fmt.Sprintf(`DROP %s IF EXISTS seat.%s CASCADE`, q.kind, pgx.Identifier{n}.Sanitize())); err != nil {
				t.Fatalf("dbtest: drop %s: %v", n, err)
			}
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

// loadDotEnv reads deploy/compose/.env from the repository root (nearest
// ancestor directory containing it). Values are never logged.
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

// clearTables empties every seat table with DELETE (seat_app has DML but not
// TRUNCATE, by design) in foreign-key-safe order.
func clearTables(ctx context.Context, pool *pgxpool.Pool) error {
	for _, tbl := range Tables {
		if _, err := pool.Exec(ctx, "DELETE FROM "+tbl); err != nil {
			return fmt.Errorf("clear %s: %w", tbl, err)
		}
	}
	return nil
}
