package feed

import (
	"context"
	"errors"
	"net/http"
	"strings"

	"github.com/coder/websocket"

	"seatflow/libs/platform/authn"
	"seatflow/libs/platform/httpx"
	"seatflow/libs/platform/logx"
	"seatflow/services/seat/internal/layout"
)

// Subprotocols. Browsers cannot set an Authorization header on a WebSocket, so
// a client offers two subprotocols:
//
//	new WebSocket(url, ["seatflow.feed.v1", "bearer." + accessToken])
//
// The server selects only the first and never echoes the token. This was chosen
// over an access_token query parameter because URLs end up in proxy, gateway
// and browser logs; the token in a header-borne subprotocol does not. This
// service never logs headers (httpx logs only the route template). Non-browser
// clients may use the Authorization header instead and then need not offer any
// subprotocol: the socket is accepted without one. A client that relies on the
// bearer subprotocol MUST also offer seatflow.feed.v1, otherwise the upgrade is
// closed with 1002. A JWT is made of
// [A-Za-z0-9_-.] characters, all valid in a subprotocol token.
const (
	Subprotocol       = "seatflow.feed.v1"
	bearerSubprotocol = "bearer."
)

// tokenFrom extracts the bearer token from the Authorization header or the
// bearer.* subprotocol; ok is false when neither is present.
func tokenFrom(r *http.Request) (string, bool) {
	if h := r.Header.Get("Authorization"); len(h) > 7 && strings.EqualFold(h[:7], "Bearer ") {
		if t := strings.TrimSpace(h[7:]); t != "" {
			return t, true
		}
	}
	for _, line := range r.Header.Values("Sec-WebSocket-Protocol") {
		for _, p := range strings.Split(line, ",") {
			if t, ok := strings.CutPrefix(strings.TrimSpace(p), bearerSubprotocol); ok && t != "" {
				return t, true
			}
		}
	}
	return "", false
}

// authorizedByHeader reports whether the request carries a bearer token in the
// Authorization header (so it needs no subprotocol to carry one).
func authorizedByHeader(r *http.Request) bool {
	h := r.Header.Get("Authorization")
	return len(h) > 7 && strings.EqualFold(h[:7], "Bearer ") && strings.TrimSpace(h[7:]) != ""
}

type connSink struct{ c *websocket.Conn }

func (s connSink) Write(ctx context.Context, p []byte) error {
	return s.c.Write(ctx, websocket.MessageText, p)
}
func (s connSink) Close(code websocket.StatusCode, reason string) error {
	return s.c.Close(code, reason)
}
func (s connSink) Ping(ctx context.Context) error { return s.c.Ping(ctx) }

// Feed serves GET /v1/shows/{showId}/feed. Authentication, authorization and
// every limit are checked BEFORE the upgrade, so a rejected client gets a plain
// HTTP 401/403/404/429/503 and never a socket.
func (h *Handlers) Feed(w http.ResponseWriter, r *http.Request) {
	ctx := r.Context()
	raw, ok := tokenFrom(r)
	if !ok {
		w.Header().Set("WWW-Authenticate", "Bearer")
		httpx.WriteError(w, http.StatusUnauthorized, "UNAUTHORIZED", "missing bearer token", nil)
		return
	}
	user, err := h.Verifier.Verify(ctx, raw)
	if err != nil {
		if errors.Is(err, authn.ErrJWKSUnavailable) {
			httpx.WriteError(w, http.StatusServiceUnavailable, "AUTH_UNAVAILABLE", "signing keys unavailable", nil)
			return
		}
		w.Header().Set("WWW-Authenticate", "Bearer")
		httpx.WriteError(w, http.StatusUnauthorized, "UNAUTHORIZED", "invalid token", nil)
		return
	}
	if !user.HasRole("customer") {
		httpx.WriteError(w, http.StatusForbidden, "FORBIDDEN", "insufficient role", nil)
		return
	}
	showID := r.PathValue("showId")
	if !validShowID(showID) {
		httpx.WriteError(w, http.StatusNotFound, "SHOW_NOT_FOUND", "show not found", nil)
		return
	}
	// Existence check bounds the subscription set to real shows.
	if _, err := h.Shows.Get(ctx, showID); err != nil {
		if errors.Is(err, layout.ErrNotFound) {
			httpx.WriteError(w, http.StatusNotFound, "SHOW_NOT_FOUND", "show not found", nil)
			return
		}
		logx.FromContext(ctx).Error("seat feed: show lookup failed", "error", err.Error())
		httpx.WriteError(w, http.StatusServiceUnavailable, "SHOW_STATE_UNAVAILABLE", "show state unavailable", nil)
		return
	}

	c := newClient(showID, user.ID, h.Hub.cfg.Buffer)
	switch err := h.Hub.register(c); {
	case errors.Is(err, ErrTooManySockets), errors.Is(err, ErrTooManyUserSockets):
		w.Header().Set("Retry-After", "5")
		httpx.WriteError(w, http.StatusTooManyRequests, "TOO_MANY_CONNECTIONS", "too many live connections", nil)
		return
	case err != nil:
		w.Header().Set("Retry-After", "1")
		httpx.WriteError(w, http.StatusServiceUnavailable, "SHUTTING_DOWN", "service is shutting down", nil)
		return
	}
	registered := true
	defer func() {
		if registered {
			h.Hub.unregister(c)
		}
	}()

	conn, err := websocket.Accept(w, r, &websocket.AcceptOptions{
		Subprotocols:   []string{Subprotocol},
		OriginPatterns: h.OriginPatterns,
	})
	if err != nil {
		// Accept already wrote the HTTP error (bad origin, bad handshake).
		logx.FromContext(ctx).Info("seat feed: upgrade refused", "error", err.Error())
		return
	}
	if conn.Subprotocol() != Subprotocol && !authorizedByHeader(r) {
		_ = conn.Close(websocket.StatusProtocolError, "subprotocol "+Subprotocol+" is required")
		return
	}
	conn.SetReadLimit(1024) // clients send nothing meaningful
	// CloseRead reads and discards (needed to process pings, pongs and close
	// frames) and closes the socket if the client sends a data message. Its
	// context ends when the socket does.
	sctx := conn.CloseRead(ctx)
	registered = false // serve unregisters
	h.Hub.serve(sctx, c, connSink{conn})
}
