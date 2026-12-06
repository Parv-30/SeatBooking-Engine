package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"sort"
	"strings"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/redis/go-redis/v9"
)

// ExpectedChecks are the check names loadtest/invariants.sql must return, one row each.
var ExpectedChecks = []string{
	"dup_show_seat", "rowcount_vs_distinct", "ownership_history",
	"confirmed_finite_deadline", "history_without_outbox", "ownership_version_unique",
}

// CheckResult is one invariants.sql row.
type CheckResult struct {
	Name       string
	Violations int64
}

// RunInvariants executes the invariants file inside a READ ONLY transaction and
// requires exactly the expected check rows (a truncated or edited file must not
// silently pass).
func RunInvariants(ctx context.Context, pool *pgxpool.Pool, sql string) ([]CheckResult, error) {
	tx, err := pool.BeginTx(ctx, pgx.TxOptions{AccessMode: pgx.ReadOnly})
	if err != nil {
		return nil, fmt.Errorf("begin read-only transaction: %w", err)
	}
	defer func() { _ = tx.Rollback(context.WithoutCancel(ctx)) }()
	rows, err := tx.Query(ctx, sql)
	if err != nil {
		return nil, fmt.Errorf("invariants.sql: %w", err)
	}
	defer rows.Close()
	var out []CheckResult
	for rows.Next() {
		var r CheckResult
		if err := rows.Scan(&r.Name, &r.Violations); err != nil {
			return nil, fmt.Errorf("invariants.sql: scan: %w", err)
		}
		out = append(out, r)
	}
	if err := rows.Err(); err != nil {
		return nil, fmt.Errorf("invariants.sql: %w", err)
	}
	sort.Slice(out, func(i, j int) bool { return out[i].Name < out[j].Name })
	want := append([]string(nil), ExpectedChecks...)
	sort.Strings(want)
	var got []string
	for _, r := range out {
		got = append(got, r.Name)
	}
	if strings.Join(got, ",") != strings.Join(want, ",") {
		return nil, fmt.Errorf("invariants.sql returned checks %v, want exactly %v", got, want)
	}
	// report in the documented order
	idx := map[string]int{}
	for i, n := range ExpectedChecks {
		idx[n] = i
	}
	sort.Slice(out, func(i, j int) bool { return idx[out[i].Name] < idx[out[j].Name] })
	return out, nil
}

// LoadPG reads current seat ownership (all shows, or only the given ones).
func LoadPG(ctx context.Context, pool *pgxpool.Pool, shows []string) ([]PGSeat, error) {
	q := `SELECT sb.show_id, sb.seat_id, sb.booking_id, sb.status, COALESCE(r.hold_id, ''), sb.reserved_until > now()
	        FROM seat_booking sb LEFT JOIN reservation r ON r.booking_id = sb.booking_id`
	args := []any{}
	if len(shows) > 0 {
		q += ` WHERE sb.show_id = ANY($1)`
		args = append(args, shows)
	}
	rows, err := pool.Query(ctx, q, args...)
	if err != nil {
		return nil, fmt.Errorf("read seat_booking: %w", err)
	}
	defer rows.Close()
	var out []PGSeat
	for rows.Next() {
		var p PGSeat
		if err := rows.Scan(&p.ShowID, &p.SeatID, &p.BookingID, &p.Status, &p.HoldID, &p.Live); err != nil {
			return nil, fmt.Errorf("read seat_booking: %w", err)
		}
		out = append(out, p)
	}
	return out, rows.Err()
}

