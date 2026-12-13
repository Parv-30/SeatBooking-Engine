//go:build integration

package store_test

import (
	"context"
	"errors"
	"strings"
	"sync"
	"testing"

	"seatflow/libs/events"
	"seatflow/services/audit/internal/store"
	"seatflow/services/audit/internal/verify"
)

func TestSearchesFormAVerifiableChainWithoutPersonalData(t *testing.T) {
	s, pool, ctx := setup(t)
	admin := events.Actor{ID: "admin-1", Role: "admin"}
	for _, a := range []store.Access{
		{Action: "SEARCH", Filter: "userId", Value: "3f2a1c9e-1111-2222-3333-444455556666", Limit: 50, Result: "OK", Rows: 7},
		{Action: "TIMELINE", Filter: "bookingId", Value: "b1", Result: "OK", Rows: 7},
	} {
		if err := s.Record(ctx, admin, a); err != nil {
			t.Fatal(err)
		}
	}
	var n, seq, withBooking int
	var body string
	if err := pool.QueryRow(ctx, `SELECT count(*), max(sequence_number), count(booking_id), string_agg(canonical_payload, '')
		FROM audit_event WHERE producer = 'audit-service' AND aggregate_id = 'admin-api' AND kind = 'EVENT'`).
		Scan(&n, &seq, &withBooking, &body); err != nil {
		t.Fatal(err)
	}
	if n != 2 || seq != 2 || withBooking != 0 || strings.Contains(body, "444455556666") || !strings.Contains(body, `"value":"b1"`) {
		t.Fatalf("n=%d seq=%d withBooking=%d body=%s", n, seq, withBooking, body)
	}
	if breaks, err := verify.Chains(ctx, pool); err != nil || len(breaks) != 0 {
		t.Fatalf("verify: %v %v", breaks, err)
	}
}

// Searches happen at the same time; they still make one unbroken chain.
func TestConcurrentSearchesShareOneChain(t *testing.T) {
	s, pool, ctx := setup(t)
	var wg sync.WaitGroup
	for range 8 {
		wg.Add(1)
		go func() {
			defer wg.Done()
			if err := s.Record(ctx, events.Actor{ID: "c", Role: "customer"},
				store.Access{Action: "SEARCH", Filter: "showId", Value: "s1", Result: "FORBIDDEN"}); err != nil {
				t.Error(err)
			}
		}()
	}
	wg.Wait()
	var n, seq int
	if err := pool.QueryRow(ctx, `SELECT count(*), max(sequence_number) FROM audit_event WHERE kind = 'EVENT'`).
		Scan(&n, &seq); err != nil {
		t.Fatal(err)
	}
	if n != 8 || seq != 8 {
		t.Fatalf("n=%d seq=%d", n, seq)
	}
	if breaks, err := verify.Chains(ctx, pool); err != nil || len(breaks) != 0 {
		t.Fatalf("verify: %v %v", breaks, err)
	}
}

func TestRecordFailsWhenItCannotCommit(t *testing.T) {
	s, pool, _ := setup(t)
	pool.Close()
	if err := s.Record(context.Background(), events.Actor{ID: "a", Role: "admin"},
		store.Access{Action: "SEARCH", Result: "OK"}); err == nil {
		t.Fatal("no error")
	}
}

// Only the service writes its access chain: nothing from Kafka may join or stall it.
func TestEventsCannotClaimTheAccessChain(t *testing.T) {
	s, _, ctx := setup(t)
	_, err := s.Receive(ctx, consumer, "admin.actions", ev("audit-service", "admin-api", 1))
	if !errors.Is(err, store.ErrInvalid) {
		t.Fatalf("got %v", err)
	}
}
