// Package metrics holds the Waiting Room's Prometheus collectors (default registry, served on /metrics).
package metrics

import (
	"net/http"

	"github.com/prometheus/client_golang/prometheus"
	"github.com/prometheus/client_golang/prometheus/promauto"
	"github.com/prometheus/client_golang/prometheus/promhttp"
)

var (
	// Joins counts successful join requests; a repeated join of a queued user counts again.
	Joins = promauto.NewCounter(prometheus.CounterOpts{Name: "waiting_room_joins_total", Help: "Successful queue joins."})
	// Admitted counts the leases this replica granted as a show's leader.
	Admitted = promauto.NewCounter(prometheus.CounterOpts{Name: "waiting_room_admitted_total", Help: "Users admitted."})
)

// Handler serves /metrics.
func Handler() http.Handler { return promhttp.Handler() }
