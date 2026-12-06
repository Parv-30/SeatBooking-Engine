package inbox

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"

	"seatflow/libs/events"
	"seatflow/services/seat/internal/layout"
	"seatflow/services/seat/internal/redisgate"
)

// CatalogConsumerName is the consumer-group / inbox consumer name.
const CatalogConsumerName = "seat-service-catalog"

// ErrPostCommit means the Postgres change committed but invalidating Redis did
// not. Redelivery would be deduplicated, so this is NOT retried by the inbox;
// the safety net is that stale holds expire by TTL (5 min) and ReserveSeats
// rejects an outdated showVersion in Postgres.
var ErrPostCommit = errors.New("catalog consumer: committed, redis invalidation failed")

// CatalogConsumer applies catalog.events (ShowUpserted / ShowCancelled).
type CatalogConsumer struct {
	pool   *pgxpool.Pool
	store  *layout.Store
	gate   *redisgate.Gate
	logger func(msg string, kv ...any)
}

// NewCatalogConsumer wires the consumer. logger may be nil.
func NewCatalogConsumer(pool *pgxpool.Pool, store *layout.Store, gate *redisgate.Gate, logger func(string, ...any)) *CatalogConsumer {
	if logger == nil {
		logger = func(string, ...any) {}
	}
	return &CatalogConsumer{pool: pool, store: store, gate: gate, logger: logger}
}

type upsertedPayload struct {
	ShowID        string   `json:"showId"`
	ShowVersion   int64    `json:"showVersion"`
	Status        string   `json:"status"`
	Hot           bool     `json:"hot"`
	LayoutVersion int64    `json:"layoutVersion"`
	SeatIDs       []string `json:"seatIds"`
}

type cancelledPayload struct {
	ShowID      string `json:"showId"`
	ShowVersion int64  `json:"showVersion"`
	Reason      string `json:"reason"`
}

// Handle processes one raw catalog event. Envelope and payload are validated
// against their JSON Schemas first; invalid messages return an error and write
// nothing (the Kafka wrapper routes them to the DLQ). Event types it does not
// own are ignored (nil). The Postgres change is applied under the inbox
// transaction; Redis invalidation runs only afterwards, outside it.
func (c *CatalogConsumer) Handle(ctx context.Context, msg []byte) error {
	env, err := events.Parse(msg)
	if err != nil {
		return fmt.Errorf("catalog consumer: %w", err)
	}
	if env.Type != "ShowUpserted" && env.Type != "ShowCancelled" {
		return nil
	}
	if env.Version != 1 {
		return fmt.Errorf("catalog consumer: unsupported %s version %d", env.Type, env.Version)
	}
	if err := events.ValidatePayload(env.Type, env.Payload); err != nil {
		return fmt.Errorf("catalog consumer: %w", err)
	}
	eventID, err := uuid.Parse(env.EventID)
	if err != nil {
		return fmt.Errorf("catalog consumer: eventId: %w", err)
	}

	var (
		showID  string
		applied bool
		reload  bool
	)
	switch env.Type {
	case "ShowUpserted":
		var p upsertedPayload
		if err := json.Unmarshal(env.Payload, &p); err != nil {
			return fmt.Errorf("catalog consumer: decode: %w", err)
		}
		showID, reload = p.ShowID, true
		snap := layout.ShowSnapshot{ShowID: p.ShowID, ShowVersion: p.ShowVersion, Status: p.Status,
			Hot: p.Hot, LayoutVersion: p.LayoutVersion, SeatIDs: p.SeatIDs}
		_, err = Do(ctx, c.pool, CatalogConsumerName, eventID, func(tx pgx.Tx) error {
			var e error
			applied, e = c.store.Apply(ctx, tx, snap)
			return e
		})
	case "ShowCancelled":
		var p cancelledPayload
		if err := json.Unmarshal(env.Payload, &p); err != nil {
			return fmt.Errorf("catalog consumer: decode: %w", err)
		}
		showID = p.ShowID
		_, err = Do(ctx, c.pool, CatalogConsumerName, eventID, func(tx pgx.Tx) error {
			applied = true
			return c.store.Cancel(ctx, tx, p.ShowID, p.ShowVersion)
		})
	}
	if err != nil {
		return fmt.Errorf("catalog consumer: %w", err)
	}
	if !applied {
		return nil // duplicate eventId, or older showVersion: nothing changed
	}
	return c.invalidate(ctx, showID, reload)
}

// invalidate runs after the Postgres commit: drop the show's holds, then
// replace layout:{S}. Retried a few times with backoff since the DB change can
// no longer be re-driven by redelivery.
func (c *CatalogConsumer) invalidate(ctx context.Context, showID string, reload bool) error {
	var err error
	for attempt := 0; attempt < 3; attempt++ {
		if attempt > 0 {
			select {
			case <-ctx.Done():
				return fmt.Errorf("%w: %v", ErrPostCommit, ctx.Err())
			case <-time.After(time.Duration(50<<attempt) * time.Millisecond):
			}
		}
		if _, err = c.gate.InvalidateHolds(ctx, showID); err != nil {
			continue
		}
		if reload {
			if err = c.store.Reload(ctx, c.gate, showID); err != nil {
				continue
			}
		}
		return nil
	}
	c.logger("catalog invalidation failed", "showId", showID, "error", err.Error())
	return fmt.Errorf("%w: %v", ErrPostCommit, err)
}
