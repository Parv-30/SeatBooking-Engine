package db

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io/fs"
	"sort"
	"strings"

	"github.com/jackc/pgx/v5"

	"seatflow/libs/platform/logx"
	"seatflow/services/audit/migrations"
)

// migrateAdvisoryLockKey is the session-level advisory lock that serialises
// concurrent migrators. It differs from Seat's key in the same database.
const migrateAdvisoryLockKey int64 = 0x5EA7F100002

// ErrChecksumMismatch means an already-applied migration file was edited.
var ErrChecksumMismatch = errors.New("applied migration was modified")

// Migrate applies the embedded migrations as the owner role.
func Migrate(ctx context.Context, ownerURL string) error {
	return MigrateFS(ctx, ownerURL, migrations.FS)
}

// MigrateFS applies *.sql files from fsys in lexical order, each in one
// transaction, skipping applied versions and refusing if an applied file's
// sha256 checksum changed. Migrations are forward-only.
func MigrateFS(ctx context.Context, ownerURL string, fsys fs.FS) error {
	conn, err := pgx.Connect(ctx, ownerURL)
	if err != nil {
		return fmt.Errorf("migrate connect: %w", err)
	}
	defer conn.Close(ctx)

	if _, err := conn.Exec(ctx, `SELECT pg_advisory_lock($1)`, migrateAdvisoryLockKey); err != nil {
		return fmt.Errorf("migrate lock: %w", err)
	}
	defer func() {
		// Closing the connection also releases a session lock; a failed unlock is
		// worth knowing about but is not a migration failure.
		if _, err := conn.Exec(context.WithoutCancel(ctx), `SELECT pg_advisory_unlock($1)`, migrateAdvisoryLockKey); err != nil {
			logx.FromContext(ctx).Warn("migrate: advisory unlock failed (released when the connection closes)", "error", err.Error())
		}
	}()

	// Unqualified names resolve through the owner role's search_path (= audit).
	if _, err := conn.Exec(ctx, `CREATE TABLE IF NOT EXISTS schema_migrations (
		version    text PRIMARY KEY,
		checksum   text NOT NULL,
		applied_at timestamptz NOT NULL DEFAULT now())`); err != nil {
		return fmt.Errorf("migrate bootstrap: %w", err)
	}

	applied := map[string]string{}
	rows, err := conn.Query(ctx, `SELECT version, checksum FROM schema_migrations`)
	if err != nil {
		return fmt.Errorf("migrate read state: %w", err)
	}
	for rows.Next() {
		var v, c string
		if err := rows.Scan(&v, &c); err != nil {
			rows.Close()
			return err
		}
		applied[v] = c
	}
	rows.Close()
	if err := rows.Err(); err != nil {
		return err
	}

	files, err := fs.Glob(fsys, "*.sql")
	if err != nil {
		return err
	}
	sort.Strings(files)
	for _, f := range files {
		body, err := fs.ReadFile(fsys, f)
		if err != nil {
			return err
		}
		sum := sha256.Sum256(body)
		checksum := hex.EncodeToString(sum[:])
		version := strings.TrimSuffix(f, ".sql")
		if prev, ok := applied[version]; ok {
			if prev != checksum {
				return fmt.Errorf("%w: %s (applied checksum %s, file checksum %s)", ErrChecksumMismatch, f, prev, checksum)
			}
			continue
		}
		if err := applyOne(ctx, conn, version, checksum, string(body)); err != nil {
			return fmt.Errorf("migration %s: %w", f, err)
		}
	}
	// The migration history is not audit data, but the app role must not be able to fake it.
	if _, err := conn.Exec(ctx, `DO $$ BEGIN
	  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'audit_app') THEN
	    REVOKE INSERT ON schema_migrations FROM audit_app;
	  END IF; END $$`); err != nil {
		return fmt.Errorf("migrate grants: %w", err)
	}
	return nil
}

func applyOne(ctx context.Context, conn *pgx.Conn, version, checksum, sql string) error {
	tx, err := conn.Begin(ctx)
	if err != nil {
		return err
	}
	defer func() { _ = tx.Rollback(context.WithoutCancel(ctx)) }()
	if _, err := tx.Exec(ctx, sql); err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, `INSERT INTO schema_migrations (version, checksum) VALUES ($1, $2)`, version, checksum); err != nil {
		return err
	}
	return tx.Commit(ctx)
}
