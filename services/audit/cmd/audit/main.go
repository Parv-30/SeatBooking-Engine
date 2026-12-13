// Command audit is the Audit Service: it consumes every event topic into insert-only hash chains, one per
// (producer, aggregateId), records a GAP for a sequence number that never arrives, signs checkpoints of the
// chain heads into a file outside the database and verifies the trail against them. Admins read it
// through /admin/v1/audit; each of those requests is recorded in the trail itself.
//
// Besides serving: -healthcheck; -verify (exit 0 clean, 1 breaks, one JSON line each, 2 could not run);
// -checkpoint (sign the chains that moved, now).
package main

import (
	"context"
	"crypto/ed25519"
	"encoding/json"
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
	"github.com/prometheus/client_golang/prometheus"
	"github.com/prometheus/client_golang/prometheus/promhttp"
	"github.com/twmb/franz-go/pkg/kgo"

	"seatflow/libs/platform/authn"
	"seatflow/libs/platform/healthcheck"
	"seatflow/libs/platform/logx"
	"seatflow/libs/platform/tracing"
	"seatflow/services/audit/internal/api"
	"seatflow/services/audit/internal/chain"
	"seatflow/services/audit/internal/config"
	"seatflow/services/audit/internal/consume"
	"seatflow/services/audit/internal/db"
	"seatflow/services/audit/internal/store"
	"seatflow/services/audit/internal/verify"
)

const (
	group    = "audit-service" // also the processed_event consumer name and the DLQ prefix
	maxConns = 10              // RFC 0002 section 14.2
)

var topics = []string{"booking.events", "seat.events", "payment.events", "catalog.events", "admin.actions"}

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
	if len(os.Args) > 1 {
		os.Exit(command(os.Args[1:]))
	}
	log := logx.New("audit")
	cfg, err := config.Load()
	if err == nil {
		err = serve(log, cfg)
	}
	if err != nil {
		log.Error("audit service failed", "error", err.Error())
		os.Exit(1)
	}
}

// command runs -verify or -checkpoint beside the running service and returns the exit code.
func command(args []string) int {
	code, err := runCommand(args)
	if err != nil {
		fmt.Fprintln(os.Stderr, "audit:", err)
		return 2
	}
	return code
}

func runCommand(args []string) (int, error) {
	if len(args) != 1 || (args[0] != "-verify" && args[0] != "-checkpoint") {
		return 0, errors.New("usage: audit [-healthcheck | -verify | -checkpoint]")
	}
	cfg, err := config.Load()
	if err != nil {
		return 0, err
	}
	key, err := cfg.SigningKey()
	if err != nil {
		return 0, err
	}
	ctx, cancel := context.WithTimeout(context.Background(), verifyTimeout)
	defer cancel()
	pool, err := db.Open(ctx, cfg.DBURL, 2)
	if err != nil {
		return 0, err
	}
	defer pool.Close()

	if args[0] == "-checkpoint" {
		n, err := verify.WriteCheckpoint(ctx, pool, cfg.CheckpointFile, key)
		if err != nil {
			return 0, err
		}
		fmt.Fprintf(os.Stderr, "checkpoint: %d chain heads signed\n", n)
		return 0, nil
	}
	breaks, err := verify.All(ctx, pool, cfg.CheckpointFile, publicKey(key))
	if err != nil {
		return 0, err
	}
	out := json.NewEncoder(os.Stdout)
	for _, b := range breaks {
		if err := out.Encode(b); err != nil {
			return 0, err
		}
	}
	if len(breaks) > 0 {
		return 1, nil
	}
	fmt.Fprintln(os.Stderr, "audit trail verified: no breaks")
	return 0, nil
}

func publicKey(key ed25519.PrivateKey) ed25519.PublicKey {
	pub, _ := key.Public().(ed25519.PublicKey) // always this type
	return pub
}

type metrics struct {
	registry *prometheus.Registry
	appended *prometheus.CounterVec
	business *prometheus.CounterVec
	pending  prometheus.Gauge
	dlq      prometheus.Counter
	breaks   prometheus.Gauge
	verified prometheus.Gauge
}

// panelTypes are the event types the dashboard's business panels count.
var panelTypes = []string{"BookingCreated", "BookingConfirmed", "BookingFailed", "BookingExpired",
	"PaymentSettled", "PaymentFailed", "BookingCancelled", "RefundSettled"}

