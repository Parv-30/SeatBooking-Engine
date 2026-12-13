//go:build integration

package store_test

import (
	"context"
	"encoding/json"
	"errors"
	"slices"
	"sync"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"

	"seatflow/libs/events"
	"seatflow/services/audit/internal/chain"
	"seatflow/services/audit/internal/db/dbtest"
	"seatflow/services/audit/internal/store"
)

const consumer = "audit-service"

func setup(t *testing.T) (*store.Store, *pgxpool.Pool, context.Context) {
	t.Helper()
	pool := dbtest.Pool(t)
	ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
	t.Cleanup(cancel)
	return store.New(pool), pool, ctx
}

// ev builds a valid envelope with a fresh eventId.
func ev(producer, agg string, seq int64) []byte {
	payload, _ := json.Marshal(map[string]string{"bookingId": agg})
	raw, _ := json.Marshal(events.Envelope{
		EventID: uuid.NewString(), Type: "BookingCreated", Version: 1, Producer: producer,
		OccurredAt: time.Now().UTC(), AggregateID: agg, AggregateSeq: seq,
		Actor: events.Actor{ID: "u1", Role: "customer"}, CorrelationID: "c1", CausationID: "c1", TraceID: "t1",
		Payload: payload,
	})
	return raw
}

func receive(t *testing.T, s *store.Store, ctx context.Context, topic string, raw []byte) store.Result {
	t.Helper()
	res, err := s.Receive(ctx, consumer, topic, raw)
	if err != nil {
		t.Fatalf("receive: %v", err)
	}
	return res
}

type row struct {
	Index   int64
	Kind    string
	Seq, To int64
}

func event(index, seq int64) row { return row{index, "EVENT", seq, seq} }

// expect compares a chain in chain_index order and checks that its hashes link from Genesis.
func expect(t *testing.T, pool *pgxpool.Pool, producer, agg string, want ...row) {
	t.Helper()
	q, err := pool.Query(context.Background(), `SELECT chain_index, kind, sequence_number, sequence_to,
		previous_hash, event_hash, canonical_payload FROM audit_event
		WHERE producer=$1 AND aggregate_id=$2 ORDER BY chain_index`, producer, agg)
	if err != nil {
		t.Fatal(err)
	}
	var got []row
	var r row
	var prevHash, hash, canon string
	prev := chain.Genesis
	if _, err := pgx.ForEachRow(q, []any{&r.Index, &r.Kind, &r.Seq, &r.To, &prevHash, &hash, &canon}, func() error {
		if prevHash != prev || hash != chain.Hash(prev, []byte(canon)) {
			t.Errorf("chain %s/%s broken at index %d", producer, agg, r.Index)
		}
		prev = hash
		got = append(got, r)
		return nil
	}); err != nil {
		t.Fatal(err)
	}
	if !slices.Equal(got, want) {
		t.Fatalf("chain %s/%s: got %+v want %+v", producer, agg, got, want)
	}
}

func expectAppended(t *testing.T, got []store.Appended, kinds ...chain.Kind) {
	t.Helper()
	gotKinds := make([]chain.Kind, len(got))
	for i, a := range got {
		gotKinds[i] = a.Kind
	}
	if !slices.Equal(gotKinds, kinds) {
		t.Fatalf("appended %+v, want kinds %v", got, kinds)
	}
}

func pending(t *testing.T, s *store.Store, ctx context.Context, want int64) {
	t.Helper()
	got, err := s.Pending(ctx)
	if err != nil || got != want {
		t.Fatalf("pending = %d, %v; want %d", got, err, want)
	}
}

func TestInOrder(t *testing.T) {
	s, pool, ctx := setup(t)
	for seq := int64(1); seq <= 3; seq++ {
		res := receive(t, s, ctx, "booking.events", ev("booking", "b1", seq))
		if res.Duplicate || !slices.Equal(res.Appended, []store.Appended{{Kind: chain.EVENT, Type: "BookingCreated"}}) {
			t.Fatalf("seq %d: %+v", seq, res)
		}
	}
	expect(t, pool, "booking", "b1", event(1, 1), event(2, 2), event(3, 3))
}

func TestOutOfOrderIsBuffered(t *testing.T) {
	s, pool, ctx := setup(t)
	expectAppended(t, receive(t, s, ctx, "booking.events", ev("booking", "b1", 2)).Appended)
	expect(t, pool, "booking", "b1")
	pending(t, s, ctx, 1)
	expectAppended(t, receive(t, s, ctx, "booking.events", ev("booking", "b1", 1)).Appended, chain.EVENT, chain.EVENT)
	expect(t, pool, "booking", "b1", event(1, 1), event(2, 2))
	pending(t, s, ctx, 0)
}

