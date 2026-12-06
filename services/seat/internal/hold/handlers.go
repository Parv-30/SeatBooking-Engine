package hold

import (
	"encoding/json"
	"errors"
	"io"
	"math"
	"net/http"
	"strconv"

	"seatflow/libs/platform/authn"
	"seatflow/libs/platform/httpx"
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

// caller authenticates and rate-limits; it writes the response on failure.
func (h *Handlers) caller(w http.ResponseWriter, r *http.Request) (string, bool) {
	u, ok := authn.UserFrom(r.Context())
	if !ok || u.ID == "" {
		httpx.WriteError(w, http.StatusUnauthorized, "UNAUTHORIZED", "authentication required", nil)
		return "", false
	}
	if allowed, wait := h.lim.Allow(u.ID); !allowed {
		writeErr(w, &Error{Status: http.StatusTooManyRequests, Code: "TOO_MANY_REQUESTS", Message: "too many requests", RetryAfter: wait})
		return "", false
	}
	return u.ID, true
}

// Hold handles POST /v1/shows/{showId}/holds.
func (h *Handlers) Hold(w http.ResponseWriter, r *http.Request) {
	userID, ok := h.caller(w, r)
	if !ok {
		return
	}
	key := r.Header.Get("Idempotency-Key")
	if key == "" {
		writeErr(w, errf(http.StatusBadRequest, "IDEMPOTENCY_KEY_REQUIRED", "Idempotency-Key header is required"))
		return
	}
	var body holdBody
	if e := decodeBody(w, r, &body); e != nil {
		writeErr(w, e)
		return
	}
	if body.ShowVersion == nil || *body.ShowVersion < 0 {
		writeErr(w, errf(http.StatusBadRequest, "VALIDATION_ERROR", "showVersion is required"))
		return
	}
	reply, e := h.svc.Hold(r.Context(), HoldRequest{
		UserID: userID, ShowID: r.PathValue("showId"), IdemKey: key,
		AdmissionToken: r.Header.Get("X-Admission-Token"),
		SeatIDs:        body.SeatIDs, ShowVersion: *body.ShowVersion,
	})
	if e != nil {
		writeErr(w, e)
		return
	}
	writeReply(w, reply)
}

// Renew handles POST /v1/shows/{showId}/holds/{holdId}/renew.
func (h *Handlers) Renew(w http.ResponseWriter, r *http.Request) {
	userID, ok := h.caller(w, r)
	if !ok {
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
	userID, ok := h.caller(w, r)
	if !ok {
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
