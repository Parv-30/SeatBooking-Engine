//go:build integration

package inbox_test

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"os"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/twmb/franz-go/pkg/kadm"
	"github.com/twmb/franz-go/pkg/kgo"

	"seatflow/libs/platform/envx"
	"seatflow/services/seat/internal/inbox"
)

func brokers() []string {
	if v := os.Getenv("KAFKA_BROKERS"); v != "" {
		return strings.Split(v, ",")
	}
	return []string{"localhost:9092"}
}

func mkTopics(t *testing.T, names ...string) {
	t.Helper()
	cl, err := kgo.NewClient(kgo.SeedBrokers(brokers()...))
	if err != nil {
		t.Fatal(err)
	}
	defer cl.Close()
	adm := kadm.NewClient(cl)
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	for _, n := range names {
		if _, err := adm.CreateTopic(ctx, 1, 1, nil, n); err != nil {
			t.Fatalf("create %s: %v", n, err)
		}
	}
	t.Cleanup(func() {
		c, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		_, _ = adm.DeleteTopics(c, names...)
	})
}

func produce(t *testing.T, topic string, bodies ...[]byte) {
	t.Helper()
	cl, err := kgo.NewClient(kgo.SeedBrokers(brokers()...))
	if err != nil {
		t.Fatal(err)
	}
	defer cl.Close()
	for _, b := range bodies {
		var env struct {
			EventID string `json:"eventId"`
		}
		_ = json.Unmarshal(b, &env)
		id := env.EventID
		r := &kgo.Record{Topic: topic, Key: []byte("show-k"), Value: b}
		if id != "" {
			r.Headers = []kgo.RecordHeader{{Key: "eventId", Value: []byte(id)}}
		}
		if err := cl.ProduceSync(context.Background(), r).FirstErr(); err != nil {
			t.Fatal(err)
		}
	}
}

func kenvelope(t *testing.T) (id string, raw []byte) {
	t.Helper()
	env, err := envx.New("catalog", "ShowCancelled", "show-k", 1, envx.Actor{ID: "u", Role: "admin"}, context.Background(),
		map[string]any{"showId": "show-k", "showVersion": 2, "reason": "x"})
	if err != nil {
		t.Fatal(err)
	}
	return env.EventID, mustJSON(t, env)
}

func runConsumer(t *testing.T, group, topic string, h inbox.Handler) {
	t.Helper()
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() {
		defer close(done)
		_ = inbox.RunConsumer(ctx, inbox.ConsumerConfig{Brokers: brokers(), Group: group, Topics: []string{topic}, Handle: h,
			Log: slog.New(slog.NewTextHandler(io.Discard, nil)), BackoffBase: 10 * time.Millisecond, BackoffMax: 50 * time.Millisecond})
	}()
	t.Cleanup(func() { cancel(); <-done })
}

func uniq(p string) string { return p + "-" + strings.ReplaceAll(uuid.NewString(), "-", "")[:12] }

func waitFor(t *testing.T, what string, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(30 * time.Second)
	for time.Now().Before(deadline) {
		if cond() {
			return
		}
		time.Sleep(50 * time.Millisecond)
	}
	t.Fatalf("timed out waiting for %s", what)
}

func TestPoisonMessageLandsOnDLQWithOriginalEventID(t *testing.T) {
	topic, group := uniq("poison"), uniq("grp")
	mkTopics(t, topic, group+".dlq")
	id, raw := kenvelope(t)
	produce(t, topic, raw)

	var mu sync.Mutex
	calls := 0
	runConsumer(t, group, topic, func(context.Context, []byte) error {
		mu.Lock()
		calls++
		mu.Unlock()
		return errors.New("poison")
	})

	cl, err := kgo.NewClient(kgo.SeedBrokers(brokers()...), kgo.ConsumeTopics(group+".dlq"),
		kgo.ConsumeResetOffset(kgo.NewOffset().AtStart()))
	if err != nil {
		t.Fatal(err)
	}
	defer cl.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	var got *kgo.Record
	for got == nil && ctx.Err() == nil {
		cl.PollFetches(ctx).EachRecord(func(r *kgo.Record) { got = r })
	}
	if got == nil {
		t.Fatal("nothing on the DLQ")
	}
	var hid string
	for _, h := range got.Headers {
		if h.Key == "eventId" {
			hid = string(h.Value)
		}
	}
	if hid != id || string(got.Value) != string(raw) {
		t.Fatalf("DLQ record eventId=%q (want %q), body preserved=%v", hid, id, string(got.Value) == string(raw))
	}
	mu.Lock()
	defer mu.Unlock()
	if calls != 3 {
		t.Fatalf("handler called %d times, want 3 attempts", calls)
	}
}

