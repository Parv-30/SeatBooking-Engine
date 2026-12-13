package hold

import (
	"encoding/json"
	"errors"
	"io"
	"math"
	"net/http"
	"strconv"
	"time"

	"seatflow/libs/platform/authn"
	"seatflow/libs/platform/httpx"
	"seatflow/services/seat/internal/metrics"
)

const (
	maxBodyBytes  = 8 << 10
	userRatePerS  = 5
	userRateBurst = 5
)

// Handlers are the HTTP handlers of the hold API. Mount them behind the authn
// middleware (role customer); they re-read the user from the request context.
type Handlers struct {
	svc *Service
	lim *UserLimiter
}

// NewHandlers wires a Service and a per-user rate limiter (5 req/s, burst 5).
func NewHandlers(svc *Service, lim *UserLimiter) *Handlers {
	if lim == nil {
		lim = NewUserLimiter(userRatePerS, userRateBurst, nil)
	}
	return &Handlers{svc: svc, lim: lim}
}

type holdBody struct {
	SeatIDs     []string `json:"seatIds"`
	ShowVersion *int64   `json:"showVersion"`
}

func writeErr(w http.ResponseWriter, e *Error) {
	if e.RetryAfter > 0 {
		w.Header().Set("Retry-After", strconv.Itoa(int(math.Ceil(e.RetryAfter.Seconds()))))
	}
	httpx.WriteError(w, e.Status, e.Code, e.Message, e.Extra)
}

func writeReply(w http.ResponseWriter, r Reply) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(r.Status)
	_, _ = w.Write(r.Body)
}

// caller authenticates and rate-limits.
func (h *Handlers) caller(r *http.Request) (string, *Error) {
	u, ok := authn.UserFrom(r.Context())
	if !ok || u.ID == "" {
		return "", errf(http.StatusUnauthorized, "UNAUTHORIZED", "authentication required")
	}
	if allowed, wait := h.lim.Allow(u.ID); !allowed {
		return "", &Error{Status: http.StatusTooManyRequests, Code: "TOO_MANY_REQUESTS", Message: "too many requests", RetryAfter: wait}
	}
	return u.ID, nil
}

// Hold handles POST /v1/shows/{showId}/holds.
func (h *Handlers) Hold(w http.ResponseWriter, r *http.Request) {
	start := time.Now()
	reply, e := h.hold(w, r)
	status := reply.Status
	if e != nil {
		status = e.Status
	}
	metrics.ObserveHold(status, time.Since(start))
	if e != nil {
		writeErr(w, e)
		return
	}
	writeReply(w, reply)
}

func (h *Handlers) hold(w http.ResponseWriter, r *http.Request) (Reply, *Error) {
	userID, e := h.caller(r)
	if e != nil {
		return Reply{}, e
	}
	key := r.Header.Get("Idempotency-Key")
	if key == "" {
		return Reply{}, errf(http.StatusBadRequest, "IDEMPOTENCY_KEY_REQUIRED", "Idempotency-Key header is required")
	}
	var body holdBody
	if e := decodeBody(w, r, &body); e != nil {
		return Reply{}, e
	}
	if body.ShowVersion == nil || *body.ShowVersion < 0 {
		return Reply{}, errf(http.StatusBadRequest, "VALIDATION_ERROR", "showVersion is required")
	}
	return h.svc.Hold(r.Context(), HoldRequest{
		UserID: userID, ShowID: r.PathValue("showId"), IdemKey: key,
		AdmissionToken: r.Header.Get("X-Admission-Token"),
		SeatIDs:        body.SeatIDs, ShowVersion: *body.ShowVersion,
	})
}

// Renew handles POST /v1/shows/{showId}/holds/{holdId}/renew.
func (h *Handlers) Renew(w http.ResponseWriter, r *http.Request) {
	userID, e := h.caller(r)
	if e != nil {
		writeErr(w, e)
		return
	}
	reply, e := h.svc.Renew(r.Context(), userID, r.PathValue("showId"), r.PathValue("holdId"))
	if e != nil {
		writeErr(w, e)
		return
	}
	writeReply(w, reply)
}

// Release handles DELETE /v1/shows/{showId}/holds/{holdId}.
func (h *Handlers) Release(w http.ResponseWriter, r *http.Request) {
	userID, e := h.caller(r)
	if e != nil {
		writeErr(w, e)
		return
	}
	if e := h.svc.Release(r.Context(), userID, r.PathValue("showId"), r.PathValue("holdId")); e != nil {
		writeErr(w, e)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

// decodeBody reads one JSON object of at most 8 KiB, rejecting unknown fields
// and trailing data.
func decodeBody(w http.ResponseWriter, r *http.Request, dst any) *Error {
	r.Body = http.MaxBytesReader(w, r.Body, maxBodyBytes)
	dec := json.NewDecoder(r.Body)
	dec.DisallowUnknownFields()
	if err := dec.Decode(dst); err != nil {
		var mbe *http.MaxBytesError
		if errors.As(err, &mbe) {
			return errf(http.StatusRequestEntityTooLarge, "BODY_TOO_LARGE", "request body too large")
		}
		return errf(http.StatusBadRequest, "VALIDATION_ERROR", "invalid JSON body")
	}
	if _, err := dec.Token(); !errors.Is(err, io.EOF) {
		var mbe *http.MaxBytesError
		if errors.As(err, &mbe) {
			return errf(http.StatusRequestEntityTooLarge, "BODY_TOO_LARGE", "request body too large")
		}
		return errf(http.StatusBadRequest, "VALIDATION_ERROR", "unexpected data after JSON body")
	}
	return nil
}
