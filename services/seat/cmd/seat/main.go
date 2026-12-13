// Command seat is the Seat Service: Redis holds fenced by a Postgres-backed
// generation. It fails closed for holds whenever Redis or the generation
// cannot be verified (project-rules.md invariant 5).
package main

import (
	"context"
	"crypto/ed25519"
	"encoding/base64"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"os"
	"os/signal"
	"sync"
	"syscall"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/redis/go-redis/v9"
	"github.com/twmb/franz-go/pkg/kgo"

	"seatflow/libs/platform/authn"
	"seatflow/libs/platform/healthcheck"
	"seatflow/libs/platform/logx"
	"seatflow/libs/platform/tracing"
	"seatflow/services/seat/internal/api"
	"seatflow/services/seat/internal/config"
	"seatflow/services/seat/internal/db"
	"seatflow/services/seat/internal/feed"
	"seatflow/services/seat/internal/generation"
	"seatflow/services/seat/internal/hold"
	"seatflow/services/seat/internal/inbox"
	"seatflow/services/seat/internal/layout"
	"seatflow/services/seat/internal/metrics"
	"seatflow/services/seat/internal/outbox"
	"seatflow/services/seat/internal/redisgate"
	"seatflow/services/seat/internal/reserve"
)

func main() {
	if healthcheck.Requested(os.Args[1:]) { // container healthcheck: distroless has no curl
		addr := os.Getenv("LISTEN_ADDR")
		if addr == "" {
			addr = ":8080"
		}
		if err := healthcheck.Probe(context.Background(), addr); err != nil {
			fmt.Fprintln(os.Stderr, err)
			os.Exit(1)
		}
		return
	}
	log := logx.New("seat")
	cfg, err := config.Load()
	if err == nil {
		err = serve(log, cfg)
	}
	if err != nil {
		log.Error("seat service failed", "error", err.Error())
		os.Exit(1)
	}
}

// redisOptions builds the go-redis options; see the comment at its use in serve.
func redisOptions(cfg config.Config) *redis.Options {
	return &redis.Options{Addr: cfg.RedisAddr, Password: cfg.RedisPassword,
		DialTimeout: 3 * time.Second, ReadTimeout: 2 * time.Second, WriteTimeout: 2 * time.Second,
		ContextTimeoutEnabled: true, MaxRetries: 1, PoolSize: cfg.RedisPoolSize, PoolTimeout: time.Second}
}