// ErrPostCommit is redelivered (not committed, not dead-lettered) until it heals.
func TestPostCommitErrorIsRedeliveredNotDeadLettered(t *testing.T) {
	topic, group := uniq("postcommit"), uniq("grp")
	mkTopics(t, topic, group+".dlq")
	_, raw := kenvelope(t)
	produce(t, topic, raw)

	var mu sync.Mutex
	calls := 0
	runConsumer(t, group, topic, func(context.Context, []byte) error {
		mu.Lock()
		defer mu.Unlock()
		calls++
		if calls <= 5 { // more than the 3 normal attempts
			return fmt.Errorf("%w: redis down", inbox.ErrPostCommit)
		}
		return nil
	})
	waitFor(t, "handler success after redelivery", func() bool { mu.Lock(); defer mu.Unlock(); return calls >= 6 })

	// Nothing may be on the DLQ.
	cl, _ := kgo.NewClient(kgo.SeedBrokers(brokers()...), kgo.ConsumeTopics(group+".dlq"),
		kgo.ConsumeResetOffset(kgo.NewOffset().AtStart()))
	defer cl.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	n := 0
	for ctx.Err() == nil {
		cl.PollFetches(ctx).EachRecord(func(*kgo.Record) { n++ })
	}
	if n != 0 {
		t.Fatalf("%d records on the DLQ, want 0", n)
	}
}

// committedOffset returns the group's committed offset for partition 0 of topic.
func committedOffset(t *testing.T, group, topic string) (int64, bool) {
	t.Helper()
	cl, err := kgo.NewClient(kgo.SeedBrokers(brokers()...))
	if err != nil {
		t.Fatal(err)
	}
	defer cl.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	offs, err := kadm.NewClient(cl).FetchOffsets(ctx, group)
	if err != nil {
		return 0, false
	}
	o, ok := offs.Lookup(topic, 0)
	if !ok || o.Err != nil || o.At < 0 {
		return 0, false
	}
	return o.At, true
}

func startConsumer(t *testing.T, group, topic string, opTimeout time.Duration, h inbox.Handler) {
	t.Helper()
	startConsumerLog(t, group, topic, opTimeout, h, slog.New(slog.NewTextHandler(io.Discard, nil)))
}

// syncBuf is a goroutine-safe log sink the tests can poll.
type syncBuf struct {
	mu sync.Mutex
	b  strings.Builder
}

func (s *syncBuf) Write(p []byte) (int, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.b.Write(p)
}

func (s *syncBuf) contains(sub string) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	return strings.Contains(s.b.String(), sub)
}

func startConsumerLog(t *testing.T, group, topic string, opTimeout time.Duration, h inbox.Handler, log *slog.Logger) {
	t.Helper()
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() {
		defer close(done)
		_ = inbox.RunConsumer(ctx, inbox.ConsumerConfig{Brokers: brokers(), Group: group, Topics: []string{topic}, Handle: h,
			Log: log, BackoffBase: 10 * time.Millisecond, BackoffMax: 50 * time.Millisecond,
			OpTimeout: opTimeout})
	}()
	t.Cleanup(func() { cancel(); <-done })
}

// A success is committed (polled via the group's committed offset, no sleeps);
// a transient failure is retried first.
func TestSuccessCommitsAndTransientFailureRetries(t *testing.T) {
	topic, group := uniq("ok"), uniq("grp")
	mkTopics(t, topic, group+".dlq")
	_, raw := kenvelope(t)
	produce(t, topic, raw)

	var mu sync.Mutex
	calls := 0
	startConsumer(t, group, topic, 0, func(context.Context, []byte) error {
		mu.Lock()
		defer mu.Unlock()
		calls++
		if calls == 1 {
			return errors.New("transient")
		}
		return nil
	})
	waitFor(t, "offset 1 committed after the retry", func() bool {
		off, ok := committedOffset(t, group, topic)
		return ok && off == 1
	})
	mu.Lock()
	defer mu.Unlock()
	if calls != 2 {
		t.Fatalf("handler called %d times, want 2", calls)
	}
}

// A failed DLQ produce must NOT commit the offset (the message would be lost);
// once the DLQ topic exists the message is dead-lettered and then committed.
func TestDLQProduceFailureDoesNotCommit(t *testing.T) {
	topic, group := uniq("dlqfail"), uniq("grp")
	mkTopics(t, topic) // the DLQ topic is deliberately missing (auto-create is off)
	id, raw := kenvelope(t)
	produce(t, topic, raw)
	logs := &syncBuf{}
	startConsumerLog(t, group, topic, time.Second, func(context.Context, []byte) error { return errors.New("poison") },
		slog.New(slog.NewTextHandler(logs, nil)))

	// The consumer logs the first failed DLQ produce; poll for that instead of
	// sleeping a fixed time, then assert nothing was committed.
	waitFor(t, "the first failed DLQ produce", func() bool { return logs.contains("dead-letter produce failed") })
	if off, ok := committedOffset(t, group, topic); ok {
		t.Fatalf("offset %d committed although the DLQ produce failed", off)
	}
	mkTopics(t, group+".dlq")
	waitFor(t, "offset committed after the DLQ became available", func() bool {
		off, ok := committedOffset(t, group, topic)
		return ok && off == 1
	})
	cl, _ := kgo.NewClient(kgo.SeedBrokers(brokers()...), kgo.ConsumeTopics(group+".dlq"),
		kgo.ConsumeResetOffset(kgo.NewOffset().AtStart()))
	defer cl.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	var got *kgo.Record
	for got == nil && ctx.Err() == nil {
		cl.PollFetches(ctx).EachRecord(func(r *kgo.Record) { got = r })
	}
	if got == nil || string(got.Value) != string(raw) {
		t.Fatalf("message missing from the DLQ (eventId %s)", id)
	}
}

func mustJSON(t *testing.T, v any) []byte {
	t.Helper()
	b, err := json.Marshal(v)
	if err != nil {
		t.Fatal(err)
	}
	return b
}
