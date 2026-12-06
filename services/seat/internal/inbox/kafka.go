package inbox

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"math/rand"
	"time"

	"github.com/twmb/franz-go/pkg/kgo"

	"seatflow/libs/events"
)

// postCommitAlertAttempts is how many ErrPostCommit redeliveries of one record
// are tolerated quietly before an Error-level log is emitted (once per record).
const postCommitAlertAttempts = 10

// Handler processes one raw event. It must be idempotent: every handler in this
// package deduplicates on eventId through Do.
type Handler func(ctx context.Context, msg []byte) error

// ConsumerConfig configures RunConsumer.
type ConsumerConfig struct {
	Brokers []string
	Group   string // also names the dead-letter topic: <Group>.dlq
	Topics  []string
	Handle  Handler
	Log     *slog.Logger

	Attempts    int           // handler attempts before dead-lettering (default 3)
	BackoffBase time.Duration // first retry delay (default 200ms), doubled each attempt, with jitter
	BackoffMax  time.Duration // retry delay cap (default 5s)
	OpTimeout   time.Duration // bound on commit and DLQ produce calls (default 10s)
}

func (c *ConsumerConfig) defaults() {
	if c.Attempts <= 0 {
		c.Attempts = 3
	}
	if c.BackoffBase <= 0 {
		c.BackoffBase = 200 * time.Millisecond
	}
	if c.BackoffMax <= 0 {
		c.BackoffMax = 5 * time.Second
	}
	if c.OpTimeout <= 0 {
		c.OpTimeout = 10 * time.Second
	}
	if c.Log == nil {
		c.Log = slog.Default()
	}
}

