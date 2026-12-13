// Package outbox is the transactional outbox writer (project-rules.md invariant 7):
// events are inserted in the SAME transaction as the business change, never
// published to Kafka from a request handler. A separate relay (Task 10)
// publishes unpublished rows.
//
// aggregateSeq is assigned inside the caller's transaction from the
// aggregate_seq table with INSERT ... ON CONFLICT DO UPDATE ... RETURNING, so
// it is gapless for committed events (a rolled-back transaction rolls the
// counter back with it) and strictly increasing in commit order for one
// aggregate: the row lock taken by the upsert is held until the caller commits,
// so writers of one (producer, aggregate_id) serialize.
//
// Cost: every event of one show serializes on that show's aggregate_seq row
// from the moment Add is called until commit. Callers therefore call Add as
// the LAST statement of their transaction to keep the hold time minimal. This
// is the accepted price of a gapless per-show sequence; for the 10k-VU load
// test it bounds reservations of one hot show to roughly one commit round trip
// each (watch outbox/aggregate_seq lock waits there).
//
// AddBatch is the cheap variant for many events at once (the droppable hold
// events): it validates and marshals everything first, takes each aggregate's
// seq row once for the whole batch (one statement reserving n sequence numbers,
// aggregates in sorted order so concurrent batches cannot deadlock) and writes
// all rows with a single INSERT, so the per-show lock is held for about two
// round trips plus the commit instead of one round trip per event. The envelope
// is unchanged: hold events keep aggregateId = showId, so they stay in the
// show's gapless chain and consumers' ordering assumptions (project-rules.md section
// 5) are untouched; a separate aggregate id was rejected because the audit
// chains are per (producer, aggregateId).
package outbox

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"sort"

	"github.com/jackc/pgx/v5"

	"seatflow/libs/events"
	"seatflow/libs/platform/tracing"
)

// traceparentFor is the value stored in outbox.traceparent: tp when it belongs to the envelope's trace,
// else NULL, so that a relayed header never contradicts the envelope's traceId.
func traceparentFor(tp, traceID string) *string {
	if traceID == "" || len(tp) != 55 || tp[3:35] != traceID {
		return nil
	}
	return &tp
}

// Writer inserts events into the outbox table. It is stateless.
type Writer struct{}

// New returns a Writer.
func New() *Writer { return &Writer{} }

// Add assigns the next aggregateSeq for (e.Producer, e.AggregateID), validates
// the envelope and its payload schema, and inserts it into the outbox inside
// tx. The sequence number in e is overwritten. topic is the Kafka topic and
// key the partition key. Nothing is written if validation fails.
func (w *Writer) Add(ctx context.Context, tx pgx.Tx, e events.Envelope, topic, key string) error {
	switch {
	case topic == "":
		return errors.New("outbox: empty topic")
	case key == "":
		return errors.New("outbox: empty partition key")
	case e.Producer == "" || e.AggregateID == "":
		return errors.New("outbox: envelope needs producer and aggregateId")
	}
	// Validate everything that does not need the sequence first, so a bad event
	// never takes the per-aggregate lock.
	if err := events.ValidatePayload(e.Type, e.Payload); err != nil {
		return fmt.Errorf("outbox: %w", err)
	}
	e.AggregateSeq = 0
	if _, err := marshalValid(e); err != nil {
		return err
	}

	var seq int64
	if err := tx.QueryRow(ctx,
		`INSERT INTO aggregate_seq (producer, aggregate_id, seq) VALUES ($1, $2, 1)
		 ON CONFLICT (producer, aggregate_id) DO UPDATE SET seq = aggregate_seq.seq + 1
		 RETURNING seq`, e.Producer, e.AggregateID).Scan(&seq); err != nil {
		return fmt.Errorf("outbox: allocate seq: %w", err)
	}
	e.AggregateSeq = seq
	body, err := marshalValid(e)
	if err != nil {
		return err
	}
	if _, err := tx.Exec(ctx,
		`INSERT INTO outbox (event_id, topic, key, aggregate_id, aggregate_seq, body, traceparent) VALUES ($1,$2,$3,$4,$5,$6,$7)`,
		e.EventID, topic, key, e.AggregateID, seq, body, traceparentFor(tracing.Traceparent(ctx), e.TraceID)); err != nil {
		return fmt.Errorf("outbox: insert: %w", err)
	}
	return nil
}