func newMetrics() metrics {
	m := metrics{
		registry: prometheus.NewRegistry(),
		appended: prometheus.NewCounterVec(prometheus.CounterOpts{Name: "audit_events_appended_total",
			Help: "Rows appended to the audit chains."}, []string{"kind"}),
		business: prometheus.NewCounterVec(prometheus.CounterOpts{Name: "audit_business_events_total",
			Help: "Business events recorded, by event type."}, []string{"type"}),
		pending: prometheus.NewGauge(prometheus.GaugeOpts{Name: "audit_pending_events",
			Help: "Events buffered behind a missing sequence number."}),
		dlq: prometheus.NewCounter(prometheus.CounterOpts{Name: "audit_consumer_dlq_total",
			Help: "Messages that could not be recorded and were dead-lettered."}),
		breaks: prometheus.NewGauge(prometheus.GaugeOpts{Name: "audit_chain_breaks",
			Help: "Breaks found by the last verification of the audit trail."}),
		verified: prometheus.NewGauge(prometheus.GaugeOpts{Name: "audit_last_verify_success_timestamp_seconds",
			Help: "When a verification last ran to the end, whatever it found."}),
	}
	m.registry.MustRegister(m.appended, m.business, m.pending, m.dlq, m.breaks, m.verified)
	// Every kind exists from the start, so increase() sees the first gap.
	for _, k := range []chain.Kind{chain.EVENT, chain.GAP, chain.LATE, chain.CONFLICT} {
		m.appended.WithLabelValues(string(k))
	}
	for _, t := range panelTypes {
		m.business.WithLabelValues(t)
	}
	return m
}

func (m metrics) count(rows []store.Appended) {
	for _, a := range rows {
		m.appended.WithLabelValues(string(a.Kind)).Inc()
		if a.Kind == chain.EVENT {
			m.business.WithLabelValues(a.Type).Inc()
		}
	}
}

func serve(log *slog.Logger, cfg config.Config) error {
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGTERM, os.Interrupt)
	defer stop()

	tracingShutdown, err := tracing.Init(ctx, "audit")
	if err != nil {
		return err
	}
	defer func() { // runs after the consumer stopped: flushes its spans
		fctx, fcancel := context.WithTimeout(context.Background(), 3*time.Second)
		defer fcancel()
		_ = tracingShutdown(fctx)
	}()

	key, err := cfg.SigningKey()
	if err != nil {
		return err
	}
	verifier, err := authn.New(authn.Config{Issuer: cfg.KeycloakIssuer, JWKSURL: cfg.KeycloakJWKSURL, Audience: cfg.KeycloakAudience})
	if err != nil {
		return err
	}

	if cfg.RunMigrations {
		if cfg.MigrateDBURL == "" {
			return errors.New("AUDIT_RUN_MIGRATIONS=1 requires AUDIT_MIGRATE_DB_URL")
		}
		mctx, cancel := context.WithTimeout(ctx, 60*time.Second)
		err := db.Migrate(mctx, cfg.MigrateDBURL)
		cancel()
		if err != nil {
			return fmt.Errorf("migrate: %w", err)
		}
	}
	octx, cancel := context.WithTimeout(ctx, 15*time.Second)
	pool, err := db.Open(octx, cfg.DBURL, maxConns)
	cancel()
	if err != nil {
		return err
	}
	defer pool.Close()

	m := newMetrics()
	st := store.New(pool)

	// The workers are waited for before the pool closes (this defer runs first).
	var wg sync.WaitGroup
	defer func() { stop(); wg.Wait() }()

	var consumerErr error
	wg.Add(1)
	go func() {
		defer wg.Done()
		err := consume.Run(ctx, consume.Config{Brokers: cfg.KafkaBrokers, Group: group, Topics: topics, Log: log,
			OnDeadLetter: m.dlq.Inc,
			Receive: func(ctx context.Context, topic string, raw []byte, _ []kgo.RecordHeader) (store.Result, error) {
				res, err := st.Receive(ctx, group, topic, raw)
				m.count(res.Appended)
				return res, err
			}})
		if err != nil { // a dead consumer must not leave the service looking ready
			consumerErr = fmt.Errorf("consumer: %w", err)
			stop()
		}
	}()
	wg.Add(1)
	go func() { defer wg.Done(); sweep(ctx, log, st, m, cfg) }()
	wg.Add(1)
	go func() { defer wg.Done(); verifyLoop(ctx, log, pool, m, cfg, publicKey(key)) }()
	wg.Add(1)
	go func() { defer wg.Done(); checkpointLoop(ctx, log, pool, cfg, key) }()

	admin := api.NewRouter(st, verifier.Middleware(), log, cfg.GrafanaBaseURL) // no role here: the router records refusals
	srv := &http.Server{Addr: cfg.ListenAddr, Handler: tracing.Handler(handler(pool, m.registry, admin)),
		ReadHeaderTimeout: 5 * time.Second, ReadTimeout: 10 * time.Second, WriteTimeout: 15 * time.Second, IdleTimeout: 60 * time.Second}
	errc := make(chan error, 1)
	go func() {
		log.Info("audit service listening", "addr", cfg.ListenAddr)
		errc <- srv.ListenAndServe()
	}()

	select {
	case err := <-errc:
		return err
	case <-ctx.Done():
	}
	log.Info("shutting down")
	sctx, scancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer scancel()
	shutErr := srv.Shutdown(sctx)
	wg.Wait()
	// One more, now that nothing is appended any longer.
	checkpoint(context.Background(), log, pool, cfg, key)
	if consumerErr != nil {
		return consumerErr
	}
	return shutErr
}

