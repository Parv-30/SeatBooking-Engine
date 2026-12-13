package api

import (
	"context"
	"log/slog"
	"net/http"
	"time"

	"seatflow/libs/platform/authn"
	"seatflow/libs/platform/httpx"
	"seatflow/services/waiting-room/internal/metrics"
)

// Check is a readiness probe; a non-nil error means not ready.
type Check func(ctx context.Context) error

// Deps are the router's collaborators.
type Deps struct {
	Log      *slog.Logger
	Auth     *authn.Verifier
	Handlers *Handlers
	Checks   map[string]Check
	// RevokeCallers are the client ids (azp) allowed to revoke a lease; empty admits nobody.
	RevokeCallers []string
}

// New returns the service handler wrapped in the correlation/recover/log middleware.
func New(d Deps) http.Handler {
	mux := http.NewServeMux()
	customer := d.Auth.Middleware("customer")
	service := d.Auth.ClientMiddleware("service", d.RevokeCallers)
	h := d.Handlers
	mux.Handle("POST /v1/shows/{showId}/queue", customer(http.HandlerFunc(h.Join)))
	mux.Handle("GET /v1/shows/{showId}/queue/me", customer(http.HandlerFunc(h.Me)))
	mux.Handle("DELETE /v1/shows/{showId}/queue/me", customer(http.HandlerFunc(h.Leave)))
	mux.Handle("DELETE /internal/v1/shows/{showId}/leases/{userId}", service(http.HandlerFunc(h.Revoke)))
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
