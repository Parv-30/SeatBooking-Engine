// Package api is the Waiting Room HTTP surface. Handlers re-read the
// authenticated user from the context themselves and never trust anything the
// client sends about time, priority or identity (project-rules.md invariant 12).
package api

import (
	"context"
	"crypto/ed25519"
	"errors"
	"log/slog"
	"net/http"
	"strconv"
	"time"
	"unicode"

	"github.com/google/uuid"

	"seatflow/libs/platform/admission"
	"seatflow/libs/platform/authn"
	"seatflow/libs/platform/httpx"
	"seatflow/libs/platform/logx"
	"seatflow/services/waiting-room/internal/metrics"
	"seatflow/services/waiting-room/internal/queue"
)

// Store is the slice of queue.Queue the handlers need.
type Store interface {
	Join(ctx context.Context, show, user string) (queue.Status, error)
	Status(ctx context.Context, show, user string) (queue.Status, error)
	Leave(ctx context.Context, show, user string) (bool, error)
	Revoke(ctx context.Context, show, user string) (bool, error)
}

// Handlers serve the queue endpoints.
type Handlers struct {
	Store       Store
	Key         ed25519.PrivateKey
	AdmitPerSec int
	Log         *slog.Logger
}

// ValidShowID accepts only canonical lower-case UUIDs: Seat compares the show
// id inside the token and the revocation key byte for byte.
func ValidShowID(s string) bool {
	u, err := uuid.Parse(s)
	return err == nil && u.String() == s
}

// ValidUserID bounds the user id used inside Redis keys.
func ValidUserID(s string) bool {
	if s == "" || len(s) > 128 {
		return false
	}
	for _, r := range s {
		if r > unicode.MaxASCII || !unicode.IsPrint(r) || r == ' ' {
			return false
		}
	}
	return true
}

// EstimatedWaitSeconds is ceil(position / admitPerSec). Known limit: position
// counts entries whose heartbeat is stale but which the scheduler has not
// reaped yet, so the estimate is an upper bound that can overstate the wait.
func EstimatedWaitSeconds(position int64, perSec int) int64 {
	if perSec < 1 || position < 1 {
		return 0
	}
	return (position + int64(perSec) - 1) / int64(perSec)
}

func (h *Handlers) caller(w http.ResponseWriter, r *http.Request, role string) (authn.User, bool) {
	u, ok := authn.UserFrom(r.Context())
	if !ok || !u.HasRole(role) || !ValidUserID(u.ID) {
		httpx.WriteError(w, http.StatusForbidden, "FORBIDDEN", "forbidden", nil)
		return authn.User{}, false
	}
	return u, true
}

func showParam(w http.ResponseWriter, r *http.Request) (string, bool) {
	s := r.PathValue("showId")
	if !ValidShowID(s) {
		httpx.WriteError(w, http.StatusBadRequest, "INVALID_SHOW_ID", "showId must be a lower-case UUID", nil)
		return "", false
	}
	return s, true
}

func (h *Handlers) writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(status)
	_ = jsonEncode(w, v)
}

// fail maps a queue error to the response: Redis trouble always fails closed.
func (h *Handlers) fail(w http.ResponseWriter, r *http.Request, err error) {
	var cd *queue.CooldownError
	switch {
	case errors.Is(err, queue.ErrRateLimited):
		w.Header().Set("Retry-After", "1")
		httpx.WriteError(w, http.StatusTooManyRequests, "RATE_LIMITED", "too many join requests", nil)
	case errors.As(err, &cd):
		secs := int64((cd.RetryAfter + time.Second - 1) / time.Second)
		if secs < 1 {
			secs = 1
		}
		w.Header().Set("Retry-After", strconv.FormatInt(secs, 10))
		httpx.WriteError(w, http.StatusConflict, "REJOIN_COOLDOWN", "you recently left this queue",
			map[string]any{"retryAfterSeconds": secs})
	case errors.Is(err, queue.ErrQueueFull):
		w.Header().Set("Retry-After", "5")
		httpx.WriteError(w, http.StatusServiceUnavailable, "QUEUE_FULL", "queue is full", nil)
	default:
		logx.FromContext(r.Context()).Error("queue backend failed", "error", err.Error())
		w.Header().Set("Retry-After", "2")
		httpx.WriteError(w, http.StatusServiceUnavailable, "QUEUE_UNAVAILABLE", "queue temporarily unavailable", nil)
	}
}

