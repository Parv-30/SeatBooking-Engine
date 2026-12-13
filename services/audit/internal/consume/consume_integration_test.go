//go:build integration

package consume_test

import (
	"context"
	"errors"
	"fmt"
	"os"
	"slices"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/twmb/franz-go/pkg/kadm"
	"github.com/twmb/franz-go/pkg/kgo"
	"go.opentelemetry.io/otel/trace"

	"seatflow/services/audit/internal/consume"
	"seatflow/services/audit/internal/store"
)

func brokers() []string {
	if v := os.Getenv("KAFKA_BROKERS"); v != "" {
		return strings.Split(v, ",")
	}
	return []string{"localhost:9092"}
}

func client(t *testing.T, opts ...kgo.Opt) *kgo.Client {
	t.Helper()
	cl, err := kgo.NewClient(append([]kgo.Opt{kgo.SeedBrokers(brokers()...)}, opts...)...)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(cl.Close)
	return cl
}

func createTopic(t *testing.T, name string) {
	t.Helper()
	adm := kadm.NewClient(client(t))
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	res, err := adm.CreateTopics(ctx, 1, 1, nil, name)
	if err == nil {
		err = res.Error()
	}
	if err != nil {
		t.Fatalf("create topic %s: %v", name, err)
	}
	t.Cleanup(func() {
		c, cancel := context.WithTimeout(context.Background(), 20*time.Second)
		defer cancel()
		if _, err := adm.DeleteTopics(c, name); err != nil {
			t.Logf("delete topic %s: %v", name, err)
		}
	})
}

func produce(t *testing.T, topic string, values ...string) {
	t.Helper()
	cl := client(t)
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	for _, v := range values {
		r := &kgo.Record{Topic: topic, Value: []byte(v), Headers: []kgo.RecordHeader{{Key: "eventId", Value: []byte(v)}}}
		if err := cl.ProduceSync(ctx, r).FirstErr(); err != nil {
			t.Fatalf("produce: %v", err)
		}
	}
}

func start(t *testing.T, cfg consume.Config) {
	t.Helper()
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() { done <- consume.Run(ctx, cfg) }()
	t.Cleanup(func() {
		cancel()
		select {
		case err := <-done:
			if err != nil {
				t.Errorf("consume.Run: %v", err)
			}
		case <-time.After(20 * time.Second):
			t.Error("consume.Run did not stop")
		}
		// Runs before the topics are deleted (cleanups are last in, first out).
		c, stop := context.WithTimeout(context.Background(), 20*time.Second)
		defer stop()
		if _, err := kadm.NewClient(client(t)).DeleteGroups(c, cfg.Group); err != nil {
			t.Logf("delete group %s: %v", cfg.Group, err)
		}
	})
}

func expect(t *testing.T, seen <-chan string, want ...string) {
	t.Helper()
	for _, w := range want {
		select {
		case got := <-seen:
			if got != w {
				t.Fatalf("received %q, want %q", got, w)
			}
		case <-time.After(60 * time.Second):
			t.Fatalf("timed out waiting for %q", w)
		}
	}
}

// expectRecords reads topic from the start and requires exactly these values, each with the original
// headers and a dlq-error.
func expectRecords(t *testing.T, topic string, want ...string) {
	t.Helper()
	cl := client(t, kgo.ConsumeTopics(topic), kgo.ConsumeResetOffset(kgo.NewOffset().AtStart()))
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	var got []string
	for len(got) < len(want) {
		f := cl.PollFetches(ctx)
		if ctx.Err() != nil {
			t.Fatalf("%s: got %q, want %q", topic, got, want)
		}
		f.EachRecord(func(r *kgo.Record) {
			keys := map[string]bool{}
			for _, h := range r.Headers {
				keys[h.Key] = true
			}
			if !keys["eventId"] || !keys["dlq-error"] {
				t.Errorf("%s: headers %v", topic, r.Headers)
			}
			got = append(got, string(r.Value))
		})
	}
	if !slices.Equal(got, want) {
		t.Fatalf("%s: got %q, want %q", topic, got, want)
	}
}

func TestPoisonGoesToDLQAndTransientErrorsDoNot(t *testing.T) {
	id := uuid.NewString()[:8]
	topic, group := "audit-test-topic-"+id, "audit-test-"+id
	createTopic(t, topic)
	createTopic(t, group+".dlq")
	var calls, dead atomic.Int32
	seen := make(chan string, 8)
	receive := func(_ context.Context, _ string, raw []byte, _ []kgo.RecordHeader) (store.Result, error) {
		switch string(raw) {
		case "poison":
			return store.Result{}, fmt.Errorf("%w: bad", store.ErrInvalid)
		case "flaky":
			if calls.Add(1) < 6 {
				return store.Result{}, errors.New("database down")
			}
		}
		seen <- string(raw)
		return store.Result{}, nil
	}
	start(t, consume.Config{Brokers: brokers(), Group: group, Topics: []string{topic}, Receive: receive,
		OnDeadLetter: func() { dead.Add(1) }})
	produce(t, topic, "poison", "flaky", "after")
	expect(t, seen, "flaky", "after")        // the flaky record was retried 6 times, never dead-lettered
	expectRecords(t, group+".dlq", "poison") // only the invalid one
	if dead.Load() != 1 {
		t.Fatalf("OnDeadLetter called %d times", dead.Load())
	}
}

// The span the producer named in the record header is the parent of the append.
func TestAppendContinuesTheTraceOfTheRecord(t *testing.T) {
	id := uuid.NewString()[:8]
	topic, group := "audit-test-topic-"+id, "audit-test-"+id
	createTopic(t, topic)
	seen := make(chan string, 2)
	receive := func(ctx context.Context, _ string, _ []byte, _ []kgo.RecordHeader) (store.Result, error) {
		sc := trace.SpanContextFromContext(ctx)
		if !sc.IsValid() {
			seen <- ""
		} else {
			seen <- sc.TraceID().String()
		}
		return store.Result{}, nil
	}
	start(t, consume.Config{Brokers: brokers(), Group: group, Topics: []string{topic}, Receive: receive})
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	cl := client(t)
	for _, headers := range [][]kgo.RecordHeader{
		{{Key: "traceparent", Value: []byte("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01")}}, nil,
	} {
		if err := cl.ProduceSync(ctx, &kgo.Record{Topic: topic, Value: []byte("e"), Headers: headers}).FirstErr(); err != nil {
			t.Fatal(err)
		}
	}
	expect(t, seen, "4bf92f3577b34da6a3ce929d0e0e4736", "")
}
