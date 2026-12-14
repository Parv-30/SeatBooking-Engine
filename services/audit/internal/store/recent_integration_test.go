//go:build integration

package store_test

import (
	"encoding/json"
	"slices"
	"testing"
	"time"

	"github.com/google/uuid"

	"seatflow/libs/events"
	"seatflow/services/audit/internal/store"
)

func TestRecentActivity(t *testing.T) {
	s, ids := seedTrail(t)
	more := []seeded{
		{"booking", "b2", 1, "BookingCreated", "u2", "customer", "c6", map[string]string{"bookingId": "b2", "showId": "s2"}},
		{"booking", "b3", 1, "BookingCreated", "u1", "customer", "c7", map[string]string{"bookingId": "b3", "showId": "s2"}},
		{"payment-service", "b3", 1, "AdminViewed", "a1", "admin", "c8", map[string]string{"targetId": "b3"}},
	}
	for i, e := range more {
		id := uuid.NewString()
		ids = append(ids, id)
		payload, _ := json.Marshal(e.payload)
		raw, _ := json.Marshal(events.Envelope{
			EventID: id, Type: e.typ, Version: 1, Producer: e.producer,
			OccurredAt: time.Date(2026, 12, 13, 11, i, 0, 0, time.UTC), AggregateID: e.agg, AggregateSeq: e.seq,
			Actor: events.Actor{ID: e.actorID, Role: e.role}, CorrelationID: e.corr, CausationID: e.corr,
			TraceID: "t1", Payload: payload,
		})
		receive(t, s, t.Context(), "booking.events", raw)
	}
	// The admin API's own rows are no activity to pick from.
	if err := s.Record(t.Context(), events.Actor{ID: "a1", Role: "admin"}, store.Access{Action: "RECENT", Result: "OK"}); err != nil {
		t.Fatal(err)
	}
	read := func(by string, limit int) []store.Row {
		t.Helper()
		rows, err := s.Recent(t.Context(), by, limit)
		if err != nil {
			t.Fatal(err)
		}
		return rows
	}
	describe := func(rows []store.Row, of func(store.Row) string) []string {
		out := []string{}
		for _, r := range rows {
			out = append(out, of(r))
		}
		return out
	}

	bookings := read("booking", 50)
	if got := numbers(t, ids, bookings); !slices.Equal(got, []int{10, 9, 7}) { // the latest event of each
		t.Fatalf("bookings = %v", got)
	}
	// b1's latest event names no show; the booking's other events do
	if got := describe(bookings, func(r store.Row) string { return r.BookingID + "/" + r.ShowID }); !slices.Equal(got, []string{"b3/s2", "b2/s2", "b1/s1"}) {
		t.Fatalf("bookings = %v", got)
	}
	if got := numbers(t, ids, read("booking", 1)); !slices.Equal(got, []int{10}) {
		t.Fatalf("limit 1 = %v", got)
	}
	if got := describe(read("show", 50), func(r store.Row) string { return r.ShowID }); !slices.Equal(got, []string{"s2", "s1"}) {
		t.Fatalf("shows = %v", got)
	}
	customers := describe(read("customer", 50), func(r store.Row) string { return r.UserID + "/" + r.BookingID + "/" + r.ShowID })
	if !slices.Equal(customers, []string{"u1/b3/s2", "u2/b2/s2"}) {
		t.Fatalf("customers = %v", customers)
	}
	// The first event of each request, the latest active request first; a viewing by an admin is not one.
	requests := numbers(t, ids, read("request", 50))
	if !slices.Equal(requests, []int{10, 9, 8, 4, 6, 2, 1}) {
		t.Fatalf("requests = %v", requests)
	}

	byBooking, err := s.Search(t.Context(), store.Filter{CustomerOfBooking: "b1", Limit: 50})
	if err != nil {
		t.Fatal(err)
	}
	byUser, err := s.Search(t.Context(), store.Filter{UserID: "u1", Limit: 50})
	if err != nil {
		t.Fatal(err)
	}
	if got, want := numbers(t, ids, byBooking), numbers(t, ids, byUser); len(want) == 0 || !slices.Equal(got, want) {
		t.Fatalf("customer of b1 = %v, user u1 = %v", got, want)
	}
	if rows, err := s.Search(t.Context(), store.Filter{CustomerOfBooking: "nothing", Limit: 50}); err != nil || len(rows) != 0 {
		t.Fatalf("unknown booking: %v %v", rows, err)
	}
}
