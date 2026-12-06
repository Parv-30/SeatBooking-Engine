// Package envx builds validated SeatFlow event envelopes.
package envx

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"time"

	"seatflow/libs/events"
	"seatflow/libs/platform/logx"
)

// Actor is the event actor (id and role customer|admin|support|system).
type Actor = events.Actor

// New builds a version-1 envelope, taking traceId/correlationId from ctx
// (generated when absent) and validating it against the envelope schema.
// causationId defaults to the correlationId.
func New(producer, typ, aggregateID string, seq int64, actor Actor, ctx context.Context, payload any) (events.Envelope, error) {
	body, err := json.Marshal(payload)
	if err != nil {
		return events.Envelope{}, fmt.Errorf("marshal payload: %w", err)
	}
	trace, corr := logx.IDs(ctx)
	if trace == "" {
		trace = randHex(16)
	}
	if corr == "" {
		corr = uuid()
	}
	env := events.Envelope{
		EventID:       uuid(),
		Type:          typ,
		Version:       1,
		Producer:      producer,
		OccurredAt:    time.Now().UTC(),
		AggregateID:   aggregateID,
		AggregateSeq:  seq,
		Actor:         actor,
		CorrelationID: corr,
		CausationID:   corr,
		TraceID:       trace,
		Payload:       body,
	}
	raw, err := json.Marshal(env)
	if err != nil {
		return events.Envelope{}, fmt.Errorf("marshal envelope: %w", err)
	}
	if err := events.Validate(raw); err != nil {
		return events.Envelope{}, err
	}
	return env, nil
}

func randHex(n int) string {
	b := make([]byte, n)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

func uuid() string {
	var b [16]byte
	_, _ = rand.Read(b[:])
	b[6] = (b[6] & 0x0f) | 0x40
	b[8] = (b[8] & 0x3f) | 0x80
	h := hex.EncodeToString(b[:])
	return h[0:8] + "-" + h[8:12] + "-" + h[12:16] + "-" + h[16:20] + "-" + h[20:]
}
