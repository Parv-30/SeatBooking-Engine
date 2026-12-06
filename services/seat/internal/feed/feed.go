package feed

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"strconv"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/redis/go-redis/v9"
	"golang.org/x/sync/singleflight"

	"seatflow/libs/platform/authn"
	"seatflow/libs/platform/httpx"
	"seatflow/libs/platform/logx"
	"seatflow/services/seat/internal/layout"
	"seatflow/services/seat/internal/redisgate"
)

// SeatView is one seat of the snapshot.
type SeatView struct {
	SeatID    string `json:"seatId"`
	State     string `json:"state"`
	ExpiresAt string `json:"expiresAt,omitempty"` // HELD only
}

// Snapshot is the body of GET /v1/shows/{showId}/seats.
type Snapshot struct {
	ShowVersion int64      `json:"showVersion"`
	FeedVersion int64      `json:"feedVersion"`
	Seats       []SeatView `json:"seats"`
}

// Shows reads the show and its layout from Postgres.
type Shows interface {
	Get(ctx context.Context, showID string) (layout.ShowSnapshot, error)
}

// SeatKeys reads the Redis seat keys.
type SeatKeys interface {
	SeatKeyStates(ctx context.Context, showID string, seatIDs []string) (map[string]redisgate.SeatKeyState, error)
}

// ErrRedisUnavailable means the snapshot could not read Redis. The snapshot
// fails with 503 rather than serving Postgres-only states, because it could not
// carry a feedVersion: a client could then miss updates. The feed never affects
// correctness, so this only degrades the display; holds fail closed anyway.
var ErrRedisUnavailable = errors.New("feed: redis unavailable")

// Snapshotter builds snapshots.
type Snapshotter struct {
	Shows   Shows
	Keys    SeatKeys
	RDB     *redis.Client
	Pool    *pgxpool.Pool
	Timeout time.Duration // default 3s

	sf singleflight.Group
}

// Snapshot returns the seat map of a show. The feed version is read BEFORE any
// state, so a client that applies only messages with version > feedVersion
// cannot miss an update: every change published after this read has a higher
// version, and every change before it is already in the states read later (or
// is re-delivered harmlessly). Concurrent calls for one show share one
// computation (each result is still internally consistent).
func (s *Snapshotter) Snapshot(ctx context.Context, showID string) (Snapshot, error) {
	ch := s.sf.DoChan(showID, func() (any, error) {
		timeout := s.Timeout
		if timeout <= 0 {
			timeout = 3 * time.Second
		}
		c, cancel := context.WithTimeout(context.WithoutCancel(ctx), timeout)
		defer cancel()
		return s.build(c, showID)
	})
	select {
	case r := <-ch:
		if r.Err != nil {
			return Snapshot{}, r.Err
		}
		return r.Val.(Snapshot), nil
	case <-ctx.Done():
		return Snapshot{}, ctx.Err()
	}
}

func (s *Snapshotter) build(ctx context.Context, showID string) (Snapshot, error) {
	show, err := s.Shows.Get(ctx, showID)
	if err != nil {
		return Snapshot{}, err
	}
	var ver int64
	switch v, err := s.RDB.Get(ctx, versionKey(showID)).Result(); {
	case errors.Is(err, redis.Nil):
	case err != nil:
		return Snapshot{}, fmt.Errorf("%w: %v", ErrRedisUnavailable, err)
	default:
		ver, _ = strconv.ParseInt(v, 10, 64)
	}
	keys, err := s.Keys.SeatKeyStates(ctx, showID, show.SeatIDs)
	if err != nil {
		return Snapshot{}, fmt.Errorf("%w: %v", ErrRedisUnavailable, err)
	}
	owned, err := s.owned(ctx, showID)
	if err != nil {
		return Snapshot{}, err
	}
	out := Snapshot{ShowVersion: show.ShowVersion, FeedVersion: ver, Seats: make([]SeatView, len(show.SeatIDs))}
	now := time.Now()
	for i, id := range show.SeatIDs {
		v := SeatView{SeatID: id, State: StateAvailable}
		switch owned[id] { // Postgres wins any disagreement
		case "CONFIRMED":
			v.State = StateConfirmed
		case "PENDING_PAYMENT":
			v.State = StateReserved
		default:
			// No Postgres owner. A Redis owner marker with no row is stale (the
			// release committed, Redis cleanup is pending): the seat is free.
			if k := keys[id]; k.State == "HELD" {
				v.State = StateHeld
				if k.TTL > 0 {
					v.ExpiresAt = now.Add(k.TTL).UTC().Format(time.RFC3339)
				}
			}
		}
		out.Seats[i] = v
	}
	return out, nil
}

