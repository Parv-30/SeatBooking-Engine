// Package verify checks that the audit chains are still what the Audit Service wrote: the hashes, every
// column that is not hashed but can be derived from what is, and the signed checkpoints kept outside the
// database. recorded_at, the row id and the occurred_at of a GAP row are derived from nothing and are
// not checked.
package verify

import (
	"context"
	"crypto/ed25519"
	"fmt"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"

	"seatflow/libs/events"
	"seatflow/services/audit/internal/chain"
)

// Why a chain or the checkpoint file does not verify.
const (
	ReasonIndex      = "INDEX"      // a row is missing from, or was added to, the middle of a chain
	ReasonLink       = "LINK"       // previous_hash is not the hash of the row before
	ReasonHash       = "HASH"       // the content no longer matches its hash
	ReasonColumn     = "COLUMN"     // a column disagrees with the hashed content
	ReasonSequence   = "SEQUENCE"   // kind or sequence number out of order; in the file, a missing line
	ReasonCheckpoint = "CHECKPOINT" // a row a checkpoint signed is gone or different
	ReasonSignature  = "SIGNATURE"  // a checkpoint line was not signed with our key
)

// Break is one place where the trail does not verify. A break in the checkpoint file has no producer,
// the aggregate "checkpoint file" and the line number as ChainIndex.
type Break struct {
	Producer    string `json:"producer"`
	AggregateID string `json:"aggregateId"`
	ChainIndex  int64  `json:"chainIndex"`
	Reason      string `json:"reason"`
}

type row struct {
	producer, aggregateID, kind, eventType, previousHash, hash, canonical string
	index, seq, seqTo                                                     int64
	eventID                                                               *uuid.UUID
	occurredAt                                                            time.Time
	fields                                                                chain.Fields
}

// walk is what a chain has established up to the row being checked.
type walk struct {
	producer, aggregateID, hash string
	index, next                 int64      // the next chain_index is index+1, the next aggregateSeq next
	gaps                        [][2]int64 // sequence numbers covered by GAP rows
	broken                      bool
}

// check returns why r does not continue the chain, or "".
func (w *walk) check(r row) string {
	switch {
	case r.index != w.index+1:
		return ReasonIndex
	case r.previousHash != w.hash:
		return ReasonLink
	case r.hash != chain.Hash(r.previousHash, []byte(r.canonical)):
		return ReasonHash
	case !columnsMatch(r):
		return ReasonColumn
	}
	switch chain.Kind(r.kind) {
	case chain.EVENT:
		if r.seq != w.next {
			return ReasonSequence
		}
		w.next = r.seqTo + 1
	case chain.GAP:
		if r.seq != w.next || r.seqTo < r.seq {
			return ReasonSequence
		}
		w.gaps = append(w.gaps, [2]int64{r.seq, r.seqTo})
		w.next = r.seqTo + 1
	case chain.LATE, chain.CONFLICT:
		// Every sequence below next has either a GAP (so it is late) or an EVENT (so it conflicts).
		inGap := false
		for _, g := range w.gaps {
			inGap = inGap || (r.seq >= g[0] && r.seq <= g[1])
		}
		if r.seq < 1 || r.seq >= w.next || inGap != (chain.Kind(r.kind) == chain.LATE) {
			return ReasonSequence
		}
	default:
		return ReasonSequence
	}
	w.index, w.hash = r.index, r.hash
	return ""
}

// columnsMatch compares the unhashed columns with the hashed content.
func columnsMatch(r row) bool {
	if chain.Kind(r.kind) == chain.GAP {
		return r.canonical == string(chain.Gap(r.producer, r.aggregateID, r.seq, r.seqTo)) &&
			r.eventID == nil && r.eventType == string(chain.GAP) && r.fields == chain.Fields{}
	}
	env, err := events.Parse([]byte(r.canonical))
	if err != nil {
		return false
	}
	id, err := uuid.Parse(env.EventID)
	if err != nil || r.eventID == nil || *r.eventID != id {
		return false
	}
	return r.producer == env.Producer && r.aggregateID == env.AggregateID && r.eventType == env.Type &&
		r.seq == env.AggregateSeq && r.seqTo == r.seq && r.fields == chain.Extract(env) &&
		r.occurredAt.Equal(env.OccurredAt.Truncate(time.Microsecond)) // what a timestamptz keeps
}

