//go:build integration

// Package dbtest is the integration-test harness for the Audit Service database.
//
// Every Pool is a throw-away schema holding the real migrations, so the live
// audit schema is never touched. It needs the Compose stack's Postgres and its
// admin role (POSTGRES_USER / POSTGRES_PASSWORD, from the environment,
// SEATFLOW_ENV_FILE or deploy/compose/.env).
package dbtest

import (
	"bufio"
	"context"
	"crypto/rand"
	"encoding/hex"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"

	"seatflow/services/audit/internal/db"
	"seatflow/services/audit/migrations"
)

// Pool creates the schema, migrates it and returns a pool that acts as audit_app
// with that role's grants (SELECT and INSERT only). The schema is dropped when
// the test ends.
func Pool(t testing.TB) *pgxpool.Pool {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	env := loadDotEnv()
	user := first(os.Getenv("POSTGRES_USER"), env["POSTGRES_USER"], "seatflow_admin")
	pw := first(os.Getenv("POSTGRES_PASSWORD"), env["POSTGRES_PASSWORD"])
	if pw == "" {
		t.Fatal("dbtest: no POSTGRES_PASSWORD (set it or deploy/compose/.env)")
	}
	connURL := func(query url.Values) string {
		u := url.URL{Scheme: "postgres", User: url.UserPassword(user, pw),
			Host: first(os.Getenv("POSTGRES_HOST"), env["POSTGRES_HOST"], "127.0.0.1") + ":" +
				first(os.Getenv("POSTGRES_HOST_PORT"), env["POSTGRES_HOST_PORT"], "5432"),
			Path: "/" + first(os.Getenv("POSTGRES_DB"), env["POSTGRES_DB"], "seatflow"), RawQuery: query.Encode()}
		return u.String()
	}
	b := make([]byte, 5)
	_, _ = rand.Read(b)
	schema := "audit_t_" + hex.EncodeToString(b)
	admin := func(ctx context.Context, sql string) error {
		conn, err := pgx.Connect(ctx, connURL(nil))
		if err != nil {
			return err
		}
		defer conn.Close(ctx)
		_, err = conn.Exec(ctx, sql)
		return err
	}
	if err := admin(ctx, "CREATE SCHEMA "+schema); err != nil {
		t.Fatalf("dbtest: create schema: %v", err)
	}
	t.Cleanup(func() {
		c, cancel := context.WithTimeout(context.Background(), 15*time.Second)
		defer cancel()
		if err := admin(c, "DROP SCHEMA "+schema+" CASCADE"); err != nil {
			t.Logf("dbtest: drop schema %s: %v", schema, err)
		}
	})
	scoped := connURL(url.Values{"search_path": {schema}})
	if err := db.MigrateFS(ctx, scoped, migrations.FS); err != nil {
		t.Fatalf("dbtest: migrate: %v", err)
	}
	if err := admin(ctx, "GRANT USAGE ON SCHEMA "+schema+" TO audit_app;"+
		"GRANT SELECT, INSERT ON ALL TABLES IN SCHEMA "+schema+" TO audit_app;"+
		"GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA "+schema+" TO audit_app"); err != nil {
		t.Fatalf("dbtest: grants: %v", err)
	}
	cfg, err := pgxpool.ParseConfig(scoped)
	if err != nil {
		t.Fatalf("dbtest: config: %v", err)
	}
	cfg.AfterConnect = func(ctx context.Context, c *pgx.Conn) error {
		_, err := c.Exec(ctx, "SET ROLE audit_app")
		return err
	}
	pool, err := pgxpool.NewWithConfig(ctx, cfg)
	if err != nil {
		t.Fatalf("dbtest: pool: %v", err)
	}
	t.Cleanup(pool.Close) // runs before the schema is dropped
	return pool
}

// loadDotEnv reads SEATFLOW_ENV_FILE, else the nearest deploy/compose/.env above
// the working directory.
func loadDotEnv() map[string]string {
	out := map[string]string{}
	if path := os.Getenv("SEATFLOW_ENV_FILE"); path != "" {
		readEnvFile(path, out)
		return out
	}
	dir, err := os.Getwd()
	if err != nil {
		return out
	}
	for {
		if readEnvFile(filepath.Join(dir, "deploy", "compose", ".env"), out) {
			return out
		}
		parent := filepath.Dir(dir)
		if parent == dir {
			return out
		}
		dir = parent
	}
}

func readEnvFile(path string, out map[string]string) bool {
	f, err := os.Open(path)
	if err != nil {
		return false
	}
	defer f.Close()
	sc := bufio.NewScanner(f)
	for sc.Scan() {
		line := strings.TrimSpace(sc.Text())
		if k, v, ok := strings.Cut(line, "="); ok && !strings.HasPrefix(line, "#") {
			out[strings.TrimSpace(k)] = strings.Trim(strings.TrimSpace(v), `"'`)
		}
	}
	return true
}

func first(vs ...string) string {
	for _, v := range vs {
		if v != "" {
			return v
		}
	}
	return ""
}
