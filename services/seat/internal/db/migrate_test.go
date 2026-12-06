//go:build integration

package db_test

import (
	"context"
	"errors"
	"io/fs"
	"testing"
	"testing/fstest"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgconn"

	"seatflow/services/seat/internal/db"
	"seatflow/services/seat/internal/db/dbtest"
	"seatflow/services/seat/migrations"
)

func ctxT(t *testing.T) context.Context {
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	t.Cleanup(cancel)
	return ctx
}

func TestMigrateAppliesOnEmptySchemaAndIsIdempotent(t *testing.T) {
	ctx := ctxT(t)
	dbtest.DropAll(t)
	_, owner := dbtest.URLs(t)
	if err := db.Migrate(ctx, owner); err != nil {
		t.Fatalf("first migrate: %v", err)
	}
	pool := dbtest.Pool(t) // migrates again: must be a no-op
	if err := db.Migrate(ctx, owner); err != nil {
		t.Fatalf("second migrate: %v", err)
	}
	var n int
	if err := pool.QueryRow(ctx, `SELECT count(*) FROM schema_migrations`).Scan(&n); err != nil || n != nMigrations(t) {
		t.Fatalf("schema_migrations rows = %d, err %v; want %d", n, err, nMigrations(t))
	}
	var tbl int
	if err := pool.QueryRow(ctx, `SELECT count(*) FROM pg_tables WHERE schemaname='seat' AND tablename = ANY($1)`,
		append([]string{}, dbtest.Tables...)).Scan(&tbl); err != nil || tbl != len(dbtest.Tables) {
		t.Fatalf("seat tables = %d, err %v; want %d", tbl, err, len(dbtest.Tables))
	}
}

func TestMigrateRefusesChangedChecksum(t *testing.T) {
	ctx := ctxT(t)
	dbtest.Pool(t)
	_, owner := dbtest.URLs(t)
	body, err := migrations.FS.ReadFile("0001_init.sql")
	if err != nil {
		t.Fatal(err)
	}
	edited := fstest.MapFS{"0001_init.sql": {Data: append(body, []byte("\n-- edited\n")...)}}
	err = db.MigrateFS(ctx, owner, edited)
	if !errors.Is(err, db.ErrChecksumMismatch) {
		t.Fatalf("want ErrChecksumMismatch, got %v", err)
	}
}

// A migration that fails halfway rolls back completely (no partial table, no
// schema_migrations row) and does not leave the advisory lock behind: the next
// migration run goes through.
func TestFailingMigrationRollsBackAndReleasesLock(t *testing.T) {
	ctx := ctxT(t)
	pool := dbtest.Pool(t)
	_, owner := dbtest.URLs(t)
	bad := fstest.MapFS{"9998_bad.sql": {Data: []byte("CREATE TABLE rollback_probe (id int); SELECT 1/0;")}}
	err := db.MigrateFS(ctx, owner, bad)
	if err == nil {
		t.Fatal("a failing migration must return an error")
	}
	var pe *pgconn.PgError
	if !errors.As(err, &pe) || pe.Code != "22012" { // division_by_zero
		t.Fatalf("want the Postgres error to be wrapped (22012), got %v", err)
	}
	var tables, rows int
	if err := pool.QueryRow(ctx, `SELECT count(*) FROM pg_tables WHERE schemaname='seat' AND tablename='rollback_probe'`).Scan(&tables); err != nil || tables != 0 {
		t.Fatalf("partial migration left a table behind: %d (%v)", tables, err)
	}
	if err := pool.QueryRow(ctx, `SELECT count(*) FROM schema_migrations WHERE version='9998_bad'`).Scan(&rows); err != nil || rows != 0 {
		t.Fatalf("failed migration was recorded as applied: %d (%v)", rows, err)
	}
	// The lock was released and the failed version is retried, not skipped.
	good := fstest.MapFS{"9998_bad.sql": {Data: []byte("CREATE TABLE rollback_probe (id int); ")}}
	if err := db.MigrateFS(ctx, owner, good); err != nil {
		t.Fatalf("migrate after a failure: %v", err)
	}
	if _, err := pool.Exec(ctx, `SELECT 1 FROM rollback_probe`); err != nil {
		t.Fatalf("fixed migration not applied: %v", err)
	}
	// Clean up as owner so later tests see the canonical schema.
	t.Cleanup(func() {
		c, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		conn, err := pgx.Connect(c, owner)
		if err != nil {
			return
		}
		defer conn.Close(c)
		_, _ = conn.Exec(c, `DROP TABLE IF EXISTS rollback_probe; DELETE FROM schema_migrations WHERE version='9998_bad'`)
	})
}

func TestAppRoleCannotCreateTable(t *testing.T) {
	ctx := ctxT(t)
	pool := dbtest.Pool(t)
	_, err := pool.Exec(ctx, `CREATE TABLE seat.evil (id int)`)
	var pe *pgconn.PgError
	if !errors.As(err, &pe) || pe.Code != "42501" {
		t.Fatalf("want permission denied (42501), got %v", err)
	}
}

func TestSeatBookingPrimaryKeyRejectsDuplicate(t *testing.T) {
	ctx := ctxT(t)
	pool := dbtest.Pool(t)
	ins := `INSERT INTO seat_booking (show_id, seat_id, booking_id, ownership_version, status, reserved_until)
	        VALUES ('s1','A1',$1, nextval('ownership_seq'),'PENDING_PAYMENT', now() + interval '10 minutes')`
	if _, err := pool.Exec(ctx, ins, "b1"); err != nil {
		t.Fatalf("first insert: %v", err)
	}
	_, err := pool.Exec(ctx, ins, "b2")
	var pe *pgconn.PgError
	if !errors.As(err, &pe) || pe.Code != "23505" {
		t.Fatalf("want unique violation (23505), got %v", err)
	}
}

// nMigrations is the number of embedded migration files (every one must be applied exactly once).
func nMigrations(t *testing.T) int {
	t.Helper()
	files, err := fs.Glob(migrations.FS, "*.sql")
	if err != nil || len(files) == 0 {
		t.Fatalf("no embedded migrations: %v", err)
	}
	return len(files)
}
