// Package api builds the Seat Service HTTP router.
package api

import (
	"context"
	"log/slog"
	"net/http"
	"time"

	"seatflow/libs/platform/authn"
	"seatflow/libs/platform/httpx"
	"seatflow/services/seat/internal/feed"
	"seatflow/services/seat/internal/hold"
	"seatflow/services/seat/internal/metrics"
	"seatflow/services/seat/internal/reserve"
)

// Check is a readiness probe; a non-nil error means not ready.
type Check func(ctx context.Context) error

// Deps are the router's collaborators.
type Deps struct {
	Log     *slog.Logger
	Auth    *authn.Verifier
	Hold    *hold.Handlers
	Reserve *reserve.Handlers // optional: nil leaves the internal API unmounted
	Feed    *feed.Handlers    // optional: nil leaves the live seat map unmounted
	// ReservationCallers are the client ids (azp) allowed on the internal
	// reservation API; empty admits nobody.
	ReservationCallers []string
	Checks             map[string]Check // readiness checks, e.g. postgres, redis, generation
}

// New returns the service handler: /healthz, /readyz and the customer hold API
// (JWT required, role customer; every handler re-reads the user itself).
func New(d Deps) http.Handler {
	mux := http.NewServeMux()
	customer := d.Auth.Middleware("customer")
	mux.Handle("POST /v1/shows/{showId}/holds", customer(http.HandlerFunc(d.Hold.Hold)))
	mux.Handle("POST /v1/shows/{showId}/holds/{holdId}/renew", customer(http.HandlerFunc(d.Hold.Renew)))
	mux.Handle("DELETE /v1/shows/{showId}/holds/{holdId}", customer(http.HandlerFunc(d.Hold.Release)))

	if d.Feed != nil {
		// The snapshot goes through the middleware; the WebSocket validates the
		// JWT itself before upgrading because browsers cannot send an
		// Authorization header on a WebSocket (see feed.Subprotocol).
		mux.Handle("GET /v1/shows/{showId}/seats", customer(http.HandlerFunc(d.Feed.Snapshot)))
		mux.HandleFunc("GET /v1/shows/{showId}/feed", d.Feed.Feed)
	}

	if d.Reserve != nil {
		// Service-to-service API (Booking): role service (re-checked in the handler) and an allow-listed client.
		service := d.Auth.ClientMiddleware("service", d.ReservationCallers)
		mux.Handle("POST /internal/v1/reservations", service(http.HandlerFunc(d.Reserve.Reserve)))
		mux.Handle("POST /internal/v1/reservations/{bookingId}/confirm", service(http.HandlerFunc(d.Reserve.Confirm)))
		mux.Handle("DELETE /internal/v1/reservations/{bookingId}", service(http.HandlerFunc(d.Reserve.Release)))
	}

	mux.Handle("GET /metrics", metrics.Handler()) // unauthenticated: counts only, the port is loopback
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"status":"ok"}`))
	})
	mux.HandleFunc("GET /readyz", func(w http.ResponseWriter, r *http.Request) {
		ctx, cancel := context.WithTimeout(r.Context(), 2*time.Second)
		defer cancel()
		failed := []string{}
		for name, c := range d.Checks {
			if err := c(ctx); err != nil {
				failed = append(failed, name)
			}
		}
		if len(failed) > 0 {
			httpx.WriteError(w, http.StatusServiceUnavailable, "NOT_READY", "not ready", map[string]any{"failed": failed})
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"status":"ready"}`))
	})
	return httpx.Middleware(d.Log)(mux)
}
