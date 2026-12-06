package hold

import (
	"context"
	"fmt"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"

	"seatflow/libs/events"
	"seatflow/libs/platform/envx"
	"seatflow/services/seat/internal/outbox"
)

// eventsTopic carries every seat event; the partition key is the showId.
const (
	eventsTopic    = "seat.events"
	eventsProducer = "seat"
)

// OutboxEvents writes hold events to the transactional outbox.
//
// Holds are Redis-only operations (no Postgres transaction), so each event is
// written in its own short transaction AFTER the Redis success. If the process
// crashes between the Redis success and this commit the event is lost but state
// is not: hold events are informational (they feed the live seat feed);
// reservations and confirmations, which matter, are atomic with their state.
type OutboxEvents struct {
	pool *pgxpool.Pool
	w    *outbox.Writer
}

// NewOutboxEvents returns the outbox-backed Events implementation.
func NewOutboxEvents(pool *pgxpool.Pool, w *outbox.Writer) *OutboxEvents {
	return &OutboxEvents{pool: pool, w: w}
}

func (o *OutboxEvents) write(ctx context.Context, typ, showID, actorID string, payload map[string]any) error {
	env, err := envx.New(eventsProducer, typ, showID, 0, envx.Actor{ID: actorID, Role: "customer"}, ctx, payload)
	if err != nil {
		return fmt.Errorf("hold events: %w", err)
	}
	tx, err := o.pool.Begin(ctx)
	if err != nil {
		return fmt.Errorf("hold events: begin: %w", err)
	}
	defer func() { _ = tx.Rollback(context.WithoutCancel(ctx)) }()
	if err := o.add(ctx, tx, env, showID); err != nil {
		return err
	}
	if err := tx.Commit(ctx); err != nil {
		return fmt.Errorf("hold events: commit: %w", err)
	}
	return nil
}

func (o *OutboxEvents) add(ctx context.Context, tx pgx.Tx, env events.Envelope, showID string) error {
	return o.w.Add(ctx, tx, env, eventsTopic, showID)
}

// SeatHeld implements Events.
func (o *OutboxEvents) SeatHeld(ctx context.Context, e SeatHeld) error {
	return o.write(ctx, "SeatHeld", e.ShowID, e.UserID, map[string]any{
		"showId": e.ShowID, "holdId": e.HoldID, "seatIds": e.SeatIDs, "showVersion": e.ShowVersion,
		"generation": e.Generation, "counter": e.Counter, "expiresAt": e.ExpiresAt.UTC().Format(time.RFC3339Nano),
	})
}

// SeatHoldReleased implements Events.
func (o *OutboxEvents) SeatHoldReleased(ctx context.Context, e SeatHoldReleased) error {
	return o.write(ctx, "SeatHoldReleased", e.ShowID, e.UserID, map[string]any{
		"showId": e.ShowID, "holdId": e.HoldID, "reason": e.Reason, "generation": e.Generation,
	})
}