// Chains checks every chain from its first row and reports the first break of each.
func Chains(ctx context.Context, pool *pgxpool.Pool) ([]Break, error) {
	rows, err := pool.Query(ctx, `SELECT producer, aggregate_id, chain_index, kind, sequence_number, sequence_to,
			event_id, event_type, previous_hash, event_hash, canonical_payload, occurred_at,
			coalesce(actor_role,''), coalesce(correlation_id,''), coalesce(trace_id,''), coalesce(booking_id,''),
			coalesce(show_id,''), coalesce(user_id,''), coalesce(payment_id,''), coalesce(refund_id,''),
			coalesce(hold_id,'')
		FROM audit_event ORDER BY producer, aggregate_id, chain_index`)
	if err != nil {
		return nil, fmt.Errorf("verify: chains: %w", err)
	}
	var (
		breaks []Break
		w      *walk
		r      row
	)
	f := &r.fields
	_, err = pgx.ForEachRow(rows, []any{&r.producer, &r.aggregateID, &r.index, &r.kind, &r.seq, &r.seqTo,
		&r.eventID, &r.eventType, &r.previousHash, &r.hash, &r.canonical, &r.occurredAt,
		&f.ActorRole, &f.CorrelationID, &f.TraceID, &f.BookingID, &f.ShowID, &f.UserID, &f.PaymentID,
		&f.RefundID, &f.HoldID}, func() error {
		if w == nil || w.producer != r.producer || w.aggregateID != r.aggregateID {
			w = &walk{producer: r.producer, aggregateID: r.aggregateID, hash: chain.Genesis, next: 1}
		}
		if w.broken {
			return nil
		}
		if reason := w.check(r); reason != "" {
			w.broken = true
			breaks = append(breaks, Break{r.producer, r.aggregateID, r.index, reason})
		}
		return nil
	})
	if err != nil {
		return nil, fmt.Errorf("verify: chains: %w", err)
	}
	return breaks, nil
}

// All is Chains plus the checkpoint file: its own signatures and order, and that every row it signed is
// still there with that hash. A missing file is an empty one.
func All(ctx context.Context, pool *pgxpool.Pool, path string, pub ed25519.PublicKey) ([]Break, error) {
	breaks, err := Chains(ctx, pool)
	if err != nil {
		return nil, err
	}
	checkpoints, fileBreaks, err := LoadCheckpoints(path, pub)
	if err != nil {
		return nil, err
	}
	broken := map[[2]string]bool{}
	for _, b := range breaks {
		broken[[2]string{b.Producer, b.AggregateID}] = true
	}
	breaks = append(breaks, fileBreaks...)

	var producers, aggregates, hashes []string
	var indexes []int64
	for _, c := range checkpoints {
		for _, h := range c.Heads {
			producers = append(producers, h.Producer)
			aggregates = append(aggregates, h.AggregateID)
			indexes = append(indexes, h.ChainIndex)
			hashes = append(hashes, h.Hash)
		}
	}
	if len(indexes) == 0 {
		return breaks, nil
	}
	rows, err := pool.Query(ctx, `SELECT DISTINCT ON (w.producer, w.aggregate_id) w.producer, w.aggregate_id, w.chain_index
		FROM unnest($1::text[], $2::text[], $3::bigint[], $4::text[]) AS w(producer, aggregate_id, chain_index, hash)
		WHERE NOT EXISTS (SELECT 1 FROM audit_event e WHERE e.producer = w.producer AND e.aggregate_id = w.aggregate_id
			AND e.chain_index = w.chain_index AND e.event_hash = w.hash)
		ORDER BY w.producer, w.aggregate_id, w.chain_index`, producers, aggregates, indexes, hashes)
	if err != nil {
		return nil, fmt.Errorf("verify: checkpoints: %w", err)
	}
	b := Break{Reason: ReasonCheckpoint}
	_, err = pgx.ForEachRow(rows, []any{&b.Producer, &b.AggregateID, &b.ChainIndex}, func() error {
		if !broken[[2]string{b.Producer, b.AggregateID}] {
			breaks = append(breaks, b)
		}
		return nil
	})
	if err != nil {
		return nil, fmt.Errorf("verify: checkpoints: %w", err)
	}
	return breaks, nil
}
