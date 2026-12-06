// Command seat-cli holds Seat Service operator and development tools.
//
//	SEAT_DEV_SEED=1 seat-cli seed-show --show S [--seats 500] [--hot] [--version 1]
//
// Connection settings come from the environment (SEAT_DB_URL, REDIS_ADDR,
// REDIS_PASSWORD); nothing is ever printed.
package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"os"
	"time"

	"github.com/redis/go-redis/v9"

	"seatflow/services/seat/internal/db"
	"seatflow/services/seat/internal/layout"
	"seatflow/services/seat/internal/redisgate"
)

func main() {
	if err := run(os.Args[1:]); err != nil {
		fmt.Fprintln(os.Stderr, "seat-cli:", err)
		os.Exit(1)
	}
}

func run(args []string) error {
	if len(args) == 0 || args[0] != "seed-show" {
		return errors.New("usage: seat-cli seed-show --show S [--seats 500] [--hot] [--version 1]")
	}
	return seedShow(args[1:])
}

func seedShow(args []string) error {
	if os.Getenv("SEAT_DEV_SEED") != "1" {
		return errors.New("seed-show is a development tool: refused unless SEAT_DEV_SEED=1")
	}
	fs := flag.NewFlagSet("seed-show", flag.ContinueOnError)
	show := fs.String("show", "", "show id (required)")
	seats := fs.Int("seats", 500, "number of seats (rows of 20: A1..A20, B1..)")
	hot := fs.Bool("hot", false, "mark the show hot (admission token required)")
	version := fs.Int64("version", 1, "show version")
	if err := fs.Parse(args); err != nil {
		return err
	}
	if *show == "" {
		return errors.New("--show is required")
	}
	if *seats <= 0 || *seats > 5000 {
		return errors.New("--seats must be between 1 and 5000")
	}
	dbURL := os.Getenv("SEAT_DB_URL")
	if dbURL == "" {
		return errors.New("SEAT_DB_URL is required")
	}
	addr := os.Getenv("REDIS_ADDR")
	if addr == "" {
		addr = "127.0.0.1:6379"
	}

	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	pool, err := db.Open(ctx, dbURL)
	if err != nil {
		return err
	}
	defer pool.Close()
	rdb := redis.NewClient(&redis.Options{Addr: addr, Password: os.Getenv("REDIS_PASSWORD"), DialTimeout: 3 * time.Second})
	defer rdb.Close()

	store := layout.New(pool)
	snap := layout.ShowSnapshot{ShowID: *show, ShowVersion: *version, Status: layout.StatusOpen, Hot: *hot,
		LayoutVersion: 1, SeatIDs: layout.GenerateSeatIDs(*seats, 20)}
	tx, err := pool.Begin(ctx)
	if err != nil {
		return err
	}
	defer func() { _ = tx.Rollback(context.WithoutCancel(ctx)) }()
	if err := store.Upsert(ctx, tx, snap); err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	if err := store.Reload(ctx, redisgate.New(rdb), *show); err != nil {
		return err
	}
	fmt.Printf("seeded show %s: %d seats, hot=%v, version=%d\n", *show, *seats, *hot, *version)
	return nil
}
