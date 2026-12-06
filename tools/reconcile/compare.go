package main

import (
	"fmt"
	"sort"
	"strings"
)

// Discrepancy kinds reported by the Redis-versus-Postgres comparison.
// Postgres always wins; nothing here is ever repaired automatically.
const (
	// KindNamesOtherBooking: Postgres says booking B owns the seat, the Redis seat
	// key names somebody else (another booking's marker, or a hold that is not B's).
	KindNamesOtherBooking = "REDIS_NAMES_OTHER_BOOKING"
	// KindMissingOwner: Postgres says a live reservation owns the seat, Redis shows
	// it free. Postgres still blocks double booking; only the optimization is lost.
	KindMissingOwner = "REDIS_MISSING_OWNER"
	// KindOrphanMarker: a `booking:<id>` owner marker in Redis for a seat Postgres
	// has no row for (a release or expiry whose redis_cleanup never ran).
	KindOrphanMarker = "REDIS_ORPHAN_MARKER"
	// KindOrphanReserved: a hold in state RESERVED in Redis for a seat Postgres has no row for.
	KindOrphanReserved = "REDIS_ORPHAN_RESERVED"
)

// PGSeat is one seat_booking row joined with its reservation record.
type PGSeat struct {
	ShowID, SeatID, BookingID, Status string
	HoldID                            string // reservation.hold_id; empty when no reservation row exists
	Live                              bool   // reserved_until > now (CONFIRMED rows are infinite, so always live)
}

// RedisSeat is one `hold:{show}:seat` key.
type RedisSeat struct {
	ShowID, SeatID string
	Holder         string // the "h" field: a holdId or "booking:<id>"
	HoldState      string // holdrec state when Holder is a holdId and the record exists
}

// Discrepancy is one disagreement between Redis and Postgres.
type Discrepancy struct {
	Kind, ShowID, SeatID, Detail string
}

func (d Discrepancy) String() string {
	return fmt.Sprintf("%s show=%s seat=%s %s", d.Kind, d.ShowID, d.SeatID, d.Detail)
}

const markerPrefix = "booking:"

type seatRef struct{ show, seat string }

// Compare reports every disagreement. Output is sorted for stable reports.
func Compare(pg []PGSeat, rd []RedisSeat) []Discrepancy {
	redisBy := make(map[seatRef]RedisSeat, len(rd))
	for _, r := range rd {
		redisBy[seatRef{r.ShowID, r.SeatID}] = r
	}
	pgBy := make(map[seatRef]PGSeat, len(pg))
	var out []Discrepancy
	for _, p := range pg {
		ref := seatRef{p.ShowID, p.SeatID}
		pgBy[ref] = p
		r, ok := redisBy[ref]
		switch {
		case !ok:
			if p.Live {
				out = append(out, Discrepancy{KindMissingOwner, p.ShowID, p.SeatID, "postgres: " + p.Status + " by " + p.BookingID})
			}
		case r.Holder == markerPrefix+p.BookingID, p.HoldID != "" && r.Holder == p.HoldID:
			// Redis names the same booking, directly or through its reservation's hold.
		default:
			out = append(out, Discrepancy{KindNamesOtherBooking, p.ShowID, p.SeatID,
				fmt.Sprintf("postgres: %s by %s; redis names %q", p.Status, p.BookingID, r.Holder)})
		}
	}
	for _, r := range rd {
		if _, owned := pgBy[seatRef{r.ShowID, r.SeatID}]; owned {
			continue
		}
		switch {
		case strings.HasPrefix(r.Holder, markerPrefix):
			out = append(out, Discrepancy{KindOrphanMarker, r.ShowID, r.SeatID, "redis names " + r.Holder + "; postgres has no row"})
		case r.HoldState == "RESERVED":
			out = append(out, Discrepancy{KindOrphanReserved, r.ShowID, r.SeatID, "redis hold " + r.Holder + " is RESERVED; postgres has no row"})
		}
	}
	sort.Slice(out, func(i, j int) bool {
		a, b := out[i], out[j]
		if a.Kind != b.Kind {
			return a.Kind < b.Kind
		}
		if a.ShowID != b.ShowID {
			return a.ShowID < b.ShowID
		}
		return a.SeatID < b.SeatID
	})
	return out
}