// sweep records overdue gaps and refreshes the pending gauge until ctx ends.
func sweep(ctx context.Context, log *slog.Logger, st *store.Store, m metrics, cfg config.Config) {
	t := time.NewTicker(cfg.SweepInterval)
	defer t.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-t.C:
		}
		sctx, cancel := context.WithTimeout(ctx, 30*time.Second)
		_, appended, err := st.SweepGaps(sctx, cfg.GapTimeout)
		// What was committed is reported even when a later chain failed.
		m.count(appended)
		for _, a := range appended {
			if a.Kind == chain.GAP {
				log.Error("audit gap: events never arrived", "alert", "audit_gap", "producer", a.Producer,
					"aggregateId", a.AggregateID, "from", a.From, "to", a.To)
			}
		}
		if err != nil && ctx.Err() == nil {
			log.Error("gap sweep failed", "error", err.Error())
		}
		if n, err := st.Pending(sctx); err == nil {
			m.pending.Set(float64(n))
		} else if ctx.Err() == nil {
			log.Warn("pending count failed", "error", err.Error())
		}
		cancel()
	}
}

const (
	verifyTimeout     = 2 * time.Minute
	checkpointTimeout = 30 * time.Second
)

// verifyLoop verifies the whole trail at start-up and then every VerifyInterval.
func verifyLoop(ctx context.Context, log *slog.Logger, pool *pgxpool.Pool, m metrics, cfg config.Config, pub ed25519.PublicKey) {
	t := time.NewTicker(cfg.VerifyInterval)
	defer t.Stop()
	for {
		vctx, cancel := context.WithTimeout(ctx, verifyTimeout)
		breaks, err := verify.All(vctx, pool, cfg.CheckpointFile, pub)
		cancel()
		switch {
		case err == nil:
			m.breaks.Set(float64(len(breaks)))
			m.verified.SetToCurrentTime()
			for _, b := range breaks {
				log.Error("audit chain does not verify", "alert", "audit_chain_broken", "producer", b.Producer,
					"aggregateId", b.AggregateID, "chainIndex", b.ChainIndex, "reason", b.Reason)
			}
		case ctx.Err() == nil:
			log.Error("audit verification could not run", "error", err.Error())
		}
		select {
		case <-ctx.Done():
			return
		case <-t.C:
		}
	}
}

func checkpointLoop(ctx context.Context, log *slog.Logger, pool *pgxpool.Pool, cfg config.Config, key ed25519.PrivateKey) {
	t := time.NewTicker(cfg.CheckpointInterval)
	defer t.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-t.C:
			checkpoint(ctx, log, pool, cfg, key)
		}
	}
}

func checkpoint(ctx context.Context, log *slog.Logger, pool *pgxpool.Pool, cfg config.Config, key ed25519.PrivateKey) {
	cctx, cancel := context.WithTimeout(ctx, checkpointTimeout)
	defer cancel()
	if _, err := verify.WriteCheckpoint(cctx, pool, cfg.CheckpointFile, key); err != nil && ctx.Err() == nil {
		log.Error("audit checkpoint could not be written", "error", err.Error())
	}
}

// handler serves /healthz, /readyz (Postgres only), /metrics and the admin API.
func handler(pool *pgxpool.Pool, registry *prometheus.Registry, admin http.Handler) http.Handler {
	status := func(w http.ResponseWriter, code int, s string) {
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(code)
		_ = json.NewEncoder(w).Encode(map[string]string{"status": s})
	}
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, _ *http.Request) { status(w, http.StatusOK, "ok") })
	mux.HandleFunc("GET /readyz", func(w http.ResponseWriter, r *http.Request) {
		ctx, cancel := context.WithTimeout(r.Context(), 2*time.Second)
		defer cancel()
		if err := pool.Ping(ctx); err != nil {
			status(w, http.StatusServiceUnavailable, "postgres unavailable")
			return
		}
		status(w, http.StatusOK, "ready")
	})
	mux.Handle("GET /metrics", promhttp.HandlerFor(registry, promhttp.HandlerOpts{}))
	mux.Handle("/admin/", admin)
	return mux
}