func TestDuplicateEventID(t *testing.T) {
	s, pool, ctx := setup(t)
	raw := ev("booking", "b1", 1)
	receive(t, s, ctx, "booking.events", raw)
	if res := receive(t, s, ctx, "booking.events", raw); !res.Duplicate || len(res.Appended) != 0 {
		t.Fatalf("got %+v", res)
	}
	// another consumer name delivering the same event must not record it twice either
	res, err := s.Receive(ctx, "other", "booking.events", raw)
	if err != nil || !res.Duplicate {
		t.Fatalf("got %+v, %v", res, err)
	}
	expect(t, pool, "booking", "b1", event(1, 1))
}

func TestGapAfterTimeout(t *testing.T) {
	s, pool, ctx := setup(t)
	receive(t, s, ctx, "booking.events", ev("booking", "b1", 1))
	receive(t, s, ctx, "booking.events", ev("booking", "b1", 4))
	gaps, appended, err := s.SweepGaps(ctx, time.Hour)
	if err != nil || gaps != 0 || len(appended) != 0 {
		t.Fatalf("young buffer: %d %+v %v", gaps, appended, err)
	}
	gaps, appended, err = s.SweepGaps(ctx, 0)
	if err != nil || gaps != 1 {
		t.Fatalf("sweep: %d %v", gaps, err)
	}
	expectAppended(t, appended, chain.GAP, chain.EVENT)
	expect(t, pool, "booking", "b1", event(1, 1), row{2, "GAP", 2, 3}, event(3, 4))
	pending(t, s, ctx, 0)
}

func TestLateAfterGap(t *testing.T) {
	s, pool, ctx := setup(t)
	receive(t, s, ctx, "booking.events", ev("booking", "b1", 1))
	receive(t, s, ctx, "booking.events", ev("booking", "b1", 4))
	if _, _, err := s.SweepGaps(ctx, 0); err != nil {
		t.Fatal(err)
	}
	expectAppended(t, receive(t, s, ctx, "booking.events", ev("booking", "b1", 2)).Appended, chain.LATE)
	expect(t, pool, "booking", "b1", event(1, 1), row{2, "GAP", 2, 3}, event(3, 4), row{4, "LATE", 2, 2})
}

func TestConflictSameSeq(t *testing.T) {
	s, pool, ctx := setup(t)
	receive(t, s, ctx, "booking.events", ev("booking", "b1", 1))
	expectAppended(t, receive(t, s, ctx, "booking.events", ev("booking", "b1", 1)).Appended, chain.CONFLICT)
	expect(t, pool, "booking", "b1", event(1, 1), row{2, "CONFLICT", 1, 1})
}

func TestTwoBufferedSameSeq(t *testing.T) {
	s, pool, ctx := setup(t)
	receive(t, s, ctx, "booking.events", ev("booking", "b1", 2))
	receive(t, s, ctx, "booking.events", ev("booking", "b1", 2))
	receive(t, s, ctx, "booking.events", ev("booking", "b1", 1))
	expect(t, pool, "booking", "b1", event(1, 1), event(2, 2), row{3, "CONFLICT", 2, 2})
	pending(t, s, ctx, 0)
}

func TestSameAggregateTwoProducers(t *testing.T) {
	s, pool, ctx := setup(t)
	receive(t, s, ctx, "seat.events", ev("seat", "x", 1))
	receive(t, s, ctx, "catalog.events", ev("catalog", "x", 1))
	expect(t, pool, "seat", "x", event(1, 1))
	expect(t, pool, "catalog", "x", event(1, 1))
}

func TestTwoTopicsOneChain(t *testing.T) {
	s, pool, ctx := setup(t)
	receive(t, s, ctx, "admin.actions", ev("payment-service", "p1", 2))
	receive(t, s, ctx, "payment.events", ev("payment-service", "p1", 1))
	expect(t, pool, "payment-service", "p1", event(1, 1), event(2, 2))
}

func TestConcurrentReceive(t *testing.T) {
	s, pool, ctx := setup(t)
	const n = 50
	work := make(chan []byte, n)
	want := make([]row, 0, n)
	for seq := int64(1); seq <= n; seq++ {
		work <- ev("booking", "b1", seq)
		want = append(want, event(seq, seq))
	}
	close(work)
	var wg sync.WaitGroup
	for range 8 {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for raw := range work {
				if _, err := s.Receive(ctx, consumer, "booking.events", raw); err != nil {
					t.Error(err)
				}
			}
		}()
	}
	wg.Wait()
	expect(t, pool, "booking", "b1", want...)
}

func TestInvalid(t *testing.T) {
	s, pool, ctx := setup(t)
	for name, raw := range map[string][]byte{"not json": []byte("not json"), "aggregateSeq 0": ev("booking", "b1", 0)} {
		if _, err := s.Receive(ctx, consumer, "booking.events", raw); !errors.Is(err, store.ErrInvalid) {
			t.Errorf("%s: got %v, want ErrInvalid", name, err)
		}
	}
	var n int
	if err := pool.QueryRow(ctx, `SELECT (SELECT count(*) FROM processed_event) +
		(SELECT count(*) FROM audit_received) + (SELECT count(*) FROM audit_event)`).Scan(&n); err != nil || n != 0 {
		t.Fatalf("%d rows written, %v", n, err)
	}
}