func serve(log *slog.Logger, cfg config.Config) error {
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGTERM, os.Interrupt)
	defer stop()
	// fatal makes a background worker's failure stop the whole service.
	var fatalOnce sync.Once
	var fatalErr error
	fatal := func(err error) {
		fatalOnce.Do(func() { fatalErr = err; stop() })
	}

	tracingShutdown, err := tracing.Init(ctx, "seat")
	if err != nil {
		return err
	}
	// Registered first, so it runs last: the spans of the workers are flushed after they stopped.
	defer func() {
		fctx, fcancel := context.WithTimeout(context.Background(), 3*time.Second)
		defer fcancel()
		_ = tracingShutdown(fctx)
	}()

	if cfg.RunMigrations {
		if cfg.MigrateDBURL == "" {
			return errors.New("SEAT_RUN_MIGRATIONS=1 requires SEAT_MIGRATE_DB_URL")
		}
		mctx, cancel := context.WithTimeout(ctx, 60*time.Second)
		err := db.Migrate(mctx, cfg.MigrateDBURL)
		cancel()
		if err != nil {
			return fmt.Errorf("migrate: %w", err)
		}
	}
	pubRaw, err := base64.StdEncoding.DecodeString(cfg.AdmissionPublicKeyB64)
	if err != nil || len(pubRaw) != ed25519.PublicKeySize {
		return errors.New("ADMISSION_PUBLIC_KEY_B64 must be a base64 Ed25519 public key (32 bytes)")
	}

	octx, cancel := context.WithTimeout(ctx, 15*time.Second)
	pool, err := db.OpenSized(octx, cfg.DBURL, int32(cfg.DBMaxConns))
	if err != nil {
		cancel()
		return err
	}
	defer pool.Close()
	// A separate small pool for the hold path's show_state read, so hold latency
	// is never queued behind reserve/confirm/relay/sweeper work on the main pool.
	holdPool, err := db.OpenSized(octx, cfg.DBURL, int32(cfg.DBHoldMaxConns))
	cancel()
	if err != nil {
		return err
	}
	defer holdPool.Close()
	metrics.WatchPool("main", pool)
	metrics.WatchPool("hold", holdPool)
	// ContextTimeoutEnabled makes every per-call context deadline (OpTimeout etc.)
	// apply to the Redis round trip instead of being capped by the client-wide
	// read/write timeouts. One retry only: callers decide about retrying, and the
	// hold path must fail fast (invariant 5). PoolTimeout bounds the wait for a
	// pooled connection under overload.
	rdb := redis.NewClient(redisOptions(cfg))
	defer rdb.Close()

	verifier, err := authn.New(authn.Config{Issuer: cfg.KeycloakIssuer, JWKSURL: cfg.KeycloakJWKSURL, Audience: cfg.KeycloakAudience})
	if err != nil {
		return err
	}

	// Outbox relay producer.
	producer, err := kgo.NewClient(kgo.SeedBrokers(cfg.KafkaBrokers...), kgo.RequiredAcks(kgo.AllISRAcks()),
		kgo.RecordDeliveryTimeout(10*time.Second), kgo.ProduceRequestTimeout(5*time.Second))
	if err != nil {
		return fmt.Errorf("kafka producer: %w", err)
	}
	defer producer.Close()

	// Every background worker is waited for BEFORE the producer, Redis and the
	// pools close, on every return path: this defer is registered after theirs,
	// so it runs first (LIFO). ALL workers run on wctx, which is cancelled only
	// after srv.Shutdown has drained the in-flight requests: the generation
	// manager must keep the service ready (and the sweeper, relay, consumers and
	// writers keep working) while requests drain. ctx (the signal context) only
	// triggers the shutdown sequence.
	var wg sync.WaitGroup
	wctx, wstop := context.WithCancel(context.Background())
	defer func() { stop(); wstop(); wg.Wait() }()

	for name, p := range map[string]*pgxpool.Pool{"main": pool, "hold": holdPool} {
		wg.Add(1)
		go func() { defer wg.Done(); db.WatchPool(wctx, name, p, log, 30*time.Second) }()
	}

	gate := redisgate.New(rdb)

	// Live seat feed: display only, never read by a hold or reserve decision.
	// The publisher is fed best effort by the hold/reserve code paths; the hub
	// subscribes to Redis pub/sub and fans messages out to this replica's sockets.
	// Both are stopped by wctx so that requests drained by srv.Shutdown can
	// still enqueue (and be flushed).
	feedPub := feed.NewPublisher(rdb, feed.PublisherConfig{Log: log})
	wg.Add(1)
	go func() { defer wg.Done(); feedPub.Run(wctx) }()
	hub := feed.NewHub(rdb, feed.HubConfig{MaxSockets: cfg.FeedMaxSockets, MaxPerUser: cfg.FeedMaxSocketsPerUser, Log: log})
	wg.Add(1)
	go func() { defer wg.Done(); hub.Run(wctx) }()
	gen := generation.New(pool, rdb, log, generation.Config{})
	wg.Add(1)
	go func() { defer wg.Done(); gen.Run(wctx) }()

	recovery := reserve.NewRecovery(pool, gate, gen, log)
	recovery.HardCap = cfg.ReserveHardCap // payment-unknown reservations keep their Redis marker that long
	reserveSvc, err := reserve.NewService(reserve.Config{HardCap: cfg.ReserveHardCap, ReservingTTL: cfg.ReservingTTL}, reserve.Deps{
		Pool: pool, Gate: gate, Gen: gen, Outbox: outbox.New(), Rebuilder: recovery, Feed: feedPub, Log: log,
	})
	if err != nil {
		return err
	}

	// Expiry sweeper and post-confirm Redis repair; any number of replicas may run it.
	sweeper := reserve.NewSweeper(reserveSvc, reserve.SweeperConfig{Interval: cfg.SweepInterval})
	wg.Add(1)
	go func() { defer wg.Done(); sweeper.Run(wctx) }()

	// Outbox relay (any number of replicas) and the event consumers.
	relay := outbox.NewRelay(pool, producer, outbox.RelayConfig{}, log)
	wg.Add(1)
	go func() { defer wg.Done(); relay.Run(wctx) }()

	catalogC := inbox.NewCatalogConsumer(pool, layout.New(pool), gate, func(msg string, kv ...any) { log.Info(msg, kv...) }).WithFeed(feedPub)
	bookingC := inbox.NewBookingConsumer(pool, reserveSvc)
	for _, c := range []struct {
		group, topic string
		h            inbox.Handler
	}{
		{inbox.CatalogConsumerName, "catalog.events", catalogC.Handle},
		{inbox.BookingConsumerName, "booking.events", bookingC.Handle},
	} {
		wg.Add(1)
		go func() {
			defer wg.Done()
			if err := inbox.RunConsumer(wctx, inbox.ConsumerConfig{Brokers: cfg.KafkaBrokers, Group: c.group,
				Topics: []string{c.topic}, Handle: c.h, Log: log}); err != nil {
				// A dead consumer must not leave the service looking ready.
				fatal(fmt.Errorf("consumer %s: %w", c.group, err))
			}
		}()
	}

	// Hold events are informational and droppable; the hot path never waits on Postgres.
	holdEvents := hold.NewAsyncEvents(pool, outbox.New(), hold.AsyncEventsConfig{Log: log})
	wg.Add(1)
	go func() { defer wg.Done(); holdEvents.Run(wctx) }()

	svc := hold.NewService(hold.Config{
		MaxSeats: cfg.MaxSeats, HoldTTL: cfg.HoldTTL, ConcurrencyPerShow: cfg.HoldConcurrencyPerShow,
		AdmissionKey: ed25519.PublicKey(pubRaw),
	}, hold.Deps{
		Gate:        gate,
		Shows:       hold.LayoutShows{Store: layout.New(holdPool), Gate: gate},
		Gen:         gen,
		Revocations: hold.NewRedisRevocations(rdb),
		Idem:        hold.NewRedisIdem(rdb),
		Events:      holdEvents,
		Feed:        feedPub,
		Recovery:    recovery,
		Log:         log,
	})
	layouts := layout.New(pool)
	handler := api.New(api.Deps{
		Log: log, Auth: verifier, Hold: hold.NewHandlers(svc, nil), Reserve: reserve.NewHandlers(reserveSvc),
		ReservationCallers: cfg.ReservationCallers,
		Feed: &feed.Handlers{
			Snap:           &feed.Snapshotter{Shows: layouts, Keys: gate, RDB: rdb, Pool: pool},
			Hub:            hub,
			Shows:          layouts,
			Verifier:       verifier,
			OriginPatterns: cfg.FeedAllowedOrigins,
		},
		Checks: map[string]api.Check{
			"postgres": func(c context.Context) error { return pool.Ping(c) },
			"redis":    func(c context.Context) error { return rdb.Ping(c).Err() },
			"generation": func(context.Context) error {
				if !gen.Ready() {
					return errors.New("generation not ready")
				}
				return nil
			},
		},
	})

	srv := &http.Server{Addr: cfg.ListenAddr, Handler: tracing.Handler(handler),
		ReadHeaderTimeout: 5 * time.Second, ReadTimeout: 10 * time.Second, WriteTimeout: 15 * time.Second, IdleTimeout: 60 * time.Second}
	errc := make(chan error, 1)
	go func() {
		log.Info("seat service listening", "addr", cfg.ListenAddr)
		errc <- srv.ListenAndServe()
	}()

	select {
	case err := <-errc:
		stop()
		wstop()
		hub.Shutdown(context.Background())
		wg.Wait()
		return err
	case <-ctx.Done():
	}
	log.Info("shutting down")
	sctx, scancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer scancel()
	// Hijacked WebSockets are invisible to srv.Shutdown: close them first (1001).
	hub.Shutdown(sctx)
	shutErr := srv.Shutdown(sctx) // drains in-flight requests
	stop()
	wstop() // only now stop the generation manager, sweeper, relay, consumers and the hold-event writer (which flushes its queue)
	wg.Wait()
	if fatalErr != nil {
		return fatalErr
	}
	return shutErr
}
