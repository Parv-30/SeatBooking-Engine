// Package store appends events to the hash chains, one per (producer, aggregateId).
// It only ever selects and inserts: the audit_app role can do nothing else.
package store

import (
	"context"
	"errors"
	"fmt"
	"strings"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"

	"seatflow/libs/events"
	"seatflow/services/audit/internal/chain"
)

// ErrInvalid means the message can never be recorded, however often it is retried.
var ErrInvalid = errors.New("audit: invalid message")

// Appended is one row added to a chain.
type Appended struct {
	Kind chain.Kind
	Type string
	// Set for a GAP only, so the alert can name the hole.
	Producer, AggregateID string
	From, To              int64
}

// Result says what one message did. No rows and no Duplicate means it is buffered.
type Result struct {
	Duplicate bool
	Appended  []Appended
}

// Store is the audit trail in Postgres.
type Store struct{ pool *pgxpool.Pool }

// New returns a Store on pool.
func New(pool *pgxpool.Pool) *Store { return &Store{pool: pool} }

// Receive records one message: inbox row, buffered copy and every row it unblocks, in one transaction.
func (s *Store) Receive(ctx context.Context, consumer, topic string, raw []byte) (Result, error) {
	env, err := events.Parse(raw)
	if err != nil {
		return Result{}, fmt.Errorf("%w: %v", ErrInvalid, err)
	}
	if env.AggregateSeq < 1 {
		return Result{}, fmt.Errorf("%w: aggregateSeq %d", ErrInvalid, env.AggregateSeq)
	}
	if env.Producer == accessProducer {
		return Result{}, fmt.Errorf("%w: producer %s is reserved", ErrInvalid, accessProducer)
	}
	id, err := uuid.Parse(env.EventID)
	if err != nil {
		return Result{}, fmt.Errorf("%w: eventId", ErrInvalid)
	}
	if err := storable(env); err != nil {
		return Result{}, fmt.Errorf("%w: %v", ErrInvalid, err)
	}
	canon, err := chain.Canonical(raw)
	if err != nil {
		return Result{}, fmt.Errorf("%w: %v", ErrInvalid, err)
	}
	var res Result
	err = s.inChain(ctx, env.Producer, env.AggregateID, func(tx pgx.Tx) error {
		tag, err := tx.Exec(ctx, `INSERT INTO processed_event (consumer, event_id) VALUES ($1,$2)
			ON CONFLICT (consumer, event_id) DO NOTHING`, consumer, id)
		if err != nil {
			return err
		}
		if tag.RowsAffected() == 0 {
			res.Duplicate = true
			return nil
		}
		tag, err = tx.Exec(ctx, `INSERT INTO audit_received
			(event_id, producer, aggregate_id, aggregate_seq, topic, canonical) VALUES ($1,$2,$3,$4,$5,$6)
			ON CONFLICT (event_id) DO NOTHING`,
			id, env.Producer, env.AggregateID, env.AggregateSeq, topic, string(canon))
		if err != nil {
			return err
		}
		if tag.RowsAffected() == 0 { // already received under another consumer name
			res.Duplicate = true
			return nil
		}
		head, err := readHead(ctx, tx, env.Producer, env.AggregateID)
		if err != nil {
			return err
		}
		if env.AggregateSeq < head.next { // late or conflicting: append now
			return appendEvent(ctx, tx, &head, id, canon, &res.Appended)
		}
		return drain(ctx, tx, &head, &res.Appended)
	})
	if err != nil {
		return Result{}, fmt.Errorf("audit: receive: %w", err)
	}
	return res, nil
}

// maxIDBytes keeps every indexed identifier well below what a btree index row can hold.
const maxIDBytes = 1024

// storable rejects the envelopes Postgres would refuse on every try. Postgres reports those as ordinary
// errors, which the consumer retries forever; and because a buffered event is appended in the transaction
// of a later message, they must be rejected before they are buffered.
func storable(env events.Envelope) error {
	f := chain.Extract(env)
	for _, v := range []string{env.Producer, env.AggregateID, env.Type, f.ActorRole, f.CorrelationID, f.TraceID,
		f.BookingID, f.ShowID, f.UserID, f.PaymentID, f.RefundID, f.HoldID} {
		if len(v) > maxIDBytes || strings.ContainsRune(v, 0) {
			return errors.New("identifier has a NUL byte or is too long")
		}
	}
	if y := env.OccurredAt.Year(); y < 1 || y > 9999 {
		return errors.New("occurredAt out of range")
	}
	return nil
}