// view renders a Status; it never reveals other users' identities.
func (h *Handlers) view(w http.ResponseWriter, r *http.Request, show, user string, st queue.Status) {
	switch st.State {
	case queue.StateAdmitted:
		tok, err := admission.Sign(h.Key, admission.Claims{UserID: user, ShowID: show, JTI: st.Lease.JTI,
			IssuedAt: time.Unix(st.Lease.Iat, 0), ExpiresAt: time.Unix(st.Lease.Exp, 0)})
		if err != nil {
			h.fail(w, r, err)
			return
		}
		h.writeJSON(w, http.StatusOK, map[string]any{"admitted": true, "admissionToken": tok,
			"expiresAt": time.Unix(st.Lease.Exp, 0).UTC().Format(time.RFC3339)})
	case queue.StateQueued:
		h.writeJSON(w, http.StatusOK, map[string]any{"admitted": false, "position": st.Position,
			"queueSize": st.Size, "estimatedWaitSeconds": EstimatedWaitSeconds(st.Position, h.AdmitPerSec)})
	default:
		httpx.WriteError(w, http.StatusNotFound, "NOT_IN_QUEUE", "not in the queue for this show", nil)
	}
}

// Join is POST /v1/shows/{showId}/queue (role customer).
func (h *Handlers) Join(w http.ResponseWriter, r *http.Request) {
	u, ok := h.caller(w, r, "customer")
	if !ok {
		return
	}
	show, ok := showParam(w, r)
	if !ok {
		return
	}
	st, err := h.Store.Join(r.Context(), show, u.ID)
	if err != nil {
		h.fail(w, r, err)
		return
	}
	metrics.Joins.Inc()
	h.view(w, r, show, u.ID, st)
}

// Me is GET /v1/shows/{showId}/queue/me; each call is also the heartbeat.
func (h *Handlers) Me(w http.ResponseWriter, r *http.Request) {
	u, ok := h.caller(w, r, "customer")
	if !ok {
		return
	}
	show, ok := showParam(w, r)
	if !ok {
		return
	}
	st, err := h.Store.Status(r.Context(), show, u.ID)
	if err != nil {
		h.fail(w, r, err)
		return
	}
	h.view(w, r, show, u.ID, st)
}

// Leave is DELETE /v1/shows/{showId}/queue/me (idempotent).
func (h *Handlers) Leave(w http.ResponseWriter, r *http.Request) {
	u, ok := h.caller(w, r, "customer")
	if !ok {
		return
	}
	show, ok := showParam(w, r)
	if !ok {
		return
	}
	if _, err := h.Store.Leave(r.Context(), show, u.ID); err != nil {
		h.fail(w, r, err)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

// Revoke is DELETE /internal/v1/shows/{showId}/leases/{userId} (role service).
func (h *Handlers) Revoke(w http.ResponseWriter, r *http.Request) {
	if _, ok := h.caller(w, r, "service"); !ok {
		return
	}
	show, ok := showParam(w, r)
	if !ok {
		return
	}
	user := r.PathValue("userId")
	if !ValidUserID(user) {
		httpx.WriteError(w, http.StatusBadRequest, "INVALID_USER_ID", "invalid userId", nil)
		return
	}
	revoked, err := h.Store.Revoke(r.Context(), show, user)
	if err != nil {
		h.fail(w, r, err)
		return
	}
	h.writeJSON(w, http.StatusOK, map[string]any{"revoked": revoked})
}
