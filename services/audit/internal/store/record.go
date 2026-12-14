package store

import (
	"context"
	"encoding/json"
	"fmt"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"

	"seatflow/libs/events"
	"seatflow/libs/platform/envx"
	"seatflow/services/audit/internal/chain"
)

// The chain of the admin API's own requests. Receive refuses this producer, so only Record writes it.
const (
	accessProducer  = "audit-service"
	accessAggregate = "admin-api"
)

// Access is one request to the admin API.
type Access struct {
	Action  string // SEARCH, TIMELINE or RECENT
	Filter  string // the filter's name
	Value   string // not kept for userId
	Limit   int
	AfterID int64
	Result  string // OK, BAD_REQUEST, FORBIDDEN or ERROR
	Rows    int
}

// Record appends one AuditSearched row to the access chain. The row is an ordinary envelope that is never
// published, so chaining, checkpoints and the verifier apply to it as they are. Its payload keys are not
// bookingId or showId, so it is in no booking timeline and no show search.
func (s *Store) Record(ctx context.Context, actor events.Actor, a Access) error {
	payload := map[string]any{"action": a.Action, "filter": a.Filter, "result": a.Result, "rows": a.Rows,
		"limit": a.Limit, "afterId": a.AfterID}
	if a.Filter != "userId" { // a user id is personal data: only the filter name is kept
		payload["value"] = a.Value
	}
	err := s.inChain(ctx, accessProducer, accessAggregate, func(tx pgx.Tx) error {
		head, err := readHead(ctx, tx, accessProducer, accessAggregate)
		if err != nil {
			return err
		}
		env, err := envx.New(accessProducer, "AuditSearched", accessAggregate, head.next, actor, ctx, payload)
		if err != nil {
			return err
		}
		raw, err := json.Marshal(env)
		if err != nil {
			return err
		}
		canon, err := chain.Canonical(raw)
		if err != nil {
			return err
		}
		id, err := uuid.Parse(env.EventID)
		if err != nil {
			return err
		}
		var appended []Appended
		return appendEvent(ctx, tx, &head, id, canon, &appended)
	})
	if err != nil {
		return fmt.Errorf("audit: record access: %w", err)
	}
	return nil
}
