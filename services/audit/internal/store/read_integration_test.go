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

type seeded struct {
	producer, agg string
	seq           int64
	typ           string
	actorID, role string
	corr          string
	payload       map[string]string
}

var trail = []seeded{
	{"seat", "s1", 1, "SeatHeld", "u1", "customer", "c1", map[string]string{"holdId": "h1", "showId": "s1"}},
	{"booking", "b1", 1, "BookingCreated", "u1", "customer", "c2", map[string]string{"bookingId": "b1"}},
	{"seat", "s1", 2, "SeatsReserved", "u1", "customer", "c2", map[string]string{"bookingId": "b1", "holdId": "h1"}},
	{"payment-service", "p1", 1, "PaymentInitiated", "payment", "system", "c3", map[string]string{"paymentId": "p1", "bookingId": "b1"}},
	{"payment-service", "p1", 2, "LedgerTransactionPosted", "payment", "system", "c3", map[string]string{}},
	{"payment-service", "p1", 3, "AdminActionFailed", "a1", "admin", "c4", map[string]string{"targetId": "p1"}},
	{"booking", "b1", 2, "BookingConfirmed", "booking", "system", "c3", map[string]string{"bookingId": "b1"}},
	{"seat", "s1", 3, "SeatHeld", "u2", "customer", "c5", map[string]string{"holdId": "h2"}},
}

// seedTrail receives the events one minute apart and returns their eventIds, row 1 first.
func seedTrail(t *testing.T) (*store.Store, []string) {
	t.Helper()
	s, _, ctx := setup(t)
	ids := make([]string, len(trail))
	for i, e := range trail {
		ids[i] = uuid.NewString()
		payload, _ := json.Marshal(e.payload)
		raw, _ := json.Marshal(events.Envelope{
			EventID: ids[i], Type: e.typ, Version: 1, Producer: e.producer,
			OccurredAt: time.Date(2026, 12, 13, 10, i, 0, 0, time.UTC), AggregateID: e.agg, AggregateSeq: e.seq,
			Actor: events.Actor{ID: e.actorID, Role: e.role}, CorrelationID: e.corr, CausationID: e.corr,
			TraceID: "t1", Payload: payload,
		})
		receive(t, s, ctx, "booking.events", raw)
	}
	return s, ids
}

// numbers turns rows into their 1-based position in the trail.
func numbers(t *testing.T, ids []string, rows []store.Row) []int {
	t.Helper()
	out := []int{}
	for _, r := range rows {
		out = append(out, slices.Index(ids, r.EventID)+1)
	}
	return out
}

func TestTimelineFollowsTheBooking(t *testing.T) {
	s, ids := seedTrail(t)
	rows, err := s.Timeline(t.Context(), "b1")
	if err != nil {
		t.Fatal(err)
	}
	if got := numbers(t, ids, rows); !slices.Equal(got, []int{1, 2, 3, 4, 5, 6, 7}) {
		t.Fatalf("timeline = %v", got)
	}
	r := rows[1]
	if r.ID == 0 || r.Producer != "booking" || r.AggregateID != "b1" || r.ChainIndex != 1 || r.Kind != "EVENT" ||
		r.Seq != 1 || r.SeqTo != 1 || r.Type != "BookingCreated" || r.UserID != "u1" || r.BookingID != "b1" ||
		r.ActorRole != "customer" || r.CorrelationID != "c2" || r.TraceID != "t1" || r.Canonical == "" ||
		r.Hash == "" || r.PreviousHash == "" || r.OccurredAt.IsZero() || r.RecordedAt.IsZero() {
		t.Fatalf("row = %+v", r)
	}
}

func TestSearch(t *testing.T) {
	s, ids := seedTrail(t)
	for name, c := range map[string]struct {
		filter store.Filter
		want   []int
	}{
		// u1's own rows, plus everything of the bookings u1 appears in.
		"user":        {store.Filter{UserID: "u1", Limit: 50}, []int{1, 2, 3, 4, 5, 6, 7}},
		"other user":  {store.Filter{UserID: "u2", Limit: 50}, []int{8}},
		"show":        {store.Filter{ShowID: "s1", Limit: 50}, []int{1, 3, 8}},
		"booking":     {store.Filter{BookingID: "b1", Limit: 50}, []int{2, 3, 4, 7}},
		"correlation": {store.Filter{CorrelationID: "c3", Limit: 50}, []int{4, 5, 7}},
		"prefix":      {store.Filter{CorrelationID: "c", Limit: 50}, []int{}},
		"no filter":   {store.Filter{Limit: 50}, nil},
	} {
		rows, err := s.Search(t.Context(), c.filter)
		if c.want == nil { // never the whole trail
			if err == nil {
				t.Errorf("%s: no error", name)
			}
			continue
		}
		if err != nil {
			t.Fatalf("%s: %v", name, err)
		}
		if got := numbers(t, ids, rows); !slices.Equal(got, c.want) {
			t.Errorf("%s = %v, want %v", name, got, c.want)
		}
	}
}

func TestSearchPages(t *testing.T) {
	s, ids := seedTrail(t)
	for _, filter := range []store.Filter{{UserID: "u1"}, {ShowID: "s1"}} {
		all := filter
		all.Limit = 50
		rows, err := s.Search(t.Context(), all)
		if err != nil {
			t.Fatal(err)
		}
		want := numbers(t, ids, rows)
		page := filter
		page.Limit = 2
		got := []int{}
		for {
			rows, err := s.Search(t.Context(), page)
			if err != nil {
				t.Fatal(err)
			}
			if len(rows) == 0 {
				break
			}
			if len(rows) > 2 {
				t.Fatalf("page of %d", len(rows))
			}
			got = append(got, numbers(t, ids, rows)...)
			page.AfterID = rows[len(rows)-1].ID
		}
		if !slices.Equal(got, want) {
			t.Fatalf("%+v: paged %v, want %v", filter, got, want)
		}
	}
}
