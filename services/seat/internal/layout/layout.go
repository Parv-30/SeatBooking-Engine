// Package layout owns the Postgres show_state / show_layout rows (the Seat
// Service's copy of catalog data) and mirrors a show's seat-id set into Redis.
package layout

import (
	"context"
	"errors"
	"fmt"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

// Show statuses stored in show_state.status.
const (
	StatusOpen      = "OPEN"
	StatusClosed    = "CLOSED"
	StatusCancelled = "CANCELLED"
)

// ErrNotFound means the show has no show_state row.
var ErrNotFound = errors.New("layout: show not found")

// ShowSnapshot is one show's state plus its seat layout.
type ShowSnapshot struct {
	ShowID        string
	ShowVersion   int64
	Status        string
	Hot           bool
	LayoutVersion int64
	SeatIDs       []string
}

// RedisLayout is the slice of redisgate.Gate that layout needs.
type RedisLayout interface {
	LoadLayout(ctx context.Context, showID string, seatIDs []string) error
	EnsureLayout(ctx context.Context, showID string, seatIDs []string) error
}

// Store reads show state from Postgres.
type Store struct{ pool *pgxpool.Pool }

// New returns a Store over the app pool.
func New(pool *pgxpool.Pool) *Store { return &Store{pool: pool} }

// lock takes show_state FOR UPDATE (serializing with ReserveSeats, which takes
// FOR SHARE), creating a placeholder row first when the show is new. Two
// concurrent first inserts: the loser's ON CONFLICT DO NOTHING inserts nothing
// and the re-select then blocks on the winner's row lock. The placeholder is
// only ever visible inside the caller's transaction.
func (s *Store) lock(ctx context.Context, tx pgx.Tx, showID string) (version int64, status string, existed bool, err error) {
	const sel = `SELECT show_version, status FROM show_state WHERE show_id = $1 FOR UPDATE`
	err = tx.QueryRow(ctx, sel, showID).Scan(&version, &status)
	if err == nil {
		return version, status, true, nil
	}
	if !errors.Is(err, pgx.ErrNoRows) {
		return 0, "", false, fmt.Errorf("layout: lock show: %w", err)
	}
	tag, err := tx.Exec(ctx,
		`INSERT INTO show_state (show_id, show_version, status) VALUES ($1, 0, 'CLOSED') ON CONFLICT (show_id) DO NOTHING`, showID)
	if err != nil {
		return 0, "", false, fmt.Errorf("layout: insert show: %w", err)
	}
	created := tag.RowsAffected() == 1
	if err := tx.QueryRow(ctx, sel, showID).Scan(&version, &status); err != nil {
		return 0, "", false, fmt.Errorf("layout: relock show: %w", err)
	}
	return version, status, !created, nil
}

func validate(s ShowSnapshot) error {
	if s.ShowID == "" {
		return errors.New("layout: empty show id")
	}
	switch s.Status {
	case StatusOpen, StatusClosed, StatusCancelled:
	default:
		return fmt.Errorf("layout: bad status %q", s.Status)
	}
	if len(s.SeatIDs) == 0 {
		return errors.New("layout: empty seat layout")
	}
	return nil
}

// Upsert writes the snapshot unconditionally (no version guard) inside tx,
// holding the show_state row lock until tx ends.
func (s *Store) Upsert(ctx context.Context, tx pgx.Tx, snap ShowSnapshot) error {
	if err := validate(snap); err != nil {
		return err
	}
	if _, _, _, err := s.lock(ctx, tx, snap.ShowID); err != nil {
		return err
	}
	return write(ctx, tx, snap)
}

func write(ctx context.Context, tx pgx.Tx, snap ShowSnapshot) error {
	if _, err := tx.Exec(ctx,
		`UPDATE show_state SET show_version=$2, status=$3, hot=$4, updated_at=now() WHERE show_id=$1`,
		snap.ShowID, snap.ShowVersion, snap.Status, snap.Hot); err != nil {
		return fmt.Errorf("layout: update show_state: %w", err)
	}
	if _, err := tx.Exec(ctx,
		`INSERT INTO show_layout (show_id, layout_version, seat_ids) VALUES ($1,$2,$3)
		 ON CONFLICT (show_id) DO UPDATE SET layout_version=EXCLUDED.layout_version, seat_ids=EXCLUDED.seat_ids`,
		snap.ShowID, snap.LayoutVersion, snap.SeatIDs); err != nil {
		return fmt.Errorf("layout: upsert show_layout: %w", err)
	}
	return nil
}

// Apply is the version-guarded Upsert used by the catalog consumer: a snapshot
// whose ShowVersion is not newer than the stored one is ignored (applied=false)
// so reordered or replayed catalog events cannot roll a show back. A CANCELLED
// show is never reopened, whatever the version (applied=false; the stored
// version still advances to max).
func (s *Store) Apply(ctx context.Context, tx pgx.Tx, snap ShowSnapshot) (applied bool, err error) {
	if err := validate(snap); err != nil {
		return false, err
	}
	stored, status, existed, err := s.lock(ctx, tx, snap.ShowID)
	if err != nil {
		return false, err
	}
	if existed && status == StatusCancelled {
		// Cancellation is terminal: a newer upsert must not reopen the show. Only
		// the stored version advances, so later events compare against it.
		if snap.ShowVersion > stored {
			if _, err := tx.Exec(ctx, `UPDATE show_state SET show_version=$2, updated_at=now() WHERE show_id=$1`,
				snap.ShowID, snap.ShowVersion); err != nil {
				return false, fmt.Errorf("layout: bump cancelled version: %w", err)
			}
		}
		return false, nil
	}
	if existed && snap.ShowVersion <= stored {
		return false, nil
	}
	return true, write(ctx, tx, snap)
}

// Cancel marks the show CANCELLED and sets show_version to max(stored, version).
// A cancel for a never-seen show creates a CANCELLED row so later (lower)
// upserts cannot reopen it. Cancellation is terminal, so it always applies.
func (s *Store) Cancel(ctx context.Context, tx pgx.Tx, showID string, version int64) error {
	if showID == "" {
		return errors.New("layout: empty show id")
	}
	if _, _, _, err := s.lock(ctx, tx, showID); err != nil {
		return err
	}
	if _, err := tx.Exec(ctx,
		`UPDATE show_state SET status='CANCELLED', show_version=GREATEST(show_version,$2), updated_at=now() WHERE show_id=$1`,
		showID, version); err != nil {
		return fmt.Errorf("layout: cancel show: %w", err)
	}
	return nil
}

// Get returns the committed snapshot. A show with a state row but no layout
// (cancelled before ever being upserted) returns empty SeatIDs.
func (s *Store) Get(ctx context.Context, showID string) (ShowSnapshot, error) {
	var snap ShowSnapshot
	var seats []string
	var lv *int64
	err := s.pool.QueryRow(ctx,
		`SELECT st.show_id, st.show_version, st.status, st.hot, l.layout_version, l.seat_ids
		 FROM show_state st LEFT JOIN show_layout l ON l.show_id = st.show_id WHERE st.show_id=$1`, showID).
		Scan(&snap.ShowID, &snap.ShowVersion, &snap.Status, &snap.Hot, &lv, &seats)
	if errors.Is(err, pgx.ErrNoRows) {
		return ShowSnapshot{}, ErrNotFound
	}
	if err != nil {
		return ShowSnapshot{}, fmt.Errorf("layout: get show: %w", err)
	}
	if lv != nil {
		snap.LayoutVersion = *lv
	}
	snap.SeatIDs = seats
	return snap, nil
}

// EnsureLoaded makes sure Redis layout:{S} exists, loading it from Postgres if
// it is missing (cold start, Redis restore, generation bump). Idempotent and
// safe to call concurrently; it never replaces an existing set. Hold callers
// (Task 7) use it as: on LAYOUT_NOT_LOADED -> EnsureLoaded -> retry Hold once.
func (s *Store) EnsureLoaded(ctx context.Context, gate RedisLayout, showID string) error {
	snap, err := s.Get(ctx, showID)
	if err != nil {
		return err
	}
	return gate.EnsureLayout(ctx, showID, snap.SeatIDs)
}

// Reload replaces layout:{S} from Postgres (used after a layout change).
func (s *Store) Reload(ctx context.Context, gate RedisLayout, showID string) error {
	snap, err := s.Get(ctx, showID)
	if err != nil {
		return err
	}
	if len(snap.SeatIDs) == 0 {
		return nil
	}
	return gate.LoadLayout(ctx, showID, snap.SeatIDs)
}

// ShowState is the light view of show_state used on the hold hot path (no
// seat list, no join).
type ShowState struct {
	ShowID      string
	ShowVersion int64
	Status      string
	Hot         bool
}

// State reads show_state only. It is what the hold handler checks on every
// request, so a committed version bump or status change is visible at once.
func (s *Store) State(ctx context.Context, showID string) (ShowState, error) {
	st := ShowState{ShowID: showID}
	err := s.pool.QueryRow(ctx,
		`SELECT show_version, status, hot FROM show_state WHERE show_id=$1`, showID).
		Scan(&st.ShowVersion, &st.Status, &st.Hot)
	if errors.Is(err, pgx.ErrNoRows) {
		return ShowState{}, ErrNotFound
	}
	if err != nil {
		return ShowState{}, fmt.Errorf("layout: get show state: %w", err)
	}
	return st, nil
}
