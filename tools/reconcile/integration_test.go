//go:build integration

package main

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"fmt"
	"os"
	"path/filepath"
	"reflect"
	"sort"
	"strings"
	"testing"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/redis/go-redis/v9"
)

// scratch creates a throw-away Postgres schema holding the real seat migrations
// (applied from services/seat/migrations), so the tests may insert deliberately
// inconsistent rows without touching the live seat schema. Needs the Compose
// admin role (POSTGRES_USER / POSTGRES_PASSWORD) to create the schema.
func scratch(t *testing.T) *pgxpool.Pool {
	t.Helper()
	env := loadDotEnv()
	user := first(os.Getenv("POSTGRES_USER"), env["POSTGRES_USER"], "seatflow_admin")
	pw := first(os.Getenv("POSTGRES_PASSWORD"), env["POSTGRES_PASSWORD"])
	if pw == "" {
		t.Fatal("no POSTGRES_PASSWORD (set it or deploy/compose/.env)")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	b := make([]byte, 5)
	_, _ = rand.Read(b)
	schema := "reconcile_t_" + hex.EncodeToString(b)
	url := pgURL(env, user, pw, map[string]string{"search_path": schema})
	admin, err := pgx.Connect(ctx, pgURL(env, user, pw, nil))
	if err != nil {
		t.Fatalf("admin connect: %v", err)
	}
	defer admin.Close(ctx)
	if _, err := admin.Exec(ctx, "CREATE SCHEMA "+schema); err != nil {
		t.Fatalf("create schema: %v", err)
	}
	t.Cleanup(func() {
		c, cancel := context.WithTimeout(context.Background(), 15*time.Second)
		defer cancel()
		if conn, err := pgx.Connect(c, pgURL(env, user, pw, nil)); err == nil {
			_, _ = conn.Exec(c, "DROP SCHEMA "+schema+" CASCADE")
			conn.Close(c)
		}
	})
	pool, err := pgxpool.New(ctx, url)
	if err != nil {
		t.Fatalf("pool: %v", err)
	}
	t.Cleanup(pool.Close)
	files, _ := filepath.Glob("../../services/seat/migrations/*.sql")
	sort.Strings(files)
	if len(files) == 0 {
		t.Fatal("no seat migrations found")
	}
	for _, f := range files {
		sql, err := os.ReadFile(f)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := pool.Exec(ctx, string(sql)); err != nil {
			t.Fatalf("apply %s: %v", f, err)
		}
	}
	return pool
}

func redisClient(t *testing.T) *redis.Client {
	t.Helper()
	env := loadDotEnv()
	rdb := redis.NewClient(&redis.Options{Addr: first(os.Getenv("REDIS_ADDR"), "127.0.0.1:6379"),
		Password: first(os.Getenv("REDIS_PASSWORD"), env["REDIS_PASSWORD"]), DialTimeout: 3 * time.Second})
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	if err := rdb.Ping(ctx).Err(); err != nil {
		t.Fatalf("redis ping: %v", err)
	}
	t.Cleanup(func() { rdb.Close() })
	return rdb
}

func invariantsSQL(t *testing.T) string {
	t.Helper()
	b, err := os.ReadFile("../../loadtest/invariants.sql")
	if err != nil {
		t.Fatal(err)
	}
	return string(b)
}

func mustExec(t *testing.T, pool *pgxpool.Pool, sql string, args ...any) {
	t.Helper()
	if _, err := pool.Exec(context.Background(), sql, args...); err != nil {
		t.Fatalf("%s: %v", sql, err)
	}
}

var ver int64

// seatRow inserts a consistent seat_booking row with its RESERVED history and SeatsReserved event.
func seatRow(t *testing.T, pool *pgxpool.Pool, show, seat, booking, status string) int64 {
	t.Helper()
	ver++
	until := "now() + interval '10 minutes'"
	if status == "CONFIRMED" {
		until = "'infinity'"
	}
	mustExec(t, pool, fmt.Sprintf(`INSERT INTO seat_booking (show_id, seat_id, booking_id, ownership_version, status, reserved_until)
		VALUES ($1,$2,$3,$4,$5,%s)`, until), show, seat, booking, ver, status)
	history(t, pool, show, seat, booking, ver, "RESERVED")
	event(t, pool, show, booking, "SeatsReserved")
	if status == "CONFIRMED" {
		history(t, pool, show, seat, booking, ver, "CONFIRMED")
		event(t, pool, show, booking, "SeatsConfirmed")
	}
	return ver
}

func history(t *testing.T, pool *pgxpool.Pool, show, seat, booking string, v int64, transition string) {
	t.Helper()
	mustExec(t, pool, `INSERT INTO seat_hold_history (show_id, seat_id, booking_id, ownership_version, transition) VALUES ($1,$2,$3,$4,$5)`,
		show, seat, booking, v, transition)
}

var evSeq int

func event(t *testing.T, pool *pgxpool.Pool, show, booking, typ string) {
	t.Helper()
	evSeq++
	mustExec(t, pool, `INSERT INTO outbox (event_id, topic, key, aggregate_id, aggregate_seq, body)
		VALUES (gen_random_uuid(), 'seat.events', $1, $1, $2, jsonb_build_object('type', $3::text, 'payload', jsonb_build_object('bookingId', $4::text)))`,
		show, evSeq, typ, booking)
}

func violations(t *testing.T, pool *pgxpool.Pool) map[string]int64 {
	t.Helper()
	res, err := RunInvariants(context.Background(), pool, invariantsSQL(t))
	if err != nil {
		t.Fatal(err)
	}
	out := map[string]int64{}
	for _, r := range res {
		out[r.Name] = r.Violations
	}
	return out
}

func TestInvariants(t *testing.T) {
	cases := []struct {
		name  string
		setup func(t *testing.T, p *pgxpool.Pool)
		want  map[string]int64 // checks expected non-zero; all others must be 0
	}{
		{"empty database is clean", func(t *testing.T, p *pgxpool.Pool) {}, nil},
		{"consistent pending and confirmed rows are clean", func(t *testing.T, p *pgxpool.Pool) {
			seatRow(t, p, "s1", "A1", "b1", "PENDING_PAYMENT")
			seatRow(t, p, "s1", "A2", "b2", "CONFIRMED")
			// a released then re-reserved seat: old history is RELEASED, new row has its own version
			v := seatRow(t, p, "s1", "A3", "b3", "PENDING_PAYMENT")
			_ = v
			history(t, p, "s1", "A4", "b0", 9999, "RESERVED")
			history(t, p, "s1", "A4", "b0", 9999, "RELEASED")
			event(t, p, "s1", "b0", "SeatsReserved")
			event(t, p, "s1", "b0", "SeatsReleased")
		}, nil},
		{"duplicate (show, seat) once the primary key is gone", func(t *testing.T, p *pgxpool.Pool) {
			mustExec(t, p, `ALTER TABLE seat_booking DROP CONSTRAINT seat_booking_pkey`)
			seatRow(t, p, "s1", "A1", "b1", "PENDING_PAYMENT")
			seatRow(t, p, "s1", "A1", "b2", "PENDING_PAYMENT")
		}, map[string]int64{"dup_show_seat": 1, "rowcount_vs_distinct": 1}},
		{"seat row without RESERVED history", func(t *testing.T, p *pgxpool.Pool) {
			mustExec(t, p, `INSERT INTO seat_booking VALUES ('s1','A1','b1',5000,'PENDING_PAYMENT', now() + interval '1 minute')`)
		}, map[string]int64{"ownership_history": 1}},
		{"seat row whose ownership was already RELEASED", func(t *testing.T, p *pgxpool.Pool) {
			v := seatRow(t, p, "s1", "A1", "b1", "PENDING_PAYMENT")
			history(t, p, "s1", "A1", "b1", v, "RELEASED")
			event(t, p, "s1", "b1", "SeatsReleased")
		}, map[string]int64{"ownership_history": 1}},
		{"seat row whose ownership already EXPIRED", func(t *testing.T, p *pgxpool.Pool) {
			v := seatRow(t, p, "s1", "A1", "b1", "PENDING_PAYMENT")
			history(t, p, "s1", "A1", "b1", v, "EXPIRED")
			event(t, p, "s1", "b1", "SeatsExpired")
		}, map[string]int64{"ownership_history": 1}},
		{"CONFIRMED row with a finite deadline", func(t *testing.T, p *pgxpool.Pool) {
			seatRow(t, p, "s1", "A1", "b1", "CONFIRMED")
			mustExec(t, p, `UPDATE seat_booking SET reserved_until = now() - interval '1 hour'`)
		}, map[string]int64{"confirmed_finite_deadline": 1}},
		{"history entry without its outbox event", func(t *testing.T, p *pgxpool.Pool) {
			seatRow(t, p, "s1", "A1", "b1", "PENDING_PAYMENT")
			mustExec(t, p, `DELETE FROM outbox`)
		}, map[string]int64{"history_without_outbox": 1}},
		{"outbox event of the wrong type does not count", func(t *testing.T, p *pgxpool.Pool) {
			seatRow(t, p, "s1", "A1", "b1", "PENDING_PAYMENT")
			mustExec(t, p, `UPDATE outbox SET body = jsonb_set(body, '{type}', '"SeatsExpired"')`)
		}, map[string]int64{"history_without_outbox": 1}},
		{"two seats sharing an ownership_version", func(t *testing.T, p *pgxpool.Pool) {
			seatRow(t, p, "s1", "A1", "b1", "PENDING_PAYMENT")
			seatRow(t, p, "s1", "A2", "b2", "PENDING_PAYMENT")
			mustExec(t, p, `UPDATE seat_booking SET ownership_version = (SELECT min(ownership_version) FROM seat_booking)`)
			mustExec(t, p, `UPDATE seat_hold_history SET ownership_version = (SELECT min(ownership_version) FROM seat_booking)`)
		}, map[string]int64{"ownership_version_unique": 1}},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			p := scratch(t)
			tc.setup(t, p)
			got := violations(t, p)
			if len(got) != len(ExpectedChecks) {
				t.Fatalf("got %d checks, want %d: %v", len(got), len(ExpectedChecks), got)
			}
			for name, n := range got {
				if n != tc.want[name] {
					t.Errorf("check %s: got %d violations, want %d (all: %v)", name, n, tc.want[name], got)
				}
			}
		})
	}
}

