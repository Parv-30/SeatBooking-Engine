// Command waiting-room is the Waiting Room service: a Redis-backed FIFO queue
// for hot shows that admits users at a fixed rate with signed, short-lived
// admission tokens that the Seat Service verifies.
package main

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"os"
	"os/signal"
	"sync"
	"syscall"
	"time"

	"github.com/redis/go-redis/v9"

	"seatflow/libs/platform/authn"
	"seatflow/libs/platform/healthcheck"
	"seatflow/libs/platform/logx"
	"seatflow/libs/platform/tracing"
	"seatflow/services/waiting-room/internal/admit"
	"seatflow/services/waiting-room/internal/api"
	"seatflow/services/waiting-room/internal/config"
	"seatflow/services/waiting-room/internal/queue"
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
	log := logx.New("waiting-room")
	cfg, err := config.Load()
	if err == nil {
		err = serve(log, cfg)
	}
	if err != nil {
		log.Error("waiting room failed", "error", err.Error())
		os.Exit(1)
	}
}

func redisOptions(cfg config.Config) *redis.Options {
	return &redis.Options{Addr: cfg.RedisAddr, Password: cfg.RedisPassword,
		DialTimeout: 3 * time.Second, ReadTimeout: cfg.RedisOpTimeout, WriteTimeout: cfg.RedisOpTimeout,
		ContextTimeoutEnabled: true, MaxRetries: 1, PoolSize: cfg.RedisPoolSize, PoolTimeout: time.Second}
}

func serve(log *slog.Logger, cfg config.Config) error {
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGTERM, os.Interrupt)
	defer stop()

	tracingShutdown, err := tracing.Init(ctx, "waiting-room")
	if err != nil {
		return err
	}
	defer func() {
		fctx, fcancel := context.WithTimeout(context.Background(), 3*time.Second)
		defer fcancel()
		_ = tracingShutdown(fctx)
	}()

	// ContextTimeoutEnabled: per-call context deadlines apply to the round trip.
	// One retry only; PoolTimeout bounds the wait for a pooled connection.
	rdb := redis.NewClient(redisOptions(cfg))
	defer rdb.Close()

	verifier, err := authn.New(authn.Config{Issuer: cfg.KeycloakIssuer, JWKSURL: cfg.KeycloakJWKSURL, Audience: cfg.KeycloakAudience})
	if err != nil {
		return err
	}

	q := queue.New(rdb, queue.Config{HeartbeatTTL: cfg.HeartbeatTTL, RejoinCooldown: cfg.RejoinCooldown,
		QueueMaxAge: cfg.QueueMaxAge, AdmissionTTL: cfg.AdmissionTTL, JoinRatePerSec: cfg.JoinRatePerSec,
		QueueMaxLen: cfg.QueueMaxLen, OpTimeout: cfg.RedisOpTimeout})

	sched := admit.New(q, admit.Config{RatePerSec: cfg.AdmitPerSec, Tick: cfg.TickInterval,
		LeaderTTL: cfg.LeaderTTL, CallTimeout: cfg.RedisOpTimeout, Log: log})
	var wg sync.WaitGroup
	sctx, sstop := context.WithCancel(context.Background())
	defer func() { sstop(); wg.Wait() }()
	wg.Add(1)
	go func() { defer wg.Done(); sched.Run(sctx) }()

	handler := api.New(api.Deps{Log: log, Auth: verifier, RevokeCallers: cfg.RevokeCallers,
		Handlers: &api.Handlers{Store: q, Key: cfg.AdmissionPrivateKey, AdmitPerSec: cfg.AdmitPerSec, Log: log},
		Checks: map[string]api.Check{
			"redis": func(c context.Context) error { return rdb.Ping(c).Err() },
		}})
	srv := &http.Server{Addr: cfg.ListenAddr, Handler: tracing.Handler(handler),
		ReadHeaderTimeout: 5 * time.Second, ReadTimeout: 10 * time.Second, WriteTimeout: 15 * time.Second, IdleTimeout: 60 * time.Second}
	errc := make(chan error, 1)
	go func() {
		log.Info("waiting room listening", "addr", cfg.ListenAddr)
		errc <- srv.ListenAndServe()
	}()

	select {
	case err := <-errc:
		return err
	case <-ctx.Done():
	}
	log.Info("shutting down")
	sctx2, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	shutErr := srv.Shutdown(sctx2) // drain in-flight requests first
	sstop()                        // then stop the scheduler, which releases its leader locks
	wg.Wait()
	if errors.Is(shutErr, http.ErrServerClosed) {
		return nil
	}
	return shutErr
}