// BatchItem is one event of AddBatch.
type BatchItem struct {
	Env        events.Envelope
	Topic, Key string
	// Traceparent of the request that caused the event; the batch writer's own context has none.
	Traceparent string
}

// AddBatch is Add for many events in one transaction; see the package comment.
// Events of one aggregate get consecutive sequence numbers in slice order.
func (w *Writer) AddBatch(ctx context.Context, tx pgx.Tx, items []BatchItem) error {
	if len(items) == 0 {
		return nil
	}
	// Validate everything that does not need a sequence before taking any lock.
	type aggKey struct{ producer, aggregate string }
	counts := map[aggKey]int{}
	for i := range items {
		e := items[i].Env
		switch {
		case items[i].Topic == "":
			return errors.New("outbox: empty topic")
		case items[i].Key == "":
			return errors.New("outbox: empty partition key")
		case e.Producer == "" || e.AggregateID == "":
			return errors.New("outbox: envelope needs producer and aggregateId")
		}
		if err := events.ValidatePayload(e.Type, e.Payload); err != nil {
			return fmt.Errorf("outbox: %w", err)
		}
		e.AggregateSeq = 0
		if _, err := marshalValid(e); err != nil {
			return err
		}
		counts[aggKey{e.Producer, e.AggregateID}]++
	}
	keys := make([]aggKey, 0, len(counts))
	for k := range counts {
		keys = append(keys, k)
	}
	sort.Slice(keys, func(i, j int) bool {
		if keys[i].producer != keys[j].producer {
			return keys[i].producer < keys[j].producer
		}
		return keys[i].aggregate < keys[j].aggregate
	})
	next := map[aggKey]int64{} // next sequence number to hand out
	for _, k := range keys {
		n := int64(counts[k])
		var last int64
		if err := tx.QueryRow(ctx,
			`INSERT INTO aggregate_seq (producer, aggregate_id, seq) VALUES ($1, $2, $3)
			 ON CONFLICT (producer, aggregate_id) DO UPDATE SET seq = aggregate_seq.seq + $3
			 RETURNING seq`, k.producer, k.aggregate, n).Scan(&last); err != nil {
			return fmt.Errorf("outbox: allocate seq: %w", err)
		}
		next[k] = last - n + 1
	}
	ids, topics, evKeys, aggs := make([]string, len(items)), make([]string, len(items)), make([]string, len(items)), make([]string, len(items))
	seqs, bodies := make([]int64, len(items)), make([]string, len(items))
	parents := make([]*string, len(items))
	for i := range items {
		e := items[i].Env
		k := aggKey{e.Producer, e.AggregateID}
		e.AggregateSeq = next[k]
		next[k]++
		body, err := marshalValid(e)
		if err != nil {
			return err // after the locks, but pure CPU on data validated above: not expected
		}
		ids[i], topics[i], evKeys[i], aggs[i], seqs[i], bodies[i] = e.EventID, items[i].Topic, items[i].Key, e.AggregateID, e.AggregateSeq, string(body)
		parents[i] = traceparentFor(items[i].Traceparent, e.TraceID)
	}
	if _, err := tx.Exec(ctx,
		`INSERT INTO outbox (event_id, topic, key, aggregate_id, aggregate_seq, body, traceparent)
		 SELECT i::uuid, t, k, a, s, b::jsonb, p FROM unnest($1::text[], $2::text[], $3::text[], $4::text[], $5::bigint[], $6::text[], $7::text[]) AS u(i, t, k, a, s, b, p)`,
		ids, topics, evKeys, aggs, seqs, bodies, parents); err != nil {
		return fmt.Errorf("outbox: insert batch: %w", err)
	}
	return nil
}

func marshalValid(e events.Envelope) ([]byte, error) {
	raw, err := json.Marshal(e)
	if err != nil {
		return nil, fmt.Errorf("outbox: marshal envelope: %w", err)
	}
	if err := events.Validate(raw); err != nil {
		return nil, fmt.Errorf("outbox: %w", err)
	}
	return raw, nil
}
