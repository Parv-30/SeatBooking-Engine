// Package events holds the SeatFlow event envelope contract and its Go binding.
package events

import (
	"encoding/json"
	"fmt"
	"time"
)

// Actor identifies who caused an event. Role is one of customer, admin, support, system.
type Actor struct {
	ID   string `json:"id"`
	Role string `json:"role"`
}

// Envelope is the versioned wrapper carried by every Kafka event.
type Envelope struct {
	EventID       string          `json:"eventId"`
	Type          string          `json:"type"`
	Version       int             `json:"version"`
	Producer      string          `json:"producer"`
	OccurredAt    time.Time       `json:"occurredAt"`
	AggregateID   string          `json:"aggregateId"`
	AggregateSeq  int64           `json:"aggregateSeq"`
	Actor         Actor           `json:"actor"`
	CorrelationID string          `json:"correlationId"`
	CausationID   string          `json:"causationId"`
	TraceID       string          `json:"traceId"`
	Payload       json.RawMessage `json:"payload"`
}

// Parse validates raw against the envelope schema and decodes it.
func Parse(raw []byte) (Envelope, error) {
	if err := Validate(raw); err != nil {
		return Envelope{}, err
	}
	var env Envelope
	if err := json.Unmarshal(raw, &env); err != nil {
		return Envelope{}, fmt.Errorf("decode envelope: %w", err)
	}
	return env, nil
}
