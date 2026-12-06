package hold

import (
	"context"
	"time"

	"seatflow/libs/platform/logx"
)

// SeatHeld is emitted after a hold is created.
type SeatHeld struct {
	ShowID      string
	HoldID      string
	UserID      string
	SeatIDs     []string
	ShowVersion int64
	Generation  int64
	Counter     int64
	ExpiresAt   time.Time
}

// SeatHoldReleased is emitted after a hold is released by its owner.
type SeatHoldReleased struct {
	ShowID     string
	HoldID     string
	UserID     string
	Reason     string
	Generation int64
}

// Events is the hold event sink. Hold events are informational (they feed the
// live seat WebSocket); the durable events are the reservation and
// confirmation ones. Errors are logged by the caller and never fail a request.
type Events interface {
	SeatHeld(ctx context.Context, e SeatHeld) error
	SeatHoldReleased(ctx context.Context, e SeatHoldReleased) error
}

// NopEvents is the production wiring until the transactional outbox writer
// lands (Task 8/10): it only logs at debug level. Nothing is published to
// Kafka from a request handler (project-rules.md invariant 7); Task 10 replaces this
// with an outbox-backed implementation behind the same interface.
type NopEvents struct{}

// SeatHeld implements Events.
func (NopEvents) SeatHeld(ctx context.Context, e SeatHeld) error {
	logx.FromContext(ctx).Debug("SeatHeld (outbox writer not wired)", "showId", e.ShowID, "holdId", e.HoldID, "seats", len(e.SeatIDs))
	return nil
}

// SeatHoldReleased implements Events.
func (NopEvents) SeatHoldReleased(ctx context.Context, e SeatHoldReleased) error {
	logx.FromContext(ctx).Debug("SeatHoldReleased (outbox writer not wired)", "showId", e.ShowID, "holdId", e.HoldID)
	return nil
}
