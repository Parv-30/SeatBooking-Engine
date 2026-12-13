// Package metrics holds the Seat Service's Prometheus collectors (default registry, served on /metrics).
// Every update is an in-memory atomic: none of them blocks the hold path.
package metrics

import (
	"net/http"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/prometheus/client_golang/prometheus"
	"github.com/prometheus/client_golang/prometheus/promauto"
	"github.com/prometheus/client_golang/prometheus/promhttp"

	"seatflow/services/seat/internal/feed"
)

var (
	// HoldRequests counts POST holds by outcome: held, conflict, throttled, unavailable, rejected.
	HoldRequests = promauto.NewCounterVec(prometheus.CounterOpts{Name: "seat_hold_requests_total",
		Help: "Hold requests by outcome."}, []string{"outcome"})
	holdDuration = promauto.NewHistogram(prometheus.HistogramOpts{Name: "seat_hold_duration_seconds",
		Help:    "Time to answer a hold request.",
		Buckets: []float64{.005, .01, .025, .05, .1, .15, .25, .5, 1}})
	// ReserveRequests counts reserve calls by outcome: reserved, conflict, unavailable, rejected.
	ReserveRequests = promauto.NewCounterVec(prometheus.CounterOpts{Name: "seat_reserve_requests_total",
		Help: "Reserve requests by outcome."}, []string{"outcome"})
	// DoubleBookingPrevented counts reservations the seat_booking primary key refused because another
	// booking owns a seat. Redis holds should make that impossible, so any increase is alerted on.
	DoubleBookingPrevented = promauto.NewCounter(prometheus.CounterOpts{Name: "seat_double_booking_prevented_total",
		Help: "Reservations refused by the database because another booking owns a seat."})
	// HoldEventsLost counts the informational hold events that were dropped or could not be written.
	HoldEventsLost = promauto.NewCounter(prometheus.CounterOpts{Name: "seat_hold_events_lost_total",
		Help: "Hold events dropped (queue full, shutdown) or not written."})
)

func init() {
	promauto.NewCounterFunc(prometheus.CounterOpts{Name: "seat_feed_dropped_total",
		Help: "Live feed changes dropped."}, func() float64 { return float64(feed.DroppedTotal()) })
	// Every outcome exists from the start, so rate() sees the first one.
	for _, o := range []string{"held", "conflict", "throttled", "unavailable", "rejected"} {
		HoldRequests.WithLabelValues(o)
	}
	for _, o := range []string{"reserved", "conflict", "unavailable", "rejected"} {
		ReserveRequests.WithLabelValues(o)
	}
}

// ObserveHold records one hold request answered with status.
func ObserveHold(status int, d time.Duration) {
	outcome := outcomeOf(status, "held")
	if status == http.StatusTooManyRequests {
		outcome = "throttled"
	}
	HoldRequests.WithLabelValues(outcome).Inc()
	holdDuration.Observe(d.Seconds())
}

// ObserveReserve records one reserve request answered with status.
func ObserveReserve(status int) { ReserveRequests.WithLabelValues(outcomeOf(status, "reserved")).Inc() }

func outcomeOf(status int, success string) string {
	switch {
	case status < 300:
		return success
	case status == http.StatusConflict:
		return "conflict"
	case status == http.StatusServiceUnavailable:
		return "unavailable"
	}
	return "rejected"
}

// WatchPool exports the acquired connections of a pool. Call it once per name.
func WatchPool(name string, pool *pgxpool.Pool) {
	promauto.NewGaugeFunc(prometheus.GaugeOpts{Name: "seat_pg_pool_acquired", Help: "Postgres connections in use.",
		ConstLabels: prometheus.Labels{"pool": name}}, func() float64 { return float64(pool.Stat().AcquiredConns()) })
}

// Handler serves /metrics.
func Handler() http.Handler { return promhttp.Handler() }
