// Package inbox implements consumer-side event deduplication (project-rules.md
// invariant 8): the processed_event row and the business change commit or roll
// back together.
package inbox

import (
	"context"
	"fmt"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

// Do runs fn in one transaction together with the processed_event insert.
// Deduplication is per (consumer, eventID): each consumer processes an event
// once. A duplicate eventID for the same consumer returns processed=false, nil and does not run fn. If fn
// fails the whole transaction (including the inbox row) rolls back so a retry
// runs fn again. Concurrent calls with one eventID: the second blocks on the
// first's uncommitted inbox row, then sees the conflict (or inserts, if the
// first rolled back).
func Do(ctx context.Context, pool *pgxpool.Pool, consumer string, eventID uuid.UUID, fn func(tx pgx.Tx) error) (processed bool, err error) {
	tx, err := pool.Begin(ctx)
	if err != nil {
		return false, fmt.Errorf("inbox: begin: %w", err)
	}
	defer func() { _ = tx.Rollback(context.WithoutCancel(ctx)) }()

	tag, err := tx.Exec(ctx,
		`INSERT INTO processed_event (event_id, consumer) VALUES ($1, $2) ON CONFLICT (consumer, event_id) DO NOTHING`,
		eventID, consumer)
	if err != nil {
		return false, fmt.Errorf("inbox: insert: %w", err)
	}
	if tag.RowsAffected() == 0 {
		return false, nil
	}
	if err := fn(tx); err != nil {
		return false, err
	}
	if err := tx.Commit(ctx); err != nil {
		return false, fmt.Errorf("inbox: commit: %w", err)
	}
	return true, nil
}
