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

// Reserve handles the reservation call.
func (h *Handlers) Reserve(w http.ResponseWriter, r *http.Request) {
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
