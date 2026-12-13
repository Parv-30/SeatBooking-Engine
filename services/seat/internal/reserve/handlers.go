package reserve

import (
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"time"

	"seatflow/libs/platform/authn"
	"seatflow/libs/platform/httpx"
	"seatflow/libs/platform/logx"
	"seatflow/services/seat/internal/metrics"
)

const maxBodyBytes = 8 << 10

// Handlers serve POST /internal/v1/reservations. Mount them behind the authn
// middleware for role `service`; they re-check the role themselves (project-rules.md
// invariant 12).
type Handlers struct{ svc *Service }

// NewHandlers wires a Service.
func NewHandlers(svc *Service) *Handlers { return &Handlers{svc: svc} }

type reserveBody struct {
	BookingID   *string    `json:"bookingId"`
	ShowID      *string    `json:"showId"`
	HoldID      *string    `json:"holdId"`
	UserID      *string    `json:"userId"`
	ShowVersion *int64     `json:"showVersion"`
	Fencing     *Fencing   `json:"fencing"`
	Deadline    *time.Time `json:"deadline"`
}

type reserveResponse struct {
	BookingID     string `json:"bookingId"`
	Seats         []Seat `json:"seats"`
	ReservedUntil string `json:"reservedUntil"`
}

// statusRecorder keeps the status a handler wrote, for the outcome counter.
type statusRecorder struct {
	http.ResponseWriter
	status int
}

func (s *statusRecorder) WriteHeader(code int) {
	s.status = code
	s.ResponseWriter.WriteHeader(code)
}

// Unwrap lets http.MaxBytesReader and ResponseController reach the server's writer.
func (s *statusRecorder) Unwrap() http.ResponseWriter { return s.ResponseWriter }

// Reserve handles the reservation call.
func (h *Handlers) Reserve(w http.ResponseWriter, r *http.Request) {
	rec := &statusRecorder{ResponseWriter: w, status: http.StatusOK}
	h.reserve(rec, r)
	metrics.ObserveReserve(rec.status)
}

func (h *Handlers) reserve(w http.ResponseWriter, r *http.Request) {
	if u, ok := authn.UserFrom(r.Context()); !ok || !u.HasRole("service") {
		httpx.WriteError(w, http.StatusForbidden, "FORBIDDEN", "service role required", nil)
		return
	}
	r.Body = http.MaxBytesReader(w, r.Body, maxBodyBytes)
	dec := json.NewDecoder(r.Body)
	dec.DisallowUnknownFields()
	var b reserveBody
	if err := dec.Decode(&b); err != nil {
		var mbe *http.MaxBytesError
		if errors.As(err, &mbe) {
			httpx.WriteError(w, http.StatusRequestEntityTooLarge, "BODY_TOO_LARGE", "request body too large", nil)
			return
		}
		httpx.WriteError(w, http.StatusBadRequest, "VALIDATION_ERROR", "invalid JSON body", nil)
		return
	}
	if _, err := dec.Token(); !errors.Is(err, io.EOF) {
		httpx.WriteError(w, http.StatusBadRequest, "VALIDATION_ERROR", "invalid JSON body", nil)
		return
	}
	if b.BookingID == nil || b.ShowID == nil || b.HoldID == nil || b.UserID == nil || b.ShowVersion == nil || b.Fencing == nil || b.Deadline == nil {
		httpx.WriteError(w, http.StatusBadRequest, "VALIDATION_ERROR",
			"bookingId, showId, holdId, userId, showVersion, fencing and deadline are required", nil)
		return
	}
	res, err := h.svc.Reserve(r.Context(), Request{BookingID: *b.BookingID, ShowID: *b.ShowID, HoldID: *b.HoldID, UserID: *b.UserID,
		ShowVersion: *b.ShowVersion, Fencing: *b.Fencing, Deadline: *b.Deadline})
	if err != nil {
		var e *Error
		if !errors.As(err, &e) {
			logx.FromContext(r.Context()).Error("reserve failed", "error", err.Error())
			httpx.WriteError(w, http.StatusInternalServerError, "INTERNAL", "internal error", nil)
			return
		}
		var extra map[string]any
		if e.SeatIDs != nil {
			extra = map[string]any{"seatIds": e.SeatIDs}
		}
		if e.Status == http.StatusServiceUnavailable || e.Code == "RESERVE_IN_PROGRESS" {
			w.Header().Set("Retry-After", "1")
		}
		httpx.WriteError(w, e.Status, e.Code, e.Message, extra)
		return
	}
	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(reserveResponse{BookingID: res.BookingID, Seats: res.Seats,
		ReservedUntil: res.ReservedUntil.UTC().Format(time.RFC3339Nano)})
}

type versionsBody struct {
	OwnershipVersions map[string]int64 `json:"ownershipVersions"`
	Reason            *string          `json:"reason"`
}

// requireService re-checks the service role (project-rules.md invariant 12).
func requireService(w http.ResponseWriter, r *http.Request) bool {
	if u, ok := authn.UserFrom(r.Context()); !ok || !u.HasRole("service") {
		httpx.WriteError(w, http.StatusForbidden, "FORBIDDEN", "service role required", nil)
		return false
	}
	return true
}

