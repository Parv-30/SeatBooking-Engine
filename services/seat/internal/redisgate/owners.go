package redisgate

import (
	"context"
	"encoding/json"
	"fmt"
	"strconv"
	"time"

	"github.com/redis/go-redis/v9"
)

// OwnerMarkPrefix prefixes the "h" field of a seat key that names a Postgres
// booking instead of a hold. A marker can never equal a holdId (those are
// UUIDs), so every hold script's compare-by-holdId treats a marked seat as
// owned by somebody else: a stale hold's Release or AbortReserving never
// deletes it, and hold.lua reports it SEAT_HELD.
const OwnerMarkPrefix = "booking:"

// OwnerMark is one seat that Postgres says is owned by a booking.
type OwnerMark struct {
	SeatID    string
	BookingID string
	// TTL is the remaining life of the key; zero means no expiry (CONFIRMED).
	TTL time.Duration
}

func markerValue(bookingID string) (string, string) {
	h := OwnerMarkPrefix + bookingID
	b, _ := json.Marshal(map[string]string{"h": h, "u": ""})
	return string(b), h
}

// MarkOwned writes `{"h":"booking:<id>","u":""}` on each seat key (overwriting
// whatever is there: Postgres is the authority) with its TTL, in one pipeline.
// Only the recovery worker and the post-commit repair of ReserveSeats call it.
func (g *Gate) MarkOwned(ctx context.Context, showID string, marks []OwnerMark) error {
	if err := checkID("showID", showID); err != nil {
		return err
	}
	if len(marks) == 0 {
		return nil
	}
	for _, m := range marks {
		if err := checkSeat(m.SeatID); err != nil {
			return err
		}
		if err := checkID("bookingID", m.BookingID); err != nil {
			return err
		}
	}
	_, err := g.rdb.Pipelined(ctx, func(p redis.Pipeliner) error {
		for _, m := range marks {
			v, _ := markerValue(m.BookingID)
			ttl := m.TTL
			if ttl < 0 {
				ttl = time.Millisecond
			}
			p.Set(ctx, seatKey(showID, m.SeatID), v, ttl)
		}
		return nil
	})
	if err != nil {
		return fmt.Errorf("redisgate: mark owned: %w", err)
	}
	return nil
}

// ClearOwnerMarks deletes seat keys that still carry exactly the given booking
// marker (never a hold's key, never another booking's marker). It returns the
// number of keys removed.
func (g *Gate) ClearOwnerMarks(ctx context.Context, showID string, marks []OwnerMark) (int, error) {
	if err := checkID("showID", showID); err != nil {
		return 0, err
	}
	if len(marks) == 0 {
		return 0, nil
	}
	keys := make([]string, len(marks))
	args := make([]any, len(marks))
	for i, m := range marks {
		if err := checkSeat(m.SeatID); err != nil {
			return 0, err
		}
		if err := checkID("bookingID", m.BookingID); err != nil {
			return 0, err
		}
		keys[i] = seatKey(showID, m.SeatID)
		_, args[i] = markerValue(m.BookingID)
	}
	n, err := g.clearMarker.Run(ctx, g.rdb, keys, args...).Int()
	if err != nil {
		return 0, fmt.Errorf("redisgate: clear owner marks: %w", err)
	}
	return n, nil
}

func rebuiltKey(s string) string { return "rebuilt:{" + s + "}" }

// RebuiltGeneration returns the generation for which the show's seat keys were
// last rebuilt from Postgres (rebuilt:{S}); ok is false when never.
func (g *Gate) RebuiltGeneration(ctx context.Context, showID string) (gen int64, ok bool, err error) {
	if err := checkID("showID", showID); err != nil {
		return 0, false, err
	}
	s, err := g.rdb.Get(ctx, rebuiltKey(showID)).Result()
	if err == redis.Nil {
		return 0, false, nil
	}
	if err != nil {
		return 0, false, fmt.Errorf("redisgate: read rebuilt: %w", err)
	}
	v, perr := strconv.ParseInt(s, 10, 64)
	if perr != nil {
		return 0, false, nil
	}
	return v, true, nil
}

// SetRebuilt records that the show was rebuilt for generation gen.
func (g *Gate) SetRebuilt(ctx context.Context, showID string, gen int64) error {
	if err := checkID("showID", showID); err != nil {
		return err
	}
	return g.rdb.Set(ctx, rebuiltKey(showID), strconv.FormatInt(gen, 10), 0).Err()
}

// MarkOwnedIf writes the owner marker of each mark only on seat keys that are
// absent, already carry this booking's marker, or still name holdID (the
// booking's own hold; "" for none). A key owned by anyone else is left alone,
// so late repairs (after ConfirmSeats, payment-unknown TTL extension) can never
// overwrite a newer owner. TTL zero means no expiry (CONFIRMED). It returns the
// number of keys written.
func (g *Gate) MarkOwnedIf(ctx context.Context, showID, holdID string, marks []OwnerMark) (int, error) {
	if err := checkID("showID", showID); err != nil {
		return 0, err
	}
	if holdID != "" {
		if err := checkID("holdID", holdID); err != nil {
			return 0, err
		}
	}
	if len(marks) == 0 {
		return 0, nil
	}
	keys := make([]string, len(marks))
	args := make([]any, 1, 1+3*len(marks))
	args[0] = holdID
	for i, m := range marks {
		if err := checkSeat(m.SeatID); err != nil {
			return 0, err
		}
		if err := checkID("bookingID", m.BookingID); err != nil {
			return 0, err
		}
		keys[i] = seatKey(showID, m.SeatID)
		v, h := markerValue(m.BookingID)
		ms := m.TTL.Milliseconds()
		if m.TTL > 0 && ms < 1 {
			ms = 1
		}
		if m.TTL < 0 {
			ms = 1
		}
		args = append(args, v, h, ms)
	}
	n, err := g.markOwnedIf.Run(ctx, g.rdb, keys, args...).Int()
	if err != nil {
		return 0, fmt.Errorf("redisgate: mark owned if: %w", err)
	}
	return n, nil
}
