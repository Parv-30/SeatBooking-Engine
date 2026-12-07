//go:build integration

package inbox_test

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"sync"
	"testing"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"

	"seatflow/services/seat/internal/db/dbtest"
	"seatflow/services/seat/internal/inbox"
)

type fakeExt struct {
	mu    sync.Mutex
	calls []string
	err   error
}

func (f *fakeExt) ExtendReservation(_ context.Context, id string) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.calls = append(f.calls, id)
	return f.err
}

func flag(t *testing.T, pool *pgxpool.Pool, booking string) (bool, bool) {
	t.Helper()
	var v bool
	err := pool.QueryRow(context.Background(), `SELECT payment_unknown FROM booking_hold_flag WHERE booking_id=$1`, booking).Scan(&v)
	return v, err == nil
}

func bookingEvent(t *testing.T, id uuid.UUID, typ, booking string) []byte {
	t.Helper()
	return envelope(t, id, typ, booking, map[string]any{"bookingId": booking, "showId": "show-1"})
}

func TestBookingConsumerSetsAndClearsTheFlag(t *testing.T) {
	pool := dbtest.Pool(t)
	ext := &fakeExt{}
	c := inbox.NewBookingConsumer(pool, ext)
	ctx := context.Background()

	if err := c.Handle(ctx, bookingEvent(t, uuid.New(), "PaymentUnknown", "bk-1")); err != nil {
		t.Fatal(err)
	}
	if v, ok := flag(t, pool, "bk-1"); !ok || !v {
		t.Fatalf("flag after PaymentUnknown: %v %v", v, ok)
	}
	if len(ext.calls) != 1 || ext.calls[0] != "bk-1" {
		t.Fatalf("redis extension calls %v", ext.calls)
	}
	for _, typ := range []string{"PaymentResolved", "BookingConfirmed", "BookingFailed"} {
		if err := c.Handle(ctx, bookingEvent(t, uuid.New(), "PaymentUnknown", "bk-1")); err != nil {
			t.Fatal(err)
		}
		if err := c.Handle(ctx, bookingEvent(t, uuid.New(), typ, "bk-1")); err != nil {
			t.Fatalf("%s: %v", typ, err)
		}
		if v, ok := flag(t, pool, "bk-1"); ok {
			t.Fatalf("flag row after %s: still present (%v)", typ, v)
		}
	}
	// A resolve for a booking never flagged is harmless and creates no row:
	// clears never grow the table.
	for i := 0; i < 5; i++ {
		for _, typ := range []string{"PaymentResolved", "BookingConfirmed", "BookingFailed"} {
			if err := c.Handle(ctx, bookingEvent(t, uuid.New(), typ, fmt.Sprintf("bk-new-%d", i))); err != nil {
				t.Fatal(err)
			}
		}
	}
	var rowsLeft int
	_ = pool.QueryRow(ctx, `SELECT count(*) FROM booking_hold_flag`).Scan(&rowsLeft)
	if rowsLeft != 0 {
		t.Fatalf("booking_hold_flag holds %d rows after only clears and resolved bookings, want 0", rowsLeft)
	}
}

func TestBookingConsumerDuplicateEventIsANoOp(t *testing.T) {
	pool := dbtest.Pool(t)
	c := inbox.NewBookingConsumer(pool, nil)
	ctx := context.Background()
	unknown, resolved := uuid.New(), uuid.New()
	for _, m := range [][]byte{bookingEvent(t, unknown, "PaymentUnknown", "bk-1"), bookingEvent(t, resolved, "PaymentResolved", "bk-1")} {
		if err := c.Handle(ctx, m); err != nil {
			t.Fatal(err)
		}
	}
	// The duplicate (same eventId) of the OLD PaymentUnknown arrives after the
	// resolve: it must not re-set the flag.
	if err := c.Handle(ctx, bookingEvent(t, unknown, "PaymentUnknown", "bk-1")); err != nil {
		t.Fatal(err)
	}
	if v, _ := flag(t, pool, "bk-1"); v {
		t.Fatal("a duplicate delivery re-applied PaymentUnknown")
	}
	var n int
	_ = pool.QueryRow(ctx, `SELECT count(*) FROM processed_event WHERE consumer=$1`, inbox.BookingConsumerName).Scan(&n)
	if n != 2 {
		t.Fatalf("processed_event rows = %d, want 2", n)
	}
}

func TestBookingConsumerIgnoresAndRejects(t *testing.T) {
	pool := dbtest.Pool(t)
	c := inbox.NewBookingConsumer(pool, nil)
	ctx := context.Background()
	// Unknown types are ignored without an inbox row.
	if err := c.Handle(ctx, envelope(t, uuid.New(), "BookingCreated", "bk-1", map[string]any{"bookingId": "bk-1", "anything": 1})); err != nil {
		t.Fatalf("unknown type: %v", err)
	}
	if err := c.Handle(ctx, envelope(t, uuid.New(), "ShowUpserted", "show-1", map[string]any{})); err != nil {
		t.Fatalf("other topic's type: %v", err)
	}
	var n int
	_ = pool.QueryRow(ctx, `SELECT count(*) FROM processed_event`).Scan(&n)
	if n != 0 {
		t.Fatalf("ignored events wrote %d inbox rows", n)
	}
	// Invalid input errors and writes nothing.
	for name, m := range map[string][]byte{
		"not json":      []byte("nope"),
		"missing id":    envelope(t, uuid.New(), "PaymentUnknown", "bk-1", map[string]any{"showId": "s"}),
		"card in event": envelope(t, uuid.New(), "PaymentUnknown", "bk-1", map[string]any{"bookingId": "bk-1", "cardNumber": "4111"}),
		"bad id":        envelope(t, uuid.New(), "PaymentUnknown", "bk-1", map[string]any{"bookingId": "a b"}),
	} {
		if err := c.Handle(ctx, m); err == nil {
			t.Errorf("%s accepted", name)
		}
	}
	_ = pool.QueryRow(ctx, `SELECT count(*) FROM booking_hold_flag`).Scan(&n)
	if n != 0 {
		t.Fatal("invalid events wrote flags")
	}
}

