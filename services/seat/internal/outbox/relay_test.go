//go:build integration

package outbox

import (
	"context"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/twmb/franz-go/pkg/kadm"
	"github.com/twmb/franz-go/pkg/kgo"

	"seatflow/libs/events"
	"seatflow/libs/platform/envx"
	"seatflow/services/seat/internal/db/dbtest"
	"seatflow/services/seat/internal/inbox"
)

func brokers() []string {
	if v := os.Getenv("KAFKA_BROKERS"); v != "" {
		return strings.Split(v, ",")
	}
	return []string{"localhost:9092"}
}

func quiet() *slog.Logger { return slog.New(slog.NewTextHandler(io.Discard, nil)) }

func newTopic(t *testing.T, parts int32) string {
	t.Helper()
	cl, err := kgo.NewClient(kgo.SeedBrokers(brokers()...))
	if err != nil {
		t.Fatal(err)
	}
	defer cl.Close()
	topic := "test-" + strings.ReplaceAll(uuid.NewString(), "-", "")[:16]
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	if _, err := kadm.NewClient(cl).CreateTopic(ctx, parts, 1, nil, topic); err != nil {
		t.Fatalf("create topic: %v", err)
	}
	t.Cleanup(func() {
		c2, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		_, _ = kadm.NewClient(cl).DeleteTopics(c2, topic)
	})
	return topic
}

func producer(t *testing.T) *kgo.Client {
	t.Helper()
	cl, err := kgo.NewClient(kgo.SeedBrokers(brokers()...), kgo.RequiredAcks(kgo.AllISRAcks()),
		kgo.RecordDeliveryTimeout(10*time.Second))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(cl.Close)
	return cl
}

// addEvents writes n SeatsConfirmed events for the show to topic, each in its own tx.
func addEvents(t *testing.T, pool *pgxpool.Pool, show, topic string, n int) []string {
	t.Helper()
	ctx := context.Background()
	var ids []string
	for i := 0; i < n; i++ {
		env, err := envx.New("seat", "SeatsConfirmed", show, 0, envx.Actor{ID: "seat-service", Role: "system"}, ctx,
			map[string]any{"bookingId": fmt.Sprintf("bk-%d", i), "showId": show,
				"seats": []map[string]any{{"seatId": fmt.Sprintf("A%d", i+1), "ownershipVersion": 1}}})
		if err != nil {
			t.Fatal(err)
		}
		tx, _ := pool.Begin(ctx)
		if err := New().Add(ctx, tx, env, topic, show); err != nil {
			t.Fatal(err)
		}
		if err := tx.Commit(ctx); err != nil {
			t.Fatal(err)
		}
		ids = append(ids, env.EventID)
	}
	return ids
}

// readAll reads topic from the start until want records arrived or the timeout hits.
func readAll(t *testing.T, topic string, want int, timeout time.Duration) []*kgo.Record {
	t.Helper()
	cl, err := kgo.NewClient(kgo.SeedBrokers(brokers()...), kgo.ConsumeTopics(topic),
		kgo.ConsumeResetOffset(kgo.NewOffset().AtStart()))
	if err != nil {
		t.Fatal(err)
	}
	defer cl.Close()
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	var out []*kgo.Record
	for len(out) < want && ctx.Err() == nil {
		cl.PollFetches(ctx).EachRecord(func(r *kgo.Record) { out = append(out, r) })
	}
	return out
}

func header(r *kgo.Record, k string) string {
	for _, h := range r.Headers {
		if h.Key == k {
			return string(h.Value)
		}
	}
	return ""
}

