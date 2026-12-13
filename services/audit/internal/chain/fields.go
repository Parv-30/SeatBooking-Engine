package chain

import (
	"encoding/json"

	"seatflow/libs/events"
)

// Fields are the searchable columns of a row. They are not hashed: they are all derived from the canonical event.
type Fields struct {
	ActorRole, CorrelationID, TraceID string
	BookingID, ShowID, UserID         string
	PaymentID, RefundID, HoldID       string
}

// Extract reads the search columns of an event.
func Extract(env events.Envelope) Fields {
	var payload map[string]any
	_ = json.Unmarshal(env.Payload, &payload) // no object payload, no payload fields
	str := func(key string) string {
		s, _ := payload[key].(string)
		return s
	}
	f := Fields{
		ActorRole: env.Actor.Role, CorrelationID: env.CorrelationID, TraceID: env.TraceID,
		BookingID: str("bookingId"), ShowID: str("showId"), UserID: str("userId"),
		PaymentID: str("paymentId"), RefundID: str("refundId"), HoldID: str("holdId"),
	}
	if env.Actor.Role == "customer" {
		f.UserID = env.Actor.ID
	}
	// The aggregate of a seat event is the show, of a booking event the booking.
	if f.ShowID == "" && env.Producer == "seat" {
		f.ShowID = env.AggregateID
	}
	if f.BookingID == "" && env.Producer == "booking" {
		f.BookingID = env.AggregateID
	}
	return f
}