// A newer Booking may add fields: the event is still processed and sets or
// clears the flag (the booking schemas are open, card fields excluded).
func TestBookingConsumerAcceptsExtraFields(t *testing.T) {
	pool := dbtest.Pool(t)
	c := inbox.NewBookingConsumer(pool, nil)
	ctx := context.Background()
	extended := func(typ string) []byte {
		return envelope(t, uuid.New(), typ, "bk-1", map[string]any{"bookingId": "bk-1", "showId": "show-1", "note": "later field"})
	}
	for _, typ := range []string{"PaymentResolved", "BookingConfirmed", "BookingFailed"} {
		if err := c.Handle(ctx, extended("PaymentUnknown")); err != nil {
			t.Fatalf("PaymentUnknown: %v", err)
		}
		if v, ok := flag(t, pool, "bk-1"); !ok || !v {
			t.Fatalf("flag after extended PaymentUnknown: %v %v", v, ok)
		}
		if err := c.Handle(ctx, extended(typ)); err != nil {
			t.Fatalf("%s: %v", typ, err)
		}
		if _, ok := flag(t, pool, "bk-1"); ok {
			t.Fatalf("flag row still present after extended %s", typ)
		}
	}
}

// Redis extension failing after the commit keeps the flag, reports ErrPostCommit,
// and the redelivery (a duplicate) runs the extension again.
func TestBookingConsumerRedisExtensionRetriesOnRedelivery(t *testing.T) {
	pool := dbtest.Pool(t)
	ext := &fakeExt{err: errors.New("redis down")}
	c := inbox.NewBookingConsumer(pool, ext)
	ctx := context.Background()
	id := uuid.New()
	msg := bookingEvent(t, id, "PaymentUnknown", "bk-1")
	if err := c.Handle(ctx, msg); !errors.Is(err, inbox.ErrPostCommit) {
		t.Fatalf("want ErrPostCommit, got %v", err)
	}
	if v, ok := flag(t, pool, "bk-1"); !ok || !v {
		t.Fatal("flag must be committed even though Redis failed")
	}
	ext.mu.Lock()
	ext.err = nil
	ext.mu.Unlock()
	if err := c.Handle(ctx, msg); err != nil {
		t.Fatalf("redelivery: %v", err)
	}
	if len(ext.calls) != 2 {
		t.Fatalf("extension calls = %d, want 2 (original + redelivery)", len(ext.calls))
	}
}

// Two consumers each process the same eventId once (per-consumer inbox key).
func TestBookingAndCatalogConsumersShareAnEventIDIndependently(t *testing.T) {
	pool := dbtest.Pool(t)
	c := inbox.NewBookingConsumer(pool, nil)
	ctx := context.Background()
	id := uuid.New()
	if err := c.Handle(ctx, bookingEvent(t, id, "PaymentUnknown", "bk-1")); err != nil {
		t.Fatal(err)
	}
	// Another consumer (catalog) with the very same eventId must still run.
	ran := false
	processed, err := inbox.Do(ctx, pool, inbox.CatalogConsumerName, id, func(pgx.Tx) error { ran = true; return nil })
	if err != nil || !processed || !ran {
		t.Fatalf("second consumer skipped: processed=%v ran=%v err=%v", processed, ran, err)
	}
}

// encoding/json matches struct fields without regard to case and lets the last
// key win; the open schemas let such a second key through. Only the exact
// `bookingId`, the one the schema validated, may be used.
func TestBookingConsumerReadsOnlyTheExactBookingIDKey(t *testing.T) {
	pool := dbtest.Pool(t)
	ext := &fakeExt{}
	c := inbox.NewBookingConsumer(pool, ext)
	ctx := context.Background()
	payload := json.RawMessage(`{"bookingId":"bk-1","BookingID":"bk-2","bookingid":"a b"}`)
	if err := c.Handle(ctx, envelope(t, uuid.New(), "PaymentUnknown", "bk-1", payload)); err != nil {
		t.Fatal(err)
	}
	if v, ok := flag(t, pool, "bk-1"); !ok || !v {
		t.Fatalf("flag for the validated bookingId: %v %v", v, ok)
	}
	var n int
	if err := pool.QueryRow(ctx, `SELECT count(*) FROM booking_hold_flag`).Scan(&n); err != nil || n != 1 {
		t.Fatalf("booking_hold_flag rows = %d (%v), want 1", n, err)
	}
	if len(ext.calls) != 1 || ext.calls[0] != "bk-1" {
		t.Fatalf("redis extension calls %v", ext.calls)
	}
}
