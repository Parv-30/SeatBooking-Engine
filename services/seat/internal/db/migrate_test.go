//go:build integration

package db_test

import (
	"context"
	"errors"
	"io/fs"
	"testing"
	"testing/fstest"
	"time"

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
