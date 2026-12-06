//go:build integration

package reserve_test

import (
	"bytes"
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"

	"seatflow/libs/events"
	"seatflow/services/seat/internal/reserve"
)

// reserveFor holds and reserves seats for user and returns everything a caller
// (Booking) would know about the reservation.
func (f *fx) reserveFor(user string, seats ...string) (held, string, reserve.Result) {
	f.t.Helper()
	h := f.mustHold(user, seats...)
	bk := newBooking()
	res, err := f.svc.Reserve(context.Background(), f.req(h, bk))
	if err != nil {
		f.t.Fatalf("reserve %v: %v", seats, err)
	}
	return h, bk, res
}

// outboxEvents returns the parsed (schema-validated) outbox events of a type,
// in insert order; typ "" returns all.
func (f *fx) outboxEvents(typ string) []events.Envelope {
	f.t.Helper()
	rows, err := f.pool.Query(context.Background(), `SELECT body FROM outbox ORDER BY id`)
	if err != nil {
		f.t.Fatal(err)
	}
	defer rows.Close()
	var out []events.Envelope
	for rows.Next() {
		var raw []byte
		if err := rows.Scan(&raw); err != nil {
			f.t.Fatal(err)
		}
		env, err := events.Parse(raw)
		if err != nil {
			f.t.Fatalf("outbox row is not a valid envelope: %v\n%s", err, raw)
		}
		if err := events.ValidatePayload(env.Type, env.Payload); err != nil {
			f.t.Fatalf("outbox payload invalid: %v\n%s", err, raw)
		}
		if typ == "" || env.Type == typ {
			out = append(out, env)
		}
	}
	return out
}

func (f *fx) hist(booking, transition string) int64 {
	return f.q1(`SELECT count(*) FROM seat_hold_history WHERE booking_id=$1 AND transition=$2`, booking, transition)
}

func (f *fx) statusOf(seat string) (booking, status string, found bool) {
	f.t.Helper()
	err := f.pool.QueryRow(context.Background(), `SELECT booking_id, status FROM seat_booking WHERE show_id=$1 AND seat_id=$2`, f.show, seat).Scan(&booking, &status)
	return booking, status, err == nil
}

type seatsPayload struct {
	BookingID string          `json:"bookingId"`
	ShowID    string          `json:"showId"`
	Reason    string          `json:"reason"`
	Seats     []reserve.Seat  `json:"seats"`
	Raw       json.RawMessage `json:"-"`
}

func payloadOf(t *testing.T, e events.Envelope) seatsPayload {
	t.Helper()
	var p seatsPayload
	if err := json.Unmarshal(e.Payload, &p); err != nil {
		t.Fatal(err)
	}
	return p
}

// assertGapless checks the show's outbox events carry aggregateSeq 1..N in insert order.
func (f *fx) assertGapless() {
	f.t.Helper()
	for i, e := range f.outboxEvents("") {
		if e.AggregateSeq != int64(i+1) || e.AggregateID != f.show {
			f.t.Fatalf("event %d (%s): aggregateSeq=%d aggregate=%s, want %d/%s", i, e.Type, e.AggregateSeq, e.AggregateID, i+1, f.show)
		}
	}
}

// send performs an authenticated request against the router.
func send(h http.Handler, method, path, bearer string, body any) *httptest.ResponseRecorder {
	var raw []byte
	switch b := body.(type) {
	case string:
		raw = []byte(b)
	case nil:
	default:
		raw, _ = json.Marshal(b)
	}
	r := httptest.NewRequest(method, path, bytes.NewReader(raw))
	if bearer != "" {
		r.Header.Set("Authorization", "Bearer "+bearer)
	}
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, r)
	return rec
}

func (f *fx) newSweeper() *reserve.Sweeper { return reserve.NewSweeper(f.svc, reserve.SweeperConfig{}) }