func (s *Snapshotter) owned(ctx context.Context, showID string) (map[string]string, error) {
	rows, err := s.Pool.Query(ctx, `SELECT seat_id, status FROM seat_booking WHERE show_id = $1`, showID)
	if err != nil {
		return nil, fmt.Errorf("feed: read seat_booking: %w", err)
	}
	defer rows.Close()
	out := map[string]string{}
	for rows.Next() {
		var seat, status string
		if err := rows.Scan(&seat, &status); err != nil {
			return nil, fmt.Errorf("feed: scan seat_booking: %w", err)
		}
		out[seat] = status
	}
	return out, rows.Err()
}

// Handlers are the HTTP handlers of the feed.
type Handlers struct {
	Snap     *Snapshotter
	Hub      *Hub
	Shows    Shows
	Verifier TokenVerifier
	// OriginPatterns are the allowed WebSocket Origin host patterns (see
	// websocket.AcceptOptions.OriginPatterns). Empty allows only same-host
	// origins, plus requests without an Origin header (non-browser clients).
	OriginPatterns []string
}

// TokenVerifier validates a raw JWT (authn.Verifier).
type TokenVerifier interface {
	Verify(ctx context.Context, raw string) (authn.User, error)
}

func validShowID(s string) bool {
	if s == "" || len(s) > 64 {
		return false
	}
	for i := 0; i < len(s); i++ {
		c := s[i]
		switch {
		case c >= 'a' && c <= 'z', c >= 'A' && c <= 'Z', c >= '0' && c <= '9', c == '_', c == '.', c == ':', c == '-':
		default:
			return false
		}
	}
	return true
}

// Snapshot serves GET /v1/shows/{showId}/seats (role customer, checked by the
// router middleware; the caller is re-read from the context).
func (h *Handlers) Snapshot(w http.ResponseWriter, r *http.Request) {
	if _, ok := authn.UserFrom(r.Context()); !ok {
		httpx.WriteError(w, http.StatusUnauthorized, "UNAUTHORIZED", "authentication required", nil)
		return
	}
	showID := r.PathValue("showId")
	if !validShowID(showID) {
		httpx.WriteError(w, http.StatusNotFound, "SHOW_NOT_FOUND", "show not found", nil)
		return
	}
	snap, err := h.Snap.Snapshot(r.Context(), showID)
	switch {
	case errors.Is(err, layout.ErrNotFound):
		httpx.WriteError(w, http.StatusNotFound, "SHOW_NOT_FOUND", "show not found", nil)
		return
	case errors.Is(err, ErrRedisUnavailable):
		logx.FromContext(r.Context()).Warn("seat snapshot: redis unavailable", "error", err.Error())
		w.Header().Set("Retry-After", "1")
		httpx.WriteError(w, http.StatusServiceUnavailable, "REDIS_UNAVAILABLE", "seat map unavailable, retry shortly", nil)
		return
	case err != nil:
		logx.FromContext(r.Context()).Error("seat snapshot failed", "error", err.Error())
		httpx.WriteError(w, http.StatusServiceUnavailable, "SNAPSHOT_UNAVAILABLE", "seat map unavailable, retry shortly", nil)
		return
	}
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	_ = json.NewEncoder(w).Encode(snap)
}