// RunConsumer consumes Topics in consumer group Group until ctx is cancelled.
//
// Offsets are committed manually, per record, only after the record is fully
// handled:
//   - success: commit.
//   - ErrPostCommit (state committed, Redis follow-up failed): the record is NOT
//     committed and is redelivered to the handler with backoff until it
//     succeeds or ctx ends (a restart then redelivers it from the broker).
//     Retrying is safe because handlers are idempotent. These attempts do not
//     count toward Attempts and never dead-letter: the state is already correct.
//   - any other error: Attempts tries with exponential backoff and jitter, then
//     the record is produced to <Group>.dlq with its headers (incl. the original
//     eventId) and the offset is committed. A failed DLQ produce is retried
//     forever instead of losing the message.
//
// Records of one partition are handled strictly in order.
func RunConsumer(ctx context.Context, cfg ConsumerConfig) error {
	cfg.defaults()
	if cfg.Handle == nil || cfg.Group == "" || len(cfg.Topics) == 0 || len(cfg.Brokers) == 0 {
		return errors.New("inbox: RunConsumer needs brokers, group, topics and a handler")
	}
	cl, err := kgo.NewClient(
		kgo.SeedBrokers(cfg.Brokers...),
		kgo.ConsumerGroup(cfg.Group),
		kgo.ConsumeTopics(cfg.Topics...),
		kgo.ConsumeResetOffset(kgo.NewOffset().AtStart()),
		kgo.DisableAutoCommit(),
		kgo.RecordDeliveryTimeout(cfg.OpTimeout),
	)
	if err != nil {
		return fmt.Errorf("inbox: kafka client: %w", err)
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
	cfg ConsumerConfig
	cl  *kgo.Client
}

func (c *consumer) process(ctx context.Context, r *kgo.Record) {
	log := c.cfg.Log.With("topic", r.Topic, "partition", r.Partition, "offset", r.Offset, "eventId", eventIDOf(r))
	failures, postCommit := 0, 0
	for {
		err := c.cfg.Handle(ctx, r.Value)
		if err == nil {
			break
		}
		if ctx.Err() != nil {
			return // shutting down: leave uncommitted, the broker redelivers
		}
		if errors.Is(err, ErrPostCommit) {
			postCommit++
			log.Warn("handler committed but follow-up failed; redelivering", "error", err.Error(), "attempt", postCommit)
			if postCommit == postCommitAlertAttempts {
				log.Error("post-commit follow-up keeps failing; partition is stalled on this record",
					"error", err.Error(), "attempts", postCommit)
			}
			if !wait(ctx, jitter(c.cfg.BackoffBase, c.cfg.BackoffMax, postCommit)) {
				return
			}
			continue
		}
		failures++
		log.Warn("handler failed", "error", err.Error(), "attempt", failures, "of", c.cfg.Attempts)
		if failures < c.cfg.Attempts {
			if !wait(ctx, jitter(c.cfg.BackoffBase, c.cfg.BackoffMax, failures)) {
				return
			}
			continue
		}
		if !c.deadLetter(ctx, r, err, log) {
			return
		}
		break
	}
	c.commit(ctx, r, log)
}

// deadLetter produces r to <group>.dlq; it only gives up when ctx ends.
func (c *consumer) deadLetter(ctx context.Context, r *kgo.Record, cause error, log *slog.Logger) bool {
	headers := append(append([]kgo.RecordHeader(nil), r.Headers...),
		kgo.RecordHeader{Key: "dlq-error", Value: []byte(cause.Error())},
		kgo.RecordHeader{Key: "dlq-source-topic", Value: []byte(r.Topic)},
		kgo.RecordHeader{Key: "dlq-source-partition", Value: []byte(fmt.Sprint(r.Partition))},
		kgo.RecordHeader{Key: "dlq-source-offset", Value: []byte(fmt.Sprint(r.Offset))})
	if !hasHeader(headers, "eventId") {
		if id := eventIDOf(r); id != "" {
			headers = append(headers, kgo.RecordHeader{Key: "eventId", Value: []byte(id)})
		}
	}
	dlqTopic := c.cfg.Group + ".dlq"
	for attempt := 1; ; attempt++ {
		// A fresh record per attempt: franz-go measures the delivery timeout
		// from the record's creation, so a reused record fails instantly.
		dlq := &kgo.Record{Topic: dlqTopic, Key: r.Key, Value: r.Value, Headers: headers}
		pctx, cancel := context.WithTimeout(ctx, c.cfg.OpTimeout)
		err := c.cl.ProduceSync(pctx, dlq).FirstErr()
		cancel()
		if err == nil {
			log.Error("event dead-lettered", "dlq", dlqTopic, "error", cause.Error())
			return true
		}
		if attempt == 1 || attempt%10 == 0 {
			log.Error("dead-letter produce failed", "dlq", dlqTopic, "error", err.Error(), "attempt", attempt)
		}
		if !wait(ctx, jitter(c.cfg.BackoffBase, c.cfg.BackoffMax, attempt)) {
			return false
		}
	}
}

func (c *consumer) commit(ctx context.Context, r *kgo.Record, log *slog.Logger) {
	cctx, cancel := context.WithTimeout(ctx, c.cfg.OpTimeout)
	defer cancel()
	if err := c.cl.CommitRecords(cctx, r); err != nil {
		// Not fatal: the record is redelivered and deduplicated by the handler.
		log.Warn("offset commit failed", "error", err.Error())
	}
}

// eventIDOf returns the eventId header, falling back to the envelope body.
func eventIDOf(r *kgo.Record) string {
	for _, h := range r.Headers {
		if h.Key == "eventId" {
			return string(h.Value)
		}
	}
	if env, err := events.Parse(r.Value); err == nil {
		return env.EventID
	}
	return ""
}

func hasHeader(hs []kgo.RecordHeader, key string) bool {
	for _, h := range hs {
		if h.Key == key {
			return true
		}
	}
	return false
}

func jitter(base, max time.Duration, attempt int) time.Duration {
	d := base
	for i := 1; i < attempt && d < max; i++ {
		d *= 2
	}
	if d > max {
		d = max
	}
	return d/2 + time.Duration(rand.Int63n(int64(d/2)+1))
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