func TestRelayPublishesSchemaValidEnvelopeKeyedByShow(t *testing.T) {
	pool := dbtest.Pool(t)
	topic := newTopic(t, 3)
	ids := addEvents(t, pool, "show-relay-1", topic, 3)
	r := NewRelay(pool, producer(t), RelayConfig{}, quiet())
	if n, err := r.RunOnce(context.Background()); err != nil || n != 3 {
		t.Fatalf("RunOnce = %d, %v", n, err)
	}
	var unpublished int
	_ = pool.QueryRow(context.Background(), `SELECT count(*) FROM outbox WHERE published_at IS NULL`).Scan(&unpublished)
	if unpublished != 0 {
		t.Fatalf("%d rows still unpublished", unpublished)
	}
	recs := readAll(t, topic, 3, 20*time.Second)
	if len(recs) != 3 {
		t.Fatalf("got %d records, want 3", len(recs))
	}
	var lastSeq int64
	part := recs[0].Partition
	for i, rec := range recs {
		env, err := events.Parse(rec.Value)
		if err != nil {
			t.Fatalf("record is not a valid envelope: %v", err)
		}
		if err := events.ValidatePayload(env.Type, env.Payload); err != nil {
			t.Fatal(err)
		}
		if string(rec.Key) != "show-relay-1" || header(rec, "eventId") != env.EventID || env.EventID != ids[i] {
			t.Fatalf("record %d: key=%q eventId header=%q envelope=%q want %q", i, rec.Key, header(rec, "eventId"), env.EventID, ids[i])
		}
		if rec.Partition != part || env.AggregateSeq <= lastSeq {
			t.Fatalf("record %d: partition %d (want %d), seq %d after %d", i, rec.Partition, part, env.AggregateSeq, lastSeq)
		}
		lastSeq = env.AggregateSeq
	}
}

// The relay dies after the broker acked but before published_at is committed:
// the row is delivered again with the same eventId and inbox.Do processes it once.
func TestRelayCrashBeforeMarkRedeliversAndInboxDedupes(t *testing.T) {
	pool := dbtest.Pool(t)
	topic := newTopic(t, 1)
	ids := addEvents(t, pool, "show-relay-2", topic, 2)

	ctx, cancel := context.WithCancel(context.Background())
	crashing := NewRelay(pool, producer(t), RelayConfig{}, quiet())
	crashing.afterProduce = func(context.Context) { cancel() } // "kill" between ack and mark
	if _, err := crashing.RunOnce(ctx); err == nil {
		t.Fatal("expected the crashed relay to fail")
	}
	var unpublished int
	_ = pool.QueryRow(context.Background(), `SELECT count(*) FROM outbox WHERE published_at IS NULL`).Scan(&unpublished)
	if unpublished != 2 {
		t.Fatalf("after the crash %d rows unpublished, want 2", unpublished)
	}

	if n, err := NewRelay(pool, producer(t), RelayConfig{}, quiet()).RunOnce(context.Background()); err != nil || n != 2 {
		t.Fatalf("restarted relay = %d, %v", n, err)
	}
	recs := readAll(t, topic, 4, 20*time.Second)
	if len(recs) != 4 {
		t.Fatalf("got %d records, want 4 (2 events delivered twice)", len(recs))
	}
	seen := map[string]int{}
	var processed int
	for _, rec := range recs {
		id := header(rec, "eventId")
		seen[id]++
		ok, err := inbox.Do(context.Background(), pool, "relay-test", uuid.MustParse(id), func(pgx.Tx) error { return nil })
		if err != nil {
			t.Fatal(err)
		}
		if ok {
			processed++
		}
	}
	for _, id := range ids {
		if seen[id] != 2 {
			t.Fatalf("event %s delivered %d times, want 2", id, seen[id])
		}
	}
	if processed != 2 {
		t.Fatalf("inbox processed %d events, want 2 (each exactly once)", processed)
	}
}

// shuffleFailProducer fails records of one key and returns results in reverse
// (completion-like) order, delegating the rest to the real producer.
type shuffleFailProducer struct {
	real    Producer
	failKey string
}

func (p *shuffleFailProducer) ProduceSync(ctx context.Context, rs ...*kgo.Record) kgo.ProduceResults {
	var ok []*kgo.Record
	var out kgo.ProduceResults
	for _, r := range rs {
		if string(r.Key) == p.failKey {
			out = append(out, kgo.ProduceResult{Record: r, Err: errors.New("injected broker failure")})
		} else {
			ok = append(ok, r)
		}
	}
	out = append(out, p.real.ProduceSync(ctx, ok...)...)
	for i, j := 0, len(out)-1; i < j; i, j = i+1, j-1 {
		out[i], out[j] = out[j], out[i]
	}
	return out
}

