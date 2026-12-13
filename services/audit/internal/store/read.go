package store

import (
	"context"
	"errors"
	"fmt"
	"time"

	"github.com/jackc/pgx/v5"
)

// timelineLimit bounds one booking's timeline; a booking has a few dozen events.
const timelineLimit = 500

// Row is one audit_event row. A column that is NULL is the zero value.
type Row struct {
	ID                                           int64
	Producer, AggregateID                        string
	ChainIndex                                   int64
	Kind                                         string
	Seq, SeqTo                                   int64
	EventID, Type, PreviousHash, Hash, Canonical string
	OccurredAt, RecordedAt                       time.Time
	ActorRole, CorrelationID, TraceID            string
	BookingID, ShowID, UserID                    string
	PaymentID, RefundID, HoldID                  string
}

// Filter is one search. Exactly one of the four ids is set; rows come after AfterID, at most Limit.
type Filter struct {
	BookingID, ShowID, UserID, CorrelationID string
	AfterID                                  int64
	Limit                                    int
}

const columns = `e.id, e.producer, e.aggregate_id, e.chain_index, e.kind, e.sequence_number, e.sequence_to,
	coalesce(e.event_id::text,''), e.event_type, e.previous_hash, e.event_hash, e.canonical_payload,
	e.occurred_at, e.recorded_at, coalesce(e.actor_role,''), coalesce(e.correlation_id,''),
	coalesce(e.trace_id,''), coalesce(e.booking_id,''), coalesce(e.show_id,''), coalesce(e.user_id,''),
	coalesce(e.payment_id,''), coalesce(e.refund_id,''), coalesce(e.hold_id,'')`

// expanded follows bookings into the rows that do not name them: their payments and refunds (whole
// chains) and their holds. own selects the booking's rows, and is matched by first.
func expanded(with, own, first string) string {
	return `WITH ` + with + `own AS (SELECT payment_id, refund_id, hold_id FROM audit_event WHERE ` + own + `),
		pay AS (SELECT DISTINCT payment_id AS id FROM own WHERE payment_id IS NOT NULL),
		ref AS (SELECT DISTINCT refund_id  AS id FROM own WHERE refund_id  IS NOT NULL),
		hld AS (SELECT DISTINCT hold_id    AS id FROM own WHERE hold_id    IS NOT NULL)
	SELECT ` + columns + ` FROM audit_event e
	 WHERE (` + first + `
	    OR e.payment_id   IN (SELECT id FROM pay)
	    OR e.aggregate_id IN (SELECT id FROM pay UNION SELECT id FROM ref)
	    OR e.refund_id    IN (SELECT id FROM ref)
	    OR e.hold_id      IN (SELECT id FROM hld))`
}

var (
	timelineSQL = expanded("", "booking_id = $1", "e.booking_id = $1") +
		fmt.Sprintf(` ORDER BY e.occurred_at, e.producer, e.aggregate_id, e.chain_index LIMIT %d`, timelineLimit)

	// A user's trail: their own rows (holds that never became a booking) and all of their bookings.
	userSQL = expanded(
		`bookings AS (SELECT DISTINCT booking_id AS id FROM audit_event WHERE user_id = $1 AND booking_id IS NOT NULL), `,
		"booking_id IN (SELECT id FROM bookings)",
		"e.booking_id IN (SELECT id FROM bookings) OR e.user_id = $1") +
		` AND e.id > $2 ORDER BY e.id LIMIT $3`
)

func columnSQL(column string) string {
	return `SELECT ` + columns + ` FROM audit_event e WHERE e.` + column + ` = $1 AND e.id > $2 ORDER BY e.id LIMIT $3`
}

// Search returns the rows of one filter in the order they were recorded.
func (s *Store) Search(ctx context.Context, f Filter) ([]Row, error) {
	var sql, value string
	switch {
	case f.BookingID != "":
		sql, value = columnSQL("booking_id"), f.BookingID
	case f.ShowID != "":
		sql, value = columnSQL("show_id"), f.ShowID
	case f.UserID != "":
		sql, value = userSQL, f.UserID
	case f.CorrelationID != "":
		sql, value = columnSQL("correlation_id"), f.CorrelationID
	default:
		return nil, errors.New("audit: search without a filter")
	}
	return s.read(ctx, sql, value, f.AfterID, f.Limit)
}

// Timeline returns everything that happened to one booking, in the order it happened.
func (s *Store) Timeline(ctx context.Context, bookingID string) ([]Row, error) {
	return s.read(ctx, timelineSQL, bookingID)
}

func (s *Store) read(ctx context.Context, sql string, args ...any) ([]Row, error) {
	rows, err := s.pool.Query(ctx, sql, args...)
	if err != nil {
		return nil, fmt.Errorf("audit: read: %w", err)
	}
	out, err := pgx.CollectRows(rows, pgx.RowToStructByPos[Row])
	if err != nil {
		return nil, fmt.Errorf("audit: read: %w", err)
	}
	return out, nil
}