func TestInvariantsRunReadOnly(t *testing.T) {
	p := scratch(t)
	if _, err := RunInvariants(context.Background(), p, `DELETE FROM seat_booking RETURNING 'x'::text, 1::bigint`); err == nil {
		t.Fatal("a writing statement must be refused inside the read-only transaction")
	}
}

func TestInvariantsRejectsTruncatedFile(t *testing.T) {
	p := scratch(t)
	_, err := RunInvariants(context.Background(), p, `SELECT 'dup_show_seat'::text, 0::bigint`)
	if err == nil || !strings.Contains(err.Error(), "want exactly") {
		t.Fatalf("expected a checks mismatch error, got %v", err)
	}
}

func TestRedisComparison(t *testing.T) {
	pool := scratch(t)
	rdb := redisClient(t)
	ctx := context.Background()
	b := make([]byte, 4)
	_, _ = rand.Read(b)
	show := "rt-" + hex.EncodeToString(b)
	t.Cleanup(func() {
		keys, _ := rdb.Keys(context.Background(), "*{"+show+"}*").Result()
		if len(keys) > 0 {
			rdb.Del(context.Background(), keys...)
		}
	})
	setSeat := func(seat, holder string) {
		rdb.Set(ctx, "hold:{"+show+"}:"+seat, fmt.Sprintf(`{"h":%q,"u":""}`, holder), time.Minute)
	}

	// consistent: marker for confirmed A1, reservation hold for pending A2
	seatRow(t, pool, show, "A1", "b1", "CONFIRMED")
	seatRow(t, pool, show, "A2", "b2", "PENDING_PAYMENT")
	mustExec(t, pool, `INSERT INTO reservation (booking_id, show_id, hold_id, user_id, show_version, seat_ids) VALUES ('b2',$1,'hold-2','u2',1,'{A2}')`, show)
	setSeat("A1", "booking:b1")
	setSeat("A2", "hold-2")
	rep, err := Run(ctx, pool, rdb, invariantsSQL(t), []string{show})
	if err != nil {
		t.Fatal(err)
	}
	if rep.Total() != 0 || rep.PGSeats != 2 || rep.RedisKeys != 2 {
		t.Fatalf("consistent state must be clean: %+v", rep)
	}

	// now break it four ways
	seatRow(t, pool, show, "A3", "b3", "CONFIRMED") // redis names another booking
	setSeat("A3", "booking:intruder")
	seatRow(t, pool, show, "A4", "b4", "CONFIRMED") // redis shows it free
	setSeat("B1", "booking:gone")                   // orphan marker
	setSeat("B2", "hold-9")                         // orphan RESERVED hold
	rdb.HSet(ctx, "holdrec:{"+show+"}:hold-9", "state", "RESERVED")
	setSeat("B3", "hold-8") // an ordinary HELD hold is not a discrepancy
	rdb.HSet(ctx, "holdrec:{"+show+"}:hold-8", "state", "HELD")

	rep, err = Run(ctx, pool, rdb, invariantsSQL(t), []string{show})
	if err != nil {
		t.Fatal(err)
	}
	var kinds []string
	for _, d := range rep.Discrepancies {
		kinds = append(kinds, d.Kind)
	}
	want := []string{KindMissingOwner, KindNamesOtherBooking, KindOrphanMarker, KindOrphanReserved}
	if !reflect.DeepEqual(kinds, want) {
		t.Fatalf("kinds %v, want %v", kinds, want)
	}
	if rep.Total() != 4 {
		t.Fatalf("total %d, want 4", rep.Total())
	}
	// nothing was repaired
	if rdb.Exists(ctx, "hold:{"+show+"}:B1").Val() != 1 {
		t.Fatal("reconcile must not modify Redis")
	}
}
