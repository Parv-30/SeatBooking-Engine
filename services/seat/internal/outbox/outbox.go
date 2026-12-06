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
package outbox

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"

	"github.com/jackc/pgx/v5"

	"seatflow/libs/events"
)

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
		`INSERT INTO outbox (event_id, topic, key, aggregate_id, aggregate_seq, body) VALUES ($1,$2,$3,$4,$5,$6)`,
		e.EventID, topic, key, e.AggregateID, seq, body); err != nil {
		return fmt.Errorf("outbox: insert: %w", err)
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
