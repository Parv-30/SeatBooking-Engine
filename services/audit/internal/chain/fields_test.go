package chain_test

import (
	"encoding/json"
	"testing"

	"seatflow/libs/events"
	"seatflow/services/audit/internal/chain"
)

func TestExtract(t *testing.T) {
	env := func(producer, agg, actorID, role, payload string) events.Envelope {
		return events.Envelope{Producer: producer, AggregateID: agg, Actor: events.Actor{ID: actorID, Role: role},
			CorrelationID: "c1", TraceID: "t1", Payload: json.RawMessage(payload)}
	}
	// with fills in the three fields every case shares.
	with := func(role string, f chain.Fields) chain.Fields {
		f.ActorRole, f.CorrelationID, f.TraceID = role, "c1", "t1"
		return f
	}
	cases := []struct {
		name string
		env  events.Envelope
		want chain.Fields
	}{
		{"customer booking event", env("booking", "b1", "u1", "customer", `{"bookingId":"b1","showId":"s1"}`),
			with("customer", chain.Fields{BookingID: "b1", ShowID: "s1", UserID: "u1"})},
		{"booking event without bookingId", env("booking", "b9", "u1", "customer", `{}`),
			with("customer", chain.Fields{BookingID: "b9", UserID: "u1"})},
		{"seat hold", env("seat", "s1", "u1", "customer", `{"showId":"s1","holdId":"h1"}`),
			with("customer", chain.Fields{ShowID: "s1", HoldID: "h1", UserID: "u1"})},
		{"system reservation expiry", env("seat", "s1", "seat-service", "system", `{"bookingId":"b1"}`),
			with("system", chain.Fields{BookingID: "b1", ShowID: "s1"})},
		{"reserve payload user", env("seat", "s1", "seat-service", "system", `{"userId":"u2"}`),
			with("system", chain.Fields{ShowID: "s1", UserID: "u2"})},
		{"seat event without showId", env("seat", "s9", "seat-service", "system", `{}`),
			with("system", chain.Fields{ShowID: "s9"})},
		{"payment event", env("payment-service", "p1", "payment-service", "system", `{"paymentId":"p1","bookingId":"b1","refundId":"r1"}`),
			with("system", chain.Fields{PaymentID: "p1", BookingID: "b1", RefundID: "r1"})},
		{"non-string values are ignored", env("payment-service", "p1", "x", "system", `{"paymentId":7,"bookingId":null}`),
			with("system", chain.Fields{})},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			if got := chain.Extract(c.env); got != c.want {
				t.Fatalf("got %+v want %+v", got, c.want)
			}
		})
	}
}
