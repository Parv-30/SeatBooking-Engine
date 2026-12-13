package store_test

import (
	"context"
	"encoding/json"
	"errors"
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"

	"seatflow/libs/events"
	"seatflow/services/audit/internal/store"
)

// Postgres would refuse these as ordinary errors, which the consumer retries forever. They must be
// rejected before any database work (the nil pool proves it).
func TestUnstorableTextIsInvalid(t *testing.T) {
	long := strings.Repeat("x", 2000)
	for name, edit := range map[string]func(*events.Envelope){
		"NUL in aggregateId":      func(e *events.Envelope) { e.AggregateID = "a\x00b" },
		"NUL in actor id":         func(e *events.Envelope) { e.Actor.ID = "u\x00" },
		"NUL in correlationId":    func(e *events.Envelope) { e.CorrelationID = "c\x00" },
		"NUL in payload id":       func(e *events.Envelope) { e.Payload = json.RawMessage(`{"bookingId":"b\u0000"}`) },
		"oversized aggregateId":   func(e *events.Envelope) { e.AggregateID = long },
		"oversized payload id":    func(e *events.Envelope) { e.Payload = json.RawMessage(`{"holdId":"` + long + `"}`) },
		"year Postgres cannot do": func(e *events.Envelope) { e.OccurredAt = time.Date(0, 1, 1, 0, 0, 0, 0, time.UTC) },
	} {
		t.Run(name, func(t *testing.T) {
			env := events.Envelope{
				EventID: uuid.NewString(), Type: "BookingCreated", Version: 1, Producer: "booking",
				OccurredAt: time.Now().UTC(), AggregateID: "b1", AggregateSeq: 1,
				Actor: events.Actor{ID: "u1", Role: "customer"}, CorrelationID: "c1", CausationID: "c1", TraceID: "t1",
				Payload: json.RawMessage(`{}`),
			}
			edit(&env)
			raw, err := json.Marshal(env)
			if err != nil {
				t.Fatal(err)
			}
			_, err = store.New(nil).Receive(context.Background(), "audit-service", "booking.events", raw)
			if !errors.Is(err, store.ErrInvalid) {
				t.Fatalf("got %v", err)
			}
		})
	}
}
