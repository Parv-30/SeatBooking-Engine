// Command audit is the Audit Service: it consumes every event topic into insert-only hash chains, one per
// (producer, aggregateId), and records a GAP for a sequence number that never arrives.
package main

import (
	"context"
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

	"seatflow/libs/platform/healthcheck"
	"seatflow/libs/platform/logx"
	"seatflow/services/audit/internal/chain"
	"seatflow/services/audit/internal/config"
	"seatflow/services/audit/internal/consume"
	"seatflow/services/audit/internal/db"
	"seatflow/services/audit/internal/store"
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

type metrics struct {
	registry *prometheus.Registry
	appended *prometheus.CounterVec
	pending  prometheus.Gauge
	dlq      prometheus.Counter
}

func newMetrics() metrics {
	m := metrics{
		registry: prometheus.NewRegistry(),
		appended: prometheus.NewCounterVec(prometheus.CounterOpts{Name: "audit_events_appended_total",
			Help: "Rows appended to the audit chains."}, []string{"kind"}),
		pending: prometheus.NewGauge(prometheus.GaugeOpts{Name: "audit_pending_events",
			Help: "Events buffered behind a missing sequence number."}),
		dlq: prometheus.NewCounter(prometheus.CounterOpts{Name: "audit_consumer_dlq_total",
			Help: "Messages that could not be recorded and were dead-lettered."}),
	}
	m.registry.MustRegister(m.appended, m.pending, m.dlq)
	// Every kind exists from the start, so increase() sees the first gap.
	for _, k := range []chain.Kind{chain.EVENT, chain.GAP, chain.LATE, chain.CONFLICT} {
		m.appended.WithLabelValues(string(k))
	}
	return m
}

func (m metrics) count(rows []store.Appended) {
	for _, a := range rows {
		m.appended.WithLabelValues(string(a.Kind)).Inc()
	}
}

func serve(log *slog.Logger, cfg config.Config) error {
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGTERM, os.Interrupt)
	defer stop()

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

	srv := &http.Server{Addr: cfg.ListenAddr, Handler: handler(pool, m.registry),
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

// handler serves /healthz, /readyz (Postgres only) and /metrics.
func handler(pool *pgxpool.Pool, registry *prometheus.Registry) http.Handler {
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
	return mux
}
