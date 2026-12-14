package store

import (
	"context"
	"errors"
	"fmt"
	"strings"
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

// Filter is one search. Exactly one of the five ids is set; rows come after AfterID, at most Limit.
type Filter struct {
	BookingID, ShowID, UserID, CorrelationID string
	// CustomerOfBooking is a booking id: the search is that of the booking's customer, so that a caller can
	// ask for a customer without ever holding the user id.
	CustomerOfBooking string
	AfterID           int64
	Limit             int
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

// recentWindow bounds what a recent list looks at: the newest rows that could be in it.
const recentWindow = "5000"

// standIn is the columns of the row that stands for a group, with the group's show and customer in place
// of the row's own.
func standIn(show, user string) string {
	return strings.NewReplacer("coalesce(e.show_id,'')", "coalesce("+show+",'')",
		"coalesce(e.user_id,'')", "coalesce("+user+",'')").Replace(columns)
}

func ofBooking(column, booking string) string {
	return `(SELECT x.` + column + ` FROM audit_event x WHERE x.booking_id = ` + booking + ` AND x.` + column +
		` IS NOT NULL ORDER BY x.id LIMIT 1)`
}

// The recent lists, newest activity first. $1 is how many.
var recentSQL = map[string]string{
	// one row per booking: its latest event
	"booking": `WITH w AS (SELECT id, booking_id FROM audit_event WHERE booking_id IS NOT NULL
			ORDER BY id DESC LIMIT ` + recentWindow + `),
		g AS (SELECT booking_id AS booking, max(id) AS id FROM w GROUP BY booking_id ORDER BY max(id) DESC LIMIT $1)
		SELECT ` + standIn(ofBooking("show_id", "g.booking"), ofBooking("user_id", "g.booking")) + `
		  FROM g JOIN audit_event e USING (id) ORDER BY e.id DESC`,
	// one row per show: its latest event
	"show": `WITH w AS (SELECT id, show_id FROM audit_event WHERE show_id IS NOT NULL
			ORDER BY id DESC LIMIT ` + recentWindow + `),
		g AS (SELECT max(id) AS id FROM w GROUP BY show_id ORDER BY max(id) DESC LIMIT $1)
		SELECT ` + standIn("e.show_id", "NULL::text") + ` FROM g JOIN audit_event e USING (id) ORDER BY e.id DESC`,
	// one row per customer who has a booking: the latest event of their latest active booking
	"customer": `WITH w AS (SELECT id, booking_id FROM audit_event WHERE booking_id IS NOT NULL
			ORDER BY id DESC LIMIT ` + recentWindow + `),
		o AS (SELECT DISTINCT booking_id, user_id FROM audit_event
			WHERE booking_id IN (SELECT booking_id FROM w) AND user_id IS NOT NULL),
		g AS (SELECT o.user_id AS customer, max(w.id) AS id FROM w JOIN o USING (booking_id)
			GROUP BY o.user_id ORDER BY max(w.id) DESC LIMIT $1)
		SELECT ` + standIn(ofBooking("show_id", "e.booking_id"), "g.customer") + `
		  FROM g JOIN audit_event e USING (id) ORDER BY e.id DESC`,
	// one row per request: its first event. Looking at the trail is not listed as a request.
	"request": `WITH w AS (SELECT id, correlation_id FROM audit_event
			WHERE correlation_id ~ '^[A-Za-z0-9._-]{1,128}$' AND producer <> '` + accessProducer + `'
			  AND event_type <> 'AdminViewed' ORDER BY id DESC LIMIT ` + recentWindow + `),
		g AS (SELECT correlation_id AS request, max(id) AS latest FROM w
			GROUP BY correlation_id ORDER BY max(id) DESC LIMIT $1)
		SELECT ` + columns + ` FROM g CROSS JOIN LATERAL (SELECT * FROM audit_event x
			WHERE x.correlation_id = g.request ORDER BY x.id LIMIT 1) e ORDER BY g.latest DESC`,
}

// Recent lists the latest bookings, shows, customers or requests (by), one row each, newest first. A
// booking or customer row carries the group's show and customer; a customer row is one of their bookings'.
func (s *Store) Recent(ctx context.Context, by string, limit int) ([]Row, error) {
	sql, ok := recentSQL[by]
	if !ok {
		return nil, fmt.Errorf("audit: no recent list by %q", by)
	}
	return s.read(ctx, sql, limit)
}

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
	case f.CustomerOfBooking != "":
		sql, value = strings.ReplaceAll(userSQL, "$1", "("+ofBooking("user_id", "$1")+")"), f.CustomerOfBooking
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
