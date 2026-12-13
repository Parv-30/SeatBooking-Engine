// Package consume reads the event topics into the audit trail. It differs from the Seat consumer in one
// way: only a message that can never be recorded (store.ErrInvalid) is dead-lettered. Everything else is
// retried until it succeeds, because a dead-lettered event would surface as a GAP for a database blip.
package consume

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"math/rand/v2"
	"time"

	"github.com/twmb/franz-go/pkg/kgo"
	"go.opentelemetry.io/otel/trace"

	"seatflow/libs/platform/tracing"
	"seatflow/services/audit/internal/store"
)

const (
	backoffBase = 200 * time.Millisecond
	backoffMax  = 30 * time.Second
	opTimeout   = 10 * time.Second // one Receive, commit or dead-letter produce
	alertEvery  = 10               // failed attempts per Error log
)

// Config configures Run.
type Config struct {
	Brokers []string
	Group   string // also names the dead-letter topic: <Group>.dlq
	Topics  []string
	// Receive records one message; it must be idempotent.
	Receive      func(ctx context.Context, topic string, raw []byte, headers []kgo.RecordHeader) (store.Result, error)
	OnDeadLetter func() // optional, called once per dead-lettered record
	Log          *slog.Logger
}

// Run consumes Topics in consumer group Group until ctx is cancelled. The offset of a record is committed
// only after it has been recorded or dead-lettered; records of one partition are handled in order.
func Run(ctx context.Context, cfg Config) error {
	if cfg.Receive == nil || cfg.Group == "" || len(cfg.Topics) == 0 || len(cfg.Brokers) == 0 {
		return errors.New("consume: Run needs brokers, group, topics and a receiver")
	}
	if cfg.Log == nil {
		cfg.Log = slog.Default()
	}
	cl, err := kgo.NewClient(
		kgo.SeedBrokers(cfg.Brokers...),
		kgo.ConsumerGroup(cfg.Group),
		kgo.ConsumeTopics(cfg.Topics...),
		kgo.ConsumeResetOffset(kgo.NewOffset().AtStart()),
		kgo.DisableAutoCommit(),
		kgo.RecordDeliveryTimeout(opTimeout),
	)
	if err != nil {
		return fmt.Errorf("consume: kafka client: %w", err)
	}
	defer cl.Close()
	c := &consumer{cfg: cfg, cl: cl}
	for ctx.Err() == nil {
		fetches := cl.PollFetches(ctx)
		if fetches.IsClientClosed() || ctx.Err() != nil {
			break
		}
		fetches.EachError(func(t string, p int32, err error) {
			cfg.Log.Warn("kafka fetch error", "topic", t, "partition", p, "error", err.Error())
		})
		fetches.EachRecord(func(r *kgo.Record) {
			if ctx.Err() == nil {
				c.process(ctx, r)
			}
		})
	}
	return nil
}

type consumer struct {
	cfg Config
	cl  *kgo.Client
}

func (c *consumer) process(ctx context.Context, r *kgo.Record) {
	log := c.cfg.Log.With("topic", r.Topic, "partition", r.Partition, "offset", r.Offset, "eventId", header(r, "eventId"))
	// One span per record, retries included, under the producer's span when the header names one.
	sctx, span := tracing.Start(tracing.Extract(ctx, header(r, "traceparent")), "audit.append", trace.SpanKindConsumer)
	defer span.End()
	for attempt := 1; ; attempt++ {
		rctx, cancel := context.WithTimeout(sctx, opTimeout)
		_, err := c.cfg.Receive(rctx, r.Topic, r.Value, r.Headers)
		cancel()
		if err == nil {
			break
		}
		if ctx.Err() != nil {
			return // shutting down: leave it uncommitted, the broker redelivers
		}
		if errors.Is(err, store.ErrInvalid) {
			if !c.deadLetter(ctx, r, err, log) {
				return
			}
			break
		}
		if attempt%alertEvery == 0 {
			log.Error("event still not recorded; its partition is stalled", "error", err.Error(), "attempts", attempt)
		} else {
			log.Warn("recording failed, retrying", "error", err.Error(), "attempt", attempt)
		}
		if !wait(ctx, backoff(attempt)) {
			return
		}
	}
	cctx, cancel := context.WithTimeout(ctx, opTimeout)
	defer cancel()
	if err := c.cl.CommitRecords(cctx, r); err != nil {
		// Not fatal: the record is redelivered and deduplicated by the receiver.
		log.Warn("offset commit failed", "error", err.Error())
	}
}

// deadLetter produces r to <group>.dlq with its headers; it only gives up when ctx ends.
func (c *consumer) deadLetter(ctx context.Context, r *kgo.Record, cause error, log *slog.Logger) bool {
	headers := append(append([]kgo.RecordHeader(nil), r.Headers...),
		kgo.RecordHeader{Key: "dlq-error", Value: []byte(cause.Error())},
		kgo.RecordHeader{Key: "dlq-source-topic", Value: []byte(r.Topic)},
		kgo.RecordHeader{Key: "dlq-source-partition", Value: []byte(fmt.Sprint(r.Partition))},
		kgo.RecordHeader{Key: "dlq-source-offset", Value: []byte(fmt.Sprint(r.Offset))})
	dlqTopic := c.cfg.Group + ".dlq"
	for attempt := 1; ; attempt++ {
		// A fresh record per attempt: franz-go measures the delivery timeout from the record's creation.
		dlq := &kgo.Record{Topic: dlqTopic, Key: r.Key, Value: r.Value, Headers: headers}
		pctx, cancel := context.WithTimeout(ctx, opTimeout)
		err := c.cl.ProduceSync(pctx, dlq).FirstErr()
		cancel()
		if err == nil {
			log.Error("event dead-lettered", "dlq", dlqTopic, "error", cause.Error())
			if c.cfg.OnDeadLetter != nil {
				c.cfg.OnDeadLetter()
			}
			return true
		}
		if attempt%alertEvery == 1 {
			log.Error("dead-letter produce failed", "dlq", dlqTopic, "error", err.Error(), "attempt", attempt)
		}
		if !wait(ctx, backoff(attempt)) {
			return false
		}
	}
}

func header(r *kgo.Record, key string) string {
	for _, h := range r.Headers {
		if h.Key == key {
			return string(h.Value)
		}
	}
	return ""
}

// backoff doubles from backoffBase up to backoffMax, with jitter.
func backoff(attempt int) time.Duration {
	d := backoffBase
	for i := 1; i < attempt && d < backoffMax; i++ {
		d *= 2
	}
	d = min(d, backoffMax)
	return d/2 + rand.N(d/2+1)
}

func wait(ctx context.Context, d time.Duration) bool {
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-t.C:
		return true
	}
}