// Results arrive out of order and partly failed: exactly the acked rows are
// marked published, the failed rows stay unpublished.
func TestRelayPartialFailureMarksOnlyAckedRows(t *testing.T) {
	pool := dbtest.Pool(t)
	topic := newTopic(t, 3)
	okIDs := map[string]bool{}
	for _, id := range addEvents(t, pool, "show-ok-a", topic, 3) {
		okIDs[id] = true
	}
	badIDs := addEvents(t, pool, "show-bad", topic, 3)
	for _, id := range addEvents(t, pool, "show-ok-b", topic, 2) {
		okIDs[id] = true
	}
	r := NewRelay(pool, &shuffleFailProducer{real: producer(t), failKey: "show-bad"}, RelayConfig{}, quiet())
	n, err := r.RunOnce(context.Background())
	if err == nil || n != 5 {
		t.Fatalf("RunOnce = %d, %v; want 5 marked and an error", n, err)
	}
	rows, err := pool.Query(context.Background(), `SELECT event_id::text, published_at IS NOT NULL FROM outbox`)
	if err != nil {
		t.Fatal(err)
	}
	defer rows.Close()
	bad := map[string]bool{}
	for _, id := range badIDs {
		bad[id] = true
	}
	for rows.Next() {
		var id string
		var published bool
		if err := rows.Scan(&id, &published); err != nil {
			t.Fatal(err)
		}
		if okIDs[id] != published || bad[id] == published {
			t.Fatalf("event %s published=%v (acked=%v failed=%v)", id, published, okIDs[id], bad[id])
		}
	}
	if recs := readAll(t, topic, 5, 15*time.Second); len(recs) != 5 {
		t.Fatalf("topic has %d records, want 5", len(recs))
	}
}

// Relay A holds its batch locked (inside afterProduce) while relay B runs:
// B must publish none of A's rows.
func TestTwoRelaysNeverDeliverSameRowConcurrently(t *testing.T) {
	pool := dbtest.Pool(t)
	topic := newTopic(t, 3)
	const total = 20
	addEvents(t, pool, "show-relay-3", topic, total)

	locked, release := make(chan struct{}), make(chan struct{})
	a := NewRelay(pool, producer(t), RelayConfig{BatchSize: total}, quiet())
	a.afterProduce = func(context.Context) { close(locked); <-release }
	aDone := make(chan error, 1)
	go func() { _, err := a.RunOnce(context.Background()); aDone <- err }()
	<-locked

	b := NewRelay(pool, producer(t), RelayConfig{BatchSize: total}, quiet())
	n, err := b.RunOnce(context.Background())
	if err != nil || n != 0 {
		t.Fatalf("relay B published %d rows (err %v) while A held them locked, want 0", n, err)
	}
	close(release)
	if err := <-aDone; err != nil {
		t.Fatal(err)
	}
	recs := readAll(t, topic, total+3, 3*time.Second)
	counts := map[string]int{}
	for _, rec := range recs {
		counts[header(rec, "eventId")]++
	}
	if len(counts) != total || len(recs) != total {
		t.Fatalf("delivered %d records for %d distinct events, want %d once each", len(recs), len(counts), total)
	}
}

func TestRelaySendsTheStoredTraceparentAsAHeader(t *testing.T) {
	pool := dbtest.Pool(t)
	topic := newTopic(t, 1)
	const tp = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"
	addEvents(t, pool, "show-trace", topic, 2)
	if _, err := pool.Exec(context.Background(), `UPDATE outbox SET traceparent = $1 WHERE aggregate_seq = 1`, tp); err != nil {
		t.Fatal(err)
	}
	if n, err := NewRelay(pool, producer(t), RelayConfig{}, quiet()).RunOnce(context.Background()); err != nil || n != 2 {
		t.Fatalf("RunOnce = %d, %v", n, err)
	}
	recs := readAll(t, topic, 2, 20*time.Second)
	if len(recs) != 2 || header(recs[0], "traceparent") != tp {
		t.Fatalf("records %d, first header %v", len(recs), recs)
	}
	for _, h := range recs[1].Headers {
		if h.Key == "traceparent" {
			t.Fatalf("a row without a traceparent got header %q", h.Value)
		}
	}
}