// decodeVersions reads and validates a {ownershipVersions, reason?} body for a
// booking path parameter. It writes the error response itself.
func decodeVersions(w http.ResponseWriter, r *http.Request) (string, []Seat, versionsBody, bool) {
	var b versionsBody
	bookingID := r.PathValue("bookingId")
	if !eventIDRe.MatchString(bookingID) {
		httpx.WriteError(w, http.StatusBadRequest, "VALIDATION_ERROR", "invalid bookingId", nil)
		return "", nil, b, false
	}
	r.Body = http.MaxBytesReader(w, r.Body, maxBodyBytes)
	dec := json.NewDecoder(r.Body)
	dec.DisallowUnknownFields()
	if err := dec.Decode(&b); err != nil {
		var mbe *http.MaxBytesError
		if errors.As(err, &mbe) {
			httpx.WriteError(w, http.StatusRequestEntityTooLarge, "BODY_TOO_LARGE", "request body too large", nil)
			return "", nil, b, false
		}
		httpx.WriteError(w, http.StatusBadRequest, "VALIDATION_ERROR", "invalid JSON body", nil)
		return "", nil, b, false
	}
	if _, err := dec.Token(); !errors.Is(err, io.EOF) {
		httpx.WriteError(w, http.StatusBadRequest, "VALIDATION_ERROR", "invalid JSON body", nil)
		return "", nil, b, false
	}
	if len(b.OwnershipVersions) == 0 {
		httpx.WriteError(w, http.StatusBadRequest, "VALIDATION_ERROR", "ownershipVersions is required", nil)
		return "", nil, b, false
	}
	if len(b.OwnershipVersions) > maxSeatsPerBooking {
		httpx.WriteError(w, http.StatusBadRequest, "VALIDATION_ERROR", "too many seats", nil)
		return "", nil, b, false
	}
	seats := make([]Seat, 0, len(b.OwnershipVersions))
	for id, v := range b.OwnershipVersions {
		seats = append(seats, Seat{SeatID: id, OwnershipVersion: v})
	}
	return bookingID, seats, b, true
}

// writeErr maps a service error to the HTTP response.
func writeErr(w http.ResponseWriter, r *http.Request, op string, err error) {
	var e *Error
	if !errors.As(err, &e) {
		logx.FromContext(r.Context()).Error(op+" failed", "error", err.Error())
		httpx.WriteError(w, http.StatusInternalServerError, "INTERNAL", "internal error", nil)
		return
	}
	var extra map[string]any
	if e.SeatIDs != nil {
		extra = map[string]any{"seatIds": e.SeatIDs}
	}
	if e.Status == http.StatusServiceUnavailable {
		w.Header().Set("Retry-After", "1")
	}
	httpx.WriteError(w, e.Status, e.Code, e.Message, extra)
}

type confirmResponse struct {
	BookingID        string `json:"bookingId"`
	Seats            []Seat `json:"seats"`
	AlreadyConfirmed bool   `json:"alreadyConfirmed"`
}

// Confirm handles POST /internal/v1/reservations/{bookingId}/confirm.
func (h *Handlers) Confirm(w http.ResponseWriter, r *http.Request) {
	if !requireService(w, r) {
		return
	}
	bookingID, seats, b, ok := decodeVersions(w, r)
	if !ok {
		return
	}
	if b.Reason != nil {
		httpx.WriteError(w, http.StatusBadRequest, "VALIDATION_ERROR", "reason is not accepted here", nil)
		return
	}
	res, err := h.svc.Confirm(r.Context(), bookingID, seats)
	if err != nil {
		writeErr(w, r, "confirm", err)
		return
	}
	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(confirmResponse{BookingID: res.BookingID, Seats: res.Seats, AlreadyConfirmed: res.AlreadyConfirmed})
}

type releaseResponse struct {
	BookingID       string `json:"bookingId"`
	Released        []Seat `json:"released"`
	AlreadyReleased []Seat `json:"alreadyReleased"`
}

// Release handles DELETE /internal/v1/reservations/{bookingId}.
func (h *Handlers) Release(w http.ResponseWriter, r *http.Request) {
	if !requireService(w, r) {
		return
	}
	bookingID, seats, b, ok := decodeVersions(w, r)
	if !ok {
		return
	}
	if b.Reason == nil {
		httpx.WriteError(w, http.StatusBadRequest, "VALIDATION_ERROR", "reason is required", nil)
		return
	}
	res, err := h.svc.Release(r.Context(), bookingID, seats, *b.Reason)
	if err != nil {
		writeErr(w, r, "release", err)
		return
	}
	if res.Released == nil {
		res.Released = []Seat{}
	}
	if res.AlreadyReleased == nil {
		res.AlreadyReleased = []Seat{}
	}
	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(releaseResponse{BookingID: res.BookingID, Released: res.Released, AlreadyReleased: res.AlreadyReleased})
}