// LoadRedis scans the `hold:{show}:seat` keys (all shows, or only the given ones).
func LoadRedis(ctx context.Context, rdb *redis.Client, shows []string) ([]RedisSeat, error) {
	patterns := []string{"hold:{*}:*"}
	if len(shows) > 0 {
		patterns = patterns[:0]
		for _, s := range shows {
			patterns = append(patterns, "hold:{"+s+"}:*")
		}
	}
	var keys []string
	for _, pat := range patterns {
		it := rdb.Scan(ctx, 0, pat, 1000).Iterator()
		for it.Next(ctx) {
			keys = append(keys, it.Val())
		}
		if err := it.Err(); err != nil {
			return nil, fmt.Errorf("scan redis: %w", err)
		}
	}
	if len(keys) == 0 {
		return nil, nil
	}
	pipe := rdb.Pipeline()
	gets := make([]*redis.StringCmd, len(keys))
	for i, k := range keys {
		gets[i] = pipe.Get(ctx, k)
	}
	if _, err := pipe.Exec(ctx); err != nil && !errors.Is(err, redis.Nil) {
		return nil, fmt.Errorf("read redis seat keys: %w", err)
	}
	var out []RedisSeat
	for i, k := range keys {
		show, seat, ok := parseSeatKey(k)
		if !ok {
			continue
		}
		raw, err := gets[i].Result()
		if errors.Is(err, redis.Nil) {
			continue // expired between SCAN and GET
		}
		if err != nil {
			return nil, fmt.Errorf("read %s: %w", k, err)
		}
		var v struct {
			H string `json:"h"`
		}
		if json.Unmarshal([]byte(raw), &v) != nil || v.H == "" {
			v.H = "<unparseable>"
		}
		out = append(out, RedisSeat{ShowID: show, SeatID: seat, Holder: v.H})
	}
	// hold state, only for plain holds (markers have no record)
	pipe = rdb.Pipeline()
	states := make(map[int]*redis.StringCmd)
	for i, s := range out {
		if !strings.HasPrefix(s.Holder, markerPrefix) && s.Holder != "<unparseable>" {
			states[i] = pipe.HGet(ctx, "holdrec:{"+s.ShowID+"}:"+s.Holder, "state")
		}
	}
	if len(states) > 0 {
		if _, err := pipe.Exec(ctx); err != nil && !errors.Is(err, redis.Nil) {
			return nil, fmt.Errorf("read redis hold records: %w", err)
		}
		for i, c := range states {
			if st, err := c.Result(); err == nil {
				out[i].HoldState = st
			}
		}
	}
	return out, nil
}

// parseSeatKey splits `hold:{show}:seat`.
func parseSeatKey(k string) (show, seat string, ok bool) {
	rest, found := strings.CutPrefix(k, "hold:{")
	if !found {
		return "", "", false
	}
	show, seat, found = strings.Cut(rest, "}:")
	return show, seat, found && show != "" && seat != ""
}

// Report is the outcome of one reconciliation.
type Report struct {
	Checks        []CheckResult
	Discrepancies []Discrepancy
	PGSeats       int
	PGByStatus    map[string]int
	RedisKeys     int
}

// Total is the number of violations plus discrepancies; zero means clean.
func (r Report) Total() int64 {
	var n int64
	for _, c := range r.Checks {
		n += c.Violations
	}
	return n + int64(len(r.Discrepancies))
}

// Run executes the invariants and the Redis comparison. It never writes anywhere.
func Run(ctx context.Context, pool *pgxpool.Pool, rdb *redis.Client, invariantsSQL string, shows []string) (Report, error) {
	var rep Report
	var err error
	if rep.Checks, err = RunInvariants(ctx, pool, invariantsSQL); err != nil {
		return rep, err
	}
	pg, err := LoadPG(ctx, pool, shows)
	if err != nil {
		return rep, err
	}
	rd, err := LoadRedis(ctx, rdb, shows)
	if err != nil {
		return rep, err
	}
	rep.PGSeats, rep.RedisKeys = len(pg), len(rd)
	rep.PGByStatus = map[string]int{}
	for _, p := range pg {
		rep.PGByStatus[p.Status]++
	}
	rep.Discrepancies = Compare(pg, rd)
	return rep, nil
}