// SweepGaps gives up on missing sequence numbers: a chain with an event buffered for at least olderThan
// gets a GAP row up to its lowest buffered event, followed by every buffered row that then fits. gaps
// and appended count what was committed, also when err is not nil.
func (s *Store) SweepGaps(ctx context.Context, olderThan time.Duration) (gaps int, appended []Appended, err error) {
	type key struct{ Producer, AggregateID string }
	rows, err := s.pool.Query(ctx, `SELECT producer, aggregate_id FROM audit_received r
		WHERE received_at <= now() - make_interval(secs => $1)
		  AND NOT EXISTS (SELECT 1 FROM audit_event e WHERE e.event_id = r.event_id)
		GROUP BY 1, 2`, olderThan.Seconds())
	if err != nil {
		return 0, nil, fmt.Errorf("audit: sweep: %w", err)
	}
	chains, err := pgx.CollectRows(rows, pgx.RowToStructByPos[key])
	if err != nil {
		return 0, nil, fmt.Errorf("audit: sweep: %w", err)
	}
	for _, c := range chains {
		var added []Appended
		gapped := false
		err := s.inChain(ctx, c.Producer, c.AggregateID, func(tx pgx.Tx) error {
			head, err := readHead(ctx, tx, c.Producer, c.AggregateID)
			if err != nil {
				return err
			}
			var lowest *int64 // nil: the chain was drained after it was listed
			if err := tx.QueryRow(ctx, `SELECT min(aggregate_seq) FROM audit_received r
				WHERE producer=$1 AND aggregate_id=$2
				  AND NOT EXISTS (SELECT 1 FROM audit_event e WHERE e.event_id = r.event_id)`,
				c.Producer, c.AggregateID).Scan(&lowest); err != nil {
				return err
			}
			if lowest == nil {
				return nil
			}
			if *lowest > head.next {
				from, to := head.next, *lowest-1
				if err := insert(ctx, tx, &head, entry{
					kind: chain.GAP, seq: from, seqTo: to, eventType: string(chain.GAP),
					canonical: chain.Gap(c.Producer, c.AggregateID, from, to), occurredAt: time.Now().UTC(),
				}); err != nil {
					return err
				}
				head.next = to + 1
				added = append(added, Appended{Kind: chain.GAP, Type: string(chain.GAP),
					Producer: c.Producer, AggregateID: c.AggregateID, From: from, To: to})
				gapped = true
			}
			return drain(ctx, tx, &head, &added)
		})
		if err != nil {
			return gaps, appended, fmt.Errorf("audit: sweep %s/%s: %w", c.Producer, c.AggregateID, err)
		}
		if gapped {
			gaps++
		}
		appended = append(appended, added...)
	}
	return gaps, appended, nil
}

// Pending counts the events still buffered.
func (s *Store) Pending(ctx context.Context) (int64, error) {
	var n int64
	if err := s.pool.QueryRow(ctx, `SELECT count(*) FROM audit_received r
		WHERE NOT EXISTS (SELECT 1 FROM audit_event e WHERE e.event_id = r.event_id)`).Scan(&n); err != nil {
		return 0, fmt.Errorf("audit: pending: %w", err)
	}
	return n, nil
}

// inChain runs fn in a transaction that owns the chain. The app role has no UPDATE, so SELECT ... FOR
// UPDATE is not available: a transaction-level advisory lock serialises the writers of one chain.
func (s *Store) inChain(ctx context.Context, producer, aggregateID string, fn func(pgx.Tx) error) error {
	// Read committed, so that every statement after the lock sees what the previous holder committed.
	tx, err := s.pool.BeginTx(ctx, pgx.TxOptions{IsoLevel: pgx.ReadCommitted})
	if err != nil {
		return err
	}
	defer func() { _ = tx.Rollback(context.WithoutCancel(ctx)) }()
	if _, err := tx.Exec(ctx, `SELECT pg_advisory_xact_lock(hashtextextended($1 || chr(31) || $2, 0))`,
		producer, aggregateID); err != nil {
		return err
	}
	if err := fn(tx); err != nil {
		return err
	}
	return tx.Commit(ctx)
}

// head is the end of a chain: its last hash and index, and the aggregateSeq expected next.
type head struct {
	producer, aggregateID, hash string
	index, next                 int64
}

