// Command reconcile checks seat ownership after a load test (or any time), and
// with -money the money and booking invariants.
//
//	reconcile [-show S[,S...]] [-sql loadtest/invariants.sql]
//	reconcile -money
//
// It runs loadtest/invariants.sql against Postgres (read-only transaction) and
// compares every Redis `hold:{show}:*` key with seat_booking (Postgres wins:
// mismatches are reported, never repaired). Exit status: 0 clean, 1 discrepancies
// found, 2 could not run. Settings come from SEAT_DB_URL, REDIS_ADDR and
// REDIS_PASSWORD, falling back to deploy/compose/.env (gitignored) against the
// local Compose stack. Secrets are never printed.
//
// -money checks K1 to K10 of RFC 0002 section 13 (money.go). It reads the seat,
// booking and payment schemas with the SELECT-only role (RECONCILE_DB_URL, or
// reconcile_ro with RECONCILE_DB_PASSWORD) and the provider only through its
// report API (PROVIDER_API_URL, PROVIDER_API_KEY). Same exit status; an answer
// that is partial or in doubt is 2, never 0.
package main

import (
	"context"
	"flag"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/redis/go-redis/v9"
)

func main() { os.Exit(run(os.Args[1:], os.Stdout, os.Stderr)) }

const maxDetails = 50

func run(args []string, stdout, stderr io.Writer) int {
	fs := flag.NewFlagSet("reconcile", flag.ContinueOnError)
	fs.SetOutput(stderr)
	showFlag := fs.String("show", "", "comma-separated show ids to compare in Redis/seat_booking (default: all); invariants are always global")
	sqlPath := fs.String("sql", "", "path to invariants.sql (default: loadtest/invariants.sql found upwards from the working directory)")
	money := fs.Bool("money", false, "check the money and booking invariants K1-K10 instead of seat ownership")
	if err := fs.Parse(args); err != nil {
		return 2
	}
	fail := func(format string, a ...any) int {
		fmt.Fprintf(stderr, "reconcile: "+format+"\n", a...)
		return 2
	}
	if fs.NArg() > 0 {
		return fail("unexpected argument %q", fs.Arg(0))
	}
	if *money {
		if *showFlag != "" || *sqlPath != "" {
			return fail("-money takes neither -show nor -sql: it always reads everything")
		}
		cfg, err := moneySettings()
		if err != nil {
			return fail("%v", err)
		}
		return runMoney(cfg, stdout, stderr)
	}

	path := *sqlPath
	if path == "" {
		p, err := findUp("loadtest/invariants.sql")
		if err != nil {
			return fail("%v (use -sql)", err)
		}
		path = p
	}
	sqlBytes, err := os.ReadFile(path)
	if err != nil {
		return fail("read %s: %v", path, err)
	}

	env := loadDotEnv()
	dbURL := os.Getenv("SEAT_DB_URL")
	if dbURL == "" {
		pw := first(os.Getenv("SEAT_APP_PASSWORD"), env["SEAT_APP_PASSWORD"])
		if pw == "" {
			return fail("no database settings: set SEAT_DB_URL or deploy/compose/.env")
		}
		dbURL = pgURL(env, "seat_app", pw, nil)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Minute)
	defer cancel()
	pool, err := pgxpool.New(ctx, dbURL)
	if err != nil {
		return fail("postgres: %v", err)
	}
	defer pool.Close()
	rdb := redis.NewClient(&redis.Options{
		Addr:        first(os.Getenv("REDIS_ADDR"), "127.0.0.1:6379"),
		Password:    first(os.Getenv("REDIS_PASSWORD"), env["REDIS_PASSWORD"]),
		DialTimeout: 3 * time.Second,
	})
	defer rdb.Close()

	var shows []string
	for _, s := range strings.Split(*showFlag, ",") {
		if s = strings.TrimSpace(s); s != "" {
			shows = append(shows, s)
		}
	}
	rep, err := Run(ctx, pool, rdb, string(sqlBytes), shows)
	if err != nil {
		return fail("%v", err)
	}
	printReport(stdout, rep, shows)
	if rep.Total() > 0 {
		return 1
	}
	return 0
}

func printReport(w io.Writer, rep Report, shows []string) {
	fmt.Fprintln(w, "reconcile: postgres invariants (loadtest/invariants.sql)")
	for _, c := range rep.Checks {
		status := "ok  "
		if c.Violations > 0 {
			status = "FAIL"
		}
		fmt.Fprintf(w, "  %s %-28s %d\n", status, c.Name, c.Violations)
	}
	scope := "all shows"
	if len(shows) > 0 {
		scope = "shows " + strings.Join(shows, ",")
	}
	fmt.Fprintf(w, "reconcile: redis vs postgres (%s; postgres wins, nothing is repaired)\n", scope)
	var statuses []string
	for s, n := range rep.PGByStatus {
		statuses = append(statuses, fmt.Sprintf("%s=%d", s, n))
	}
	sort.Strings(statuses)
	fmt.Fprintf(w, "  seat_booking rows: %d (%s); redis seat keys: %d\n", rep.PGSeats, strings.Join(statuses, " "), rep.RedisKeys)
	counts := map[string]int{}
	for _, d := range rep.Discrepancies {
		counts[d.Kind]++
	}
	for _, kind := range []string{KindNamesOtherBooking, KindMissingOwner, KindOrphanMarker, KindOrphanReserved} {
		status := "ok  "
		if counts[kind] > 0 {
			status = "FAIL"
		}
		fmt.Fprintf(w, "  %s %-28s %d\n", status, kind, counts[kind])
	}
	for i, d := range rep.Discrepancies {
		if i == maxDetails {
			fmt.Fprintf(w, "  ... %d more\n", len(rep.Discrepancies)-maxDetails)
			break
		}
		fmt.Fprintf(w, "  - %s\n", d)
	}
	if n := rep.Total(); n > 0 {
		fmt.Fprintf(w, "RECONCILE FAILED: %d discrepancies\n", n)
	} else {
		fmt.Fprintln(w, "RECONCILE OK: 0 discrepancies")
	}
}

// findUp locates rel by walking from the working directory to the filesystem root.
func findUp(rel string) (string, error) {
	dir, err := os.Getwd()
	if err != nil {
		return "", err
	}
	for {
		p := filepath.Join(dir, filepath.FromSlash(rel))
		if _, err := os.Stat(p); err == nil {
			return p, nil
		}
		parent := filepath.Dir(dir)
		if parent == dir {
			return "", fmt.Errorf("%s not found above the working directory", rel)
		}
		dir = parent
	}
}