func readHead(ctx context.Context, tx pgx.Tx, producer, aggregateID string) (head, error) {
	h := head{producer: producer, aggregateID: aggregateID, hash: chain.Genesis}
	err := tx.QueryRow(ctx, `SELECT chain_index, event_hash FROM audit_event
		WHERE producer=$1 AND aggregate_id=$2 ORDER BY chain_index DESC LIMIT 1`,
		producer, aggregateID).Scan(&h.index, &h.hash)
	if err != nil && !errors.Is(err, pgx.ErrNoRows) {
		return head{}, err
	}
	err = tx.QueryRow(ctx, `SELECT coalesce(max(sequence_to), 0) + 1 FROM audit_event
		WHERE producer=$1 AND aggregate_id=$2`, producer, aggregateID).Scan(&h.next)
	return h, err
}

// drain appends the buffered events that are now next in line. Of several with one sequence number the
// first received is the EVENT and the rest are CONFLICTs.
func drain(ctx context.Context, tx pgx.Tx, h *head, appended *[]Appended) error {
	type buffered struct {
		ID        uuid.UUID
		Canonical string
	}
	for {
		rows, err := tx.Query(ctx, `SELECT event_id, canonical FROM audit_received r
			WHERE producer=$1 AND aggregate_id=$2 AND aggregate_seq=$3
			  AND NOT EXISTS (SELECT 1 FROM audit_event e WHERE e.event_id = r.event_id)
			ORDER BY received_at, event_id`, h.producer, h.aggregateID, h.next)
		if err != nil {
			return err
		}
		ready, err := pgx.CollectRows(rows, pgx.RowToStructByPos[buffered])
		if err != nil {
			return err
		}
		if len(ready) == 0 {
			return nil
		}
		for _, b := range ready {
			if err := appendEvent(ctx, tx, h, b.ID, []byte(b.Canonical), appended); err != nil {
				return err
			}
		}
	}
}

// appendEvent links one received event to the head. Its sequence number is never above h.next.
func appendEvent(ctx context.Context, tx pgx.Tx, h *head, id uuid.UUID, canon []byte, appended *[]Appended) error {
	env, err := events.Parse(canon)
	if err != nil {
		return fmt.Errorf("stored event %s: %w", id, err)
	}
	kind := chain.EVENT
	if env.AggregateSeq < h.next {
		var taken bool
		if err := tx.QueryRow(ctx, `SELECT EXISTS (SELECT 1 FROM audit_event
			WHERE producer=$1 AND aggregate_id=$2 AND sequence_number=$3 AND kind='EVENT')`,
			h.producer, h.aggregateID, env.AggregateSeq).Scan(&taken); err != nil {
			return err
		}
		if taken {
			kind = chain.CONFLICT
		} else {
			kind = chain.LATE
		}
	}
	if err := insert(ctx, tx, h, entry{
		kind: kind, seq: env.AggregateSeq, seqTo: env.AggregateSeq, eventID: &id, eventType: env.Type,
		canonical: canon, occurredAt: env.OccurredAt, fields: chain.Extract(env),
	}); err != nil {
		return err
	}
	if kind == chain.EVENT {
		h.next++
	}
	*appended = append(*appended, Appended{Kind: kind, Type: env.Type})
	return nil
}

// entry is a row before it is linked into its chain.
type entry struct {
	kind       chain.Kind
	seq, seqTo int64
	eventID    *uuid.UUID // nil for a GAP
	eventType  string
	canonical  []byte
	occurredAt time.Time
	fields     chain.Fields
}

// insert writes e after the head and moves the head's hash and index onto it.
func insert(ctx context.Context, tx pgx.Tx, h *head, e entry) error {
	hash := chain.Hash(h.hash, e.canonical)
	f := e.fields
	if _, err := tx.Exec(ctx, `INSERT INTO audit_event (producer, aggregate_id, chain_index, kind,
			sequence_number, sequence_to, event_id, event_type, previous_hash, event_hash, canonical_payload,
			occurred_at, actor_role, correlation_id, trace_id, booking_id, show_id, user_id, payment_id,
			refund_id, hold_id)
		VALUES ($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11,$12, nullif($13,''), nullif($14,''), nullif($15,''),
			nullif($16,''), nullif($17,''), nullif($18,''), nullif($19,''), nullif($20,''), nullif($21,''))`,
		h.producer, h.aggregateID, h.index+1, string(e.kind), e.seq, e.seqTo, e.eventID, e.eventType,
		h.hash, hash, string(e.canonical), e.occurredAt, f.ActorRole, f.CorrelationID, f.TraceID,
		f.BookingID, f.ShowID, f.UserID, f.PaymentID, f.RefundID, f.HoldID); err != nil {
		return err
	}
	h.hash = hash
	h.index++
	return nil
}
