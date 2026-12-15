// Package reserve implements ReserveSeats, the two-stage Redis/Postgres
// handoff of RFC 0001 section 5, and the Redis recovery worker.
//
// Order of one Reserve (project-rules.md invariants 1, 4, 5, 7):
//
//  1. gate.ToReserving: Redis HELD -> RESERVING (short TTL). Other users still
//     cannot take the seats. No Redis (or generation not ok) means 503: there is
//     no Postgres-only fallback that skips this step (fail closed).
//  2. One Postgres transaction (READ COMMITTED): FOR SHARE on redis_generation,
//     then FOR SHARE on show_state, check generation / showVersion / status,
//     INSERT the PENDING_PAYMENT rows (unique (show_id, seat_id) is the real
//     arbiter), history rows RESERVED, and the SeatsReserved outbox event as the
//     last statement (it takes the per-show aggregate_seq row lock, so that lock
//     is held only for the commit round trip).
//  3. After commit: gate.ToReserved (RESERVED, TTL = reserved_until). Before
//     commit a definitive failure calls gate.AbortReserving; a transient one (a
//     503, or a transport error from ToReserving) calls gate.RestoreHeld, so the
//     hold is HELD again with its original expiry (RFC 0001 amendment 1). Both
//     are best effort; the RESERVING TTL is the backstop. A commit whose outcome is
//     unknown also calls gate.RestoreHeld (RFC 0001 erratum 7). After commit nothing is undone: Postgres is the
//     authority, Redis is repaired (ToReserved, else owner markers) and a retry
//     of the same bookingId returns the stored rows (idempotent).
//
// Lock order is always redis_generation -> show_state -> seat_booking rows (in
// seat-id order) -> aggregate_seq. The generation bump takes only
// redis_generation FOR UPDATE and the catalog consumer only show_state FOR
// UPDATE, so no cycle exists. Seat rows are inserted in sorted order so two
// reservations with overlapping seats cannot deadlock on the unique index.
//
// ownership_version is nextval('ownership_seq') (global, RFC 0001 Erratum 1).
// reserved_until uses Postgres statement_timestamp() (the Postgres clock,
// never the caller's) plus the clamped deadline interval.
//
// Fault injection: Hooks are nil in production. AfterToReserving and
// AfterCommit simulate a process crash (Reserve returns immediately with no
// cleanup); BeforeCommit simulates a failure (rollback, then RestoreHeld for a
// 503 *Error and AbortReserving for anything else).
package reserve

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"regexp"
	"sort"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgconn"
	"github.com/jackc/pgx/v5/pgxpool"

	"seatflow/libs/platform/envx"
	"seatflow/libs/platform/logx"
	"seatflow/services/seat/internal/feed"
	"seatflow/services/seat/internal/metrics"
	"seatflow/services/seat/internal/outbox"
	"seatflow/services/seat/internal/redisgate"
)

// Event identity of everything this package writes to the outbox.
const (
	Producer = "seat"
	Topic    = "seat.events"
)

// Gate is the slice of redisgate.Gate that Reserve uses.
type Gate interface {
	ActiveHold(ctx context.Context, showID, userID string) (redisgate.HoldInfo, bool, error)
	ToReserving(ctx context.Context, showID, userID, holdID string, gen int64, ttl time.Duration) (redisgate.Result, error)
	ToReserved(ctx context.Context, showID, userID, holdID string, gen int64, until time.Time) (redisgate.Result, error)
	AbortReserving(ctx context.Context, showID, userID, holdID string, gen int64) (redisgate.Result, error)
	RestoreHeld(ctx context.Context, showID, userID, holdID string, gen int64, attempt string) (redisgate.Result, error)
	MarkOwned(ctx context.Context, showID string, marks []redisgate.OwnerMark) error
	// Used by confirm / release / sweeper (confirm.go, release.go, sweeper.go).
	MarkOwnedIf(ctx context.Context, showID, holdID string, marks []redisgate.OwnerMark) (int, error)
	ClearOwnerMarks(ctx context.Context, showID string, marks []redisgate.OwnerMark) (int, error)
	Release(ctx context.Context, showID, userID, holdID string, gen int64) (redisgate.Result, error)
}

// Feed receives seat state changes for the live seat feed. Both methods are
// non-blocking and never fail: the feed is a display aid and no reservation
// decision ever reads it. Always called AFTER Postgres decided.
type Feed interface {
	Publish(showID string, changes ...feed.Change)
	Resync(showID string)
}

type nopFeed struct{}

func (nopFeed) Publish(string, ...feed.Change) {}
func (nopFeed) Resync(string)                  {}

// Generation is the fencing generation manager.
type Generation interface {
	Current() (int64, bool)
}

// Rebuilder lazily rebuilds a show's Redis seat keys from Postgres.
type Rebuilder interface {
	EnsureRebuilt(ctx context.Context, showID string) error
}

// Config tunes the Service.
type Config struct {
	HardCap      time.Duration // RESERVE_HARD_CAP: deadline is clamped to now+HardCap
	ReservingTTL time.Duration // RESERVING_TTL: Redis key life between ToReserving and ToReserved
	OpTimeout    time.Duration // per Redis call; default 2s
	TxTimeout    time.Duration // whole Postgres transaction; default 5s
}

// Hooks inject faults in tests. All nil in production.
type Hooks struct {
	AfterToReserving func(ctx context.Context) error // crash after Redis RESERVING
	BeforeCommit     func(ctx context.Context) error // failure just before COMMIT
	AfterCommit      func(ctx context.Context) error // crash after COMMIT, before ToReserved
	// AfterCommitUnknown: COMMIT succeeded, but an error here makes Reserve treat the outcome as unknown.
	AfterCommitUnknown func(ctx context.Context) error
}

// Deps are the collaborators of a Service.
type Deps struct {
	Pool      *pgxpool.Pool
	Gate      Gate
	Gen       Generation
	Outbox    *outbox.Writer
	Rebuilder Rebuilder // optional
	Feed      Feed      // optional: nil disables live feed publishing
	Log       *slog.Logger
}

// Service runs ReserveSeats.
type Service struct {
	cfg Config
	d   Deps
	// Hooks is for tests only.
	Hooks Hooks
}

// NewService builds a Service. Zero timeouts take defaults; HardCap must be positive.
func NewService(cfg Config, d Deps) (*Service, error) {
	if cfg.HardCap <= 0 {
		return nil, errors.New("reserve: HardCap must be positive (RESERVE_HARD_CAP)")
	}
	if cfg.OpTimeout <= 0 {
		cfg.OpTimeout = 2 * time.Second
	}
	if cfg.TxTimeout <= 0 {
		cfg.TxTimeout = 5 * time.Second
	}
	if cfg.ReservingTTL <= 0 {
		cfg.ReservingTTL = 10 * time.Second
	}
	if d.Log == nil {
		d.Log = slog.Default()
	}
	if d.Feed == nil {
		d.Feed = nopFeed{}
	}
	return &Service{cfg: cfg, d: d}, nil
}

// Fencing is the (generation, counter) token returned by Hold.
type Fencing struct {
	Generation int64 `json:"generation"`
	Counter    int64 `json:"counter"`
}

// Request is a ReserveSeats call.
type Request struct {
	BookingID   string
	ShowID      string
	HoldID      string
	UserID      string
	ShowVersion int64
	Fencing     Fencing
	Deadline    time.Time
}

// Seat is one reserved seat with the version of its ownership row.
type Seat struct {
	SeatID           string `json:"seatId"`
	OwnershipVersion int64  `json:"ownershipVersion"`
}

// Result is the outcome of a successful Reserve.
type Result struct {
	BookingID     string
	ShowID        string
	Seats         []Seat // sorted by seat id
	ReservedUntil time.Time
	// Replayed is true when the rows already existed (idempotent retry).
	Replayed bool
}

// Error is an API-level failure.
type Error struct {
	Status  int
	Code    string
	Message string
	SeatIDs []string // SEAT_CONFLICT: every requested seat owned by another booking
	Err     error
}

func (e *Error) Error() string {
	s := fmt.Sprintf("%s: %s", e.Code, e.Message)
	if e.Err != nil {
		s += ": " + e.Err.Error()
	}
	return s
}

// Unwrap returns the underlying cause.
func (e *Error) Unwrap() error { return e.Err }

func errf(status int, code, msg string) *Error {
	return &Error{Status: status, Code: code, Message: msg}
}

var (
	errRecovering = errf(http.StatusServiceUnavailable, "GENERATION_RECOVERING", "seat service is recovering, retry shortly")
	errRedis      = errf(http.StatusServiceUnavailable, "REDIS_UNAVAILABLE", "seat holds are unavailable, retry shortly")
	errHoldBad    = errf(http.StatusConflict, "HOLD_INVALID", "hold is no longer valid")
	errInFlight   = errf(http.StatusConflict, "RESERVE_IN_PROGRESS", "another reserve attempt for this hold is in flight, retry shortly")
)

// minTTL is the shortest reservation we accept; below it Redis TTLs degenerate to 0 ms.
const minTTL = time.Second

var idRe = regexp.MustCompile(`^[A-Za-z0-9_.:@-]{1,128}$`)

// eventIDRe is the alphabet the event payload schemas accept for bookingId and
// showId (no '@'): an id outside it could be stored but never published.
var eventIDRe = regexp.MustCompile(`^[A-Za-z0-9_.:-]{1,128}$`)

func validate(r Request) *Error {
	bad := func(what string) *Error { return errf(http.StatusBadRequest, "VALIDATION_ERROR", what) }
	switch {
	case !eventIDRe.MatchString(r.BookingID):
		return bad("invalid bookingId")
	case !eventIDRe.MatchString(r.ShowID):
		return bad("invalid showId")
	case !idRe.MatchString(r.HoldID):
		return bad("invalid holdId")
	case !idRe.MatchString(r.UserID):
		return bad("invalid userId")
	case r.ShowVersion < 0:
		return bad("invalid showVersion")
	case r.Fencing.Generation < 1 || r.Fencing.Counter < 1:
		return bad("invalid fencing token")
	case r.Deadline.IsZero() || time.Until(r.Deadline) < minTTL:
		return bad("deadline must be at least 1s in the future")
	}
	return nil
}

func (s *Service) deadlineTTL(r Request) time.Duration {
	ttl := time.Until(r.Deadline)
	if ttl > s.cfg.HardCap {
		ttl = s.cfg.HardCap
	}
	return ttl
}

// Reserve runs the two-stage handoff. The returned error is a *Error for every
// API-level outcome; anything else is an injected fault.
func (s *Service) Reserve(ctx context.Context, req Request) (Result, error) {
	if e := validate(req); e != nil {
		return Result{}, e
	}
	log := logx.FromContext(ctx).With("bookingId", req.BookingID, "showId", req.ShowID, "holdId", req.HoldID)
	gen, ok := s.d.Gen.Current()
	if !ok {
		return Result{}, errRecovering
	}
	if s.d.Rebuilder != nil {
		if err := s.d.Rebuilder.EnsureRebuilt(ctx, req.ShowID); err != nil {
			log.Warn("redis rebuild before reserve failed", "error", err.Error())
		}
	}

	// Idempotency first: rows for this booking mean a previous attempt committed.
	if res, found, err := s.existing(ctx, req); err != nil {
		return Result{}, err
	} else if found {
		s.finishRedis(ctx, req, res, gen)
		return res, nil
	}

	if req.Fencing.Generation != gen {
		return Result{}, errHoldBad
	}
	opCtx, cancel := context.WithTimeout(ctx, s.cfg.OpTimeout)
	info, found, err := s.d.Gate.ActiveHold(opCtx, req.ShowID, req.UserID)
	cancel()
	if err != nil {
		return Result{}, s.redisErr(ctx, err)
	}
	if !found || info.HoldID != req.HoldID || info.Generation != req.Fencing.Generation || info.Counter != req.Fencing.Counter {
		return Result{}, errHoldBad
	}
	if info.State != "HELD" {
		// Another attempt for this hold is in flight (RESERVING) or finished (RESERVED).
		return s.notHeld(ctx, req, gen, info.State == "RESERVING")
	}
	if info.ShowVersion != req.ShowVersion {
		return Result{}, &Error{Status: http.StatusConflict, Code: "SHOW_VERSION_MISMATCH", Message: "hold was made for another show version"}
	}
	ttl := s.deadlineTTL(req)

	// Stage 1: Redis HELD -> RESERVING.
	opCtx, cancel = context.WithTimeout(ctx, s.cfg.OpTimeout)
	r1, err := s.d.Gate.ToReserving(opCtx, req.ShowID, req.UserID, req.HoldID, gen, s.cfg.ReservingTTL)
	cancel()
	if err != nil {
		s.restore(ctx, req, gen, r1.Attempt) // the script may have run
		return Result{}, s.redisErr(ctx, err)
	}
	if !r1.OK {
		if r1.Err == "STALE_GENERATION" && !s.genStillCurrent(gen) {
			return Result{}, errRecovering
		}
		return s.notHeld(ctx, req, gen, r1.Err == "BAD_STATE")
	}
	if h := s.Hooks.AfterToReserving; h != nil {
		if err := h(ctx); err != nil {
			return Result{}, err // simulated crash: no cleanup, the RESERVING TTL frees the keys
		}
	}

	// From here on the handoff belongs to Seat, not to the caller: the hold is RESERVING and
	// only the RESERVING_TTL (10 s) stands between it and a free seat. A caller that gives up
	// (Booking's 3.5 s timeout) must not cancel the COMMIT, which would answer "outcome unknown"
	// and leave the hold to expire before Booking's backed-off retry arrives. The transaction is
	// still bounded by TxTimeout, and the retry replays the rows by bookingId, so finishing it is
	// never wasted work. Values (trace and correlation ids) are kept.
	ctx = context.WithoutCancel(ctx)

	// Stage 2: the Postgres transaction.
	res, unknownCommit, err := s.runTx(ctx, req, info.SeatIDs, gen, ttl)
	if err != nil {
		switch {
		case unknownCommit:
			// The commit may or may not have happened (this case must stay first,
			// the error is a 503). Never abort. Put the hold back to HELD at its
			// original expiry (RFC 0001 erratum 7): the retry then finds a hold in
			// both worlds, replays the rows when the commit landed (idempotent) or
			// commits normally when it did not. The probe repairs Redis at once
			// when the rows are already visible.
			s.restore(ctx, req, gen, r1.Attempt)
			s.probeAfterUnknownCommit(ctx, req, gen)
		case transient(err):
			s.restore(ctx, req, gen, r1.Attempt) // the seats stay held: nothing to resync
		default:
			s.abort(ctx, req, gen)
			// The aborted hold's seats are free in Redis again, except any that
			// Postgres says another booking owns: let clients re-read.
			s.d.Feed.Resync(req.ShowID)
		}
		return Result{}, err
	}
	if h := s.Hooks.AfterCommit; h != nil {
		if err := h(ctx); err != nil {
			return Result{}, err // simulated crash after commit
		}
	}
	// Stage 3: Redis RESERVED (best effort; Postgres already decided).
	s.finishRedis(ctx, req, res, gen)
	return res, nil
}

// probeAfterUnknownCommit reads the booking's rows after an unknown commit and, when
// they exist, finishes Redis (RESERVED, or owner markers over the restored hold) without
// waiting for the retry. Rows not visible prove nothing (a commit in flight may still
// land), so nothing is changed then: the restored HELD hold and the replay decide.
// Best effort; errors are logged.
func (s *Service) probeAfterUnknownCommit(ctx context.Context, req Request, gen int64) {
	res, found, err := s.existing(ctx, req)
	if err != nil || !found {
		return
	}
	s.finishRedis(ctx, req, res, gen)
}

// notHeld resolves a hold that is not in HELD state: if the booking's rows exist
// the earlier attempt won (replay); if the hold is RESERVING another attempt is
// still in flight (retry shortly); otherwise the hold is simply invalid.
func (s *Service) notHeld(ctx context.Context, req Request, gen int64, inFlight bool) (Result, error) {
	if res, found, err := s.existing(ctx, req); err != nil {
		return Result{}, err
	} else if found {
		s.finishRedis(ctx, req, res, gen)
		return res, nil
	}
	if inFlight {
		return Result{}, errInFlight
	}
	return Result{}, errHoldBad
}

func (s *Service) genStillCurrent(gen int64) bool {
	g, ok := s.d.Gen.Current()
	return ok && g == gen
}

func (s *Service) redisErr(ctx context.Context, err error) *Error {
	logx.FromContext(ctx).Error("redis call failed during reserve", "error", err.Error())
	if errors.Is(err, redisgate.ErrBadIdentifier) {
		return errf(http.StatusBadRequest, "VALIDATION_ERROR", "invalid identifier")
	}
	return &Error{Status: errRedis.Status, Code: errRedis.Code, Message: errRedis.Message, Err: err}
}

// abort frees a RESERVING hold after a failure before commit (best effort).
func (s *Service) abort(ctx context.Context, req Request, gen int64) {
	c, cancel := context.WithTimeout(context.WithoutCancel(ctx), s.cfg.OpTimeout)
	defer cancel()
	if _, err := s.d.Gate.AbortReserving(c, req.ShowID, req.UserID, req.HoldID, gen); err != nil {
		logx.FromContext(ctx).Warn("abort reserving failed (TTL is the backstop)", "bookingId", req.BookingID, "error", err.Error())
	}
}

// transient reports a failure the caller may retry with the same hold.
func transient(err error) bool {
	var e *Error
	return errors.As(err, &e) && e.Status == http.StatusServiceUnavailable
}

// restore puts the hold this attempt moved to RESERVING back to HELD (best effort).
func (s *Service) restore(ctx context.Context, req Request, gen int64, attempt string) {
	c, cancel := context.WithTimeout(context.WithoutCancel(ctx), s.cfg.OpTimeout)
	defer cancel()
	r, err := s.d.Gate.RestoreHeld(c, req.ShowID, req.UserID, req.HoldID, gen, attempt)
	if err != nil {
		logx.FromContext(ctx).Warn("restoring the hold failed (TTL is the backstop)", "bookingId", req.BookingID, "error", err.Error())
		return
	}
	if r.OK {
		return
	}
	logx.FromContext(ctx).Warn("hold not restored", "bookingId", req.BookingID, "holdId", req.HoldID, "result", r.Err)
	switch r.Err {
	case "EXPIRED", "HOLD_NOT_FOUND", "HOLD_LOST":
		s.d.Feed.Resync(req.ShowID) // the hold is gone (or soon will be): clients re-read
	}
}

// existing returns the rows already owned by this booking, if any.
func (s *Service) existing(ctx context.Context, req Request) (Result, bool, error) {
	c, cancel := context.WithTimeout(ctx, s.cfg.TxTimeout)
	defer cancel()
	rows, err := s.d.Pool.Query(c,
		`SELECT show_id, seat_id, ownership_version,
		        CASE WHEN isfinite(reserved_until) THEN reserved_until ELSE statement_timestamp() END,
		        (status = 'PENDING_PAYMENT' AND reserved_until <= statement_timestamp())
		   FROM seat_booking WHERE booking_id = $1 ORDER BY seat_id`, req.BookingID)
	if err != nil {
		return Result{}, false, dbErr(ctx, "read existing reservation", err)
	}
	defer rows.Close()
	res := Result{BookingID: req.BookingID, Replayed: true}
	expired := false
	for rows.Next() {
		var show, seat string
		var ver int64
		var until time.Time
		var exp bool
		if err := rows.Scan(&show, &seat, &ver, &until, &exp); err != nil {
			return Result{}, false, dbErr(ctx, "scan existing reservation", err)
		}
		expired = expired || exp
		if res.ShowID != "" && res.ShowID != show {
			return Result{}, false, errf(http.StatusConflict, "BOOKING_ID_CONFLICT", "bookingId owns seats in several shows")
		}
		res.ShowID = show
		res.Seats = append(res.Seats, Seat{SeatID: seat, OwnershipVersion: ver})
		if until.After(res.ReservedUntil) {
			res.ReservedUntil = until
		}
	}
	if err := rows.Err(); err != nil {
		return Result{}, false, dbErr(ctx, "read existing reservation", err)
	}
	if len(res.Seats) == 0 {
		return Result{}, false, nil
	}
	if res.ShowID != req.ShowID {
		return Result{}, false, errf(http.StatusConflict, "BOOKING_ID_CONFLICT", "bookingId is already bound to another show")
	}
	rows.Close()
	// The replay must come from the very same reservation: same hold, user and
	// show version as the call that created it (read from the immutable
	// reservation record). Anything else is a reused bookingId.
	var holdID, userID string
	var version int64
	err = s.d.Pool.QueryRow(c, `SELECT hold_id, user_id, show_version FROM reservation WHERE booking_id = $1`, req.BookingID).Scan(&holdID, &userID, &version)
	switch {
	case errors.Is(err, pgx.ErrNoRows): // reserved before migration 0003: no record to compare
	case err != nil:
		return Result{}, false, dbErr(ctx, "read reservation record", err)
	case holdID != req.HoldID || userID != req.UserID || version != req.ShowVersion:
		return Result{}, false, errf(http.StatusConflict, "BOOKING_ID_CONFLICT", "bookingId belongs to a different reservation")
	}
	if expired {
		// Booking treats this as a lost reservation. No Redis repair: the expiry sweeper owns the rows.
		return Result{}, false, errf(http.StatusConflict, "RESERVATION_EXPIRED", "the reservation has expired")
	}
	return res, true, nil
}

func dbErr(ctx context.Context, what string, err error) *Error {
	logx.FromContext(ctx).Error("postgres call failed during reserve", "op", what, "error", err.Error())
	return &Error{Status: http.StatusServiceUnavailable, Code: "DB_UNAVAILABLE", Message: "reservation store unavailable, retry shortly", Err: err}
}

// runTx is stage 2. unknownCommit is true when COMMIT returned an error (the
// outcome is unknown). All other errors happen before COMMIT.
func (s *Service) runTx(ctx context.Context, req Request, seats []string, gen int64, ttl time.Duration) (res Result, unknownCommit bool, err error) {
	sorted := append([]string(nil), seats...)
	sort.Strings(sorted)

	tctx, cancel := context.WithTimeout(ctx, s.cfg.TxTimeout)
	defer cancel()
	tx, err := s.d.Pool.Begin(tctx)
	if err != nil {
		return Result{}, false, dbErr(ctx, "begin", err)
	}
	defer func() { _ = tx.Rollback(context.WithoutCancel(ctx)) }()

	// 1. generation (first lock in the global lock order).
	var dbGen int64
	if err := tx.QueryRow(tctx, `SELECT generation FROM redis_generation WHERE id FOR SHARE`).Scan(&dbGen); err != nil {
		if errors.Is(err, pgx.ErrNoRows) {
			return Result{}, false, errRecovering
		}
		return Result{}, false, dbErr(ctx, "lock generation", err)
	}
	if dbGen != req.Fencing.Generation || dbGen != gen {
		return Result{}, false, errHoldBad
	}
	// 2. show_state.
	var curVersion int64
	var status string
	if err := tx.QueryRow(tctx, `SELECT show_version, status FROM show_state WHERE show_id = $1 FOR SHARE`, req.ShowID).Scan(&curVersion, &status); err != nil {
		if errors.Is(err, pgx.ErrNoRows) {
			return Result{}, false, errf(http.StatusNotFound, "SHOW_NOT_FOUND", "show not found")
		}
		return Result{}, false, dbErr(ctx, "lock show_state", err)
	}
	if status != "OPEN" {
		return Result{}, false, errf(http.StatusConflict, "SHOW_NOT_BOOKABLE", "show is not open for booking")
	}
	if curVersion != req.ShowVersion {
		return Result{}, false, &Error{Status: http.StatusConflict, Code: "SHOW_VERSION_MISMATCH", Message: "show changed, reload it"}
	}
	// 3. seat rows, in seat-id order. The unique key is the arbiter.
	rows, err := tx.Query(tctx,
		`INSERT INTO seat_booking (show_id, seat_id, booking_id, ownership_version, status, reserved_until)
		 SELECT $1, u.seat, $2, nextval('ownership_seq'), 'PENDING_PAYMENT', statement_timestamp() + ($4::bigint * interval '1 millisecond')
		   FROM unnest($3::text[]) WITH ORDINALITY AS u(seat, ord) ORDER BY u.ord
		 RETURNING seat_id, ownership_version, reserved_until`,
		req.ShowID, req.BookingID, sorted, ttl.Milliseconds())
	if err != nil {
		_ = tx.Rollback(context.WithoutCancel(ctx))
		return s.afterInsertError(ctx, req, sorted, err)
	}
	res = Result{BookingID: req.BookingID, ShowID: req.ShowID}
	for rows.Next() {
		var st Seat
		var until time.Time
		if err := rows.Scan(&st.SeatID, &st.OwnershipVersion, &until); err != nil {
			rows.Close()
			return Result{}, false, dbErr(ctx, "scan reservation", err)
		}
		res.Seats = append(res.Seats, st)
		res.ReservedUntil = until
	}
	rows.Close()
	if err := rows.Err(); err != nil { // a unique violation can surface here
		_ = tx.Rollback(context.WithoutCancel(ctx))
		return s.afterInsertError(ctx, req, sorted, err)
	}
	if len(res.Seats) != len(sorted) {
		return Result{}, false, dbErr(ctx, "insert seat rows", fmt.Errorf("inserted %d of %d rows", len(res.Seats), len(sorted)))
	}
	sort.Slice(res.Seats, func(i, j int) bool { return res.Seats[i].SeatID < res.Seats[j].SeatID })

	// 4. history.
	ids := make([]string, len(res.Seats))
	vers := make([]int64, len(res.Seats))
	for i, st := range res.Seats {
		ids[i], vers[i] = st.SeatID, st.OwnershipVersion
	}
	if _, err := tx.Exec(tctx,
		`INSERT INTO seat_hold_history (show_id, seat_id, booking_id, ownership_version, transition)
		 SELECT $1, u.seat, $2, u.ver, 'RESERVED' FROM unnest($3::text[], $4::bigint[]) AS u(seat, ver)`,
		req.ShowID, req.BookingID, ids, vers); err != nil {
		return Result{}, false, dbErr(ctx, "write history", err)
	}
	if _, err := tx.Exec(tctx,
		`INSERT INTO reservation (booking_id, show_id, hold_id, user_id, show_version, seat_ids) VALUES ($1,$2,$3,$4,$5,$6)`,
		req.BookingID, req.ShowID, req.HoldID, req.UserID, req.ShowVersion, ids); err != nil {
		var pe *pgconn.PgError
		if errors.As(err, &pe) && pe.Code == "23505" {
			// The reservation record is immutable and outlives the seat rows: a
			// bookingId whose earlier reservation was released/expired is reused.
			return Result{}, false, errf(http.StatusConflict, "BOOKING_ID_CONFLICT", "bookingId was already used by an earlier reservation")
		}
		return Result{}, false, dbErr(ctx, "write reservation record", err)
	}
	// 5. outbox, last (takes the aggregate_seq row lock until commit).
	env, err := envx.New(Producer, "SeatsReserved", req.ShowID, 0, envx.Actor{ID: req.UserID, Role: "customer"}, ctx, map[string]any{
		"bookingId": req.BookingID, "showId": req.ShowID, "holdId": req.HoldID, "userId": req.UserID, "showVersion": req.ShowVersion,
		"seats": res.Seats, "reservedUntil": res.ReservedUntil.UTC().Format(time.RFC3339Nano),
	})
	if err != nil {
		return Result{}, false, errf(http.StatusInternalServerError, "INTERNAL", "could not build SeatsReserved: "+err.Error())
	}
	if err := s.d.Outbox.Add(tctx, tx, env, Topic, req.ShowID); err != nil {
		return Result{}, false, dbErr(ctx, "write outbox", err)
	}
	if h := s.Hooks.BeforeCommit; h != nil {
		if err := h(ctx); err != nil {
			return Result{}, false, err
		}
	}
	err = tx.Commit(tctx)
	if err == nil {
		if h := s.Hooks.AfterCommitUnknown; h != nil {
			err = h(ctx) // test: the commit landed but its answer is lost
		}
	}
	if err != nil {
		logx.FromContext(ctx).Error("commit failed, outcome unknown", "bookingId", req.BookingID, "error", err.Error())
		return Result{}, true, &Error{Status: http.StatusServiceUnavailable, Code: "DB_UNAVAILABLE",
			Message: "reservation outcome unknown, retry with the same bookingId", Err: err}
	}
	return res, false, nil
}

var detailRe = regexp.MustCompile(`\)=\((.*), (.*)\) already exists`)

// afterInsertError classifies an INSERT failure. A unique violation means
// another booking owns a seat (or a concurrent duplicate of THIS booking just
// committed): the transaction is rolled back by the caller's defer, and the
// conflicting seats are read in a fresh transaction.
func (s *Service) afterInsertError(ctx context.Context, req Request, seats []string, err error) (Result, bool, error) {
	var pe *pgconn.PgError
	if !errors.As(err, &pe) || pe.Code != "23505" {
		return Result{}, false, dbErr(ctx, "insert seat rows", err)
	}
	// The caller already rolled back, so the re-read below is a fresh snapshot that holds no locks.
	fromDetail := ""
	if m := detailRe.FindStringSubmatch(pe.Detail); m != nil {
		fromDetail = m[2]
	}
	c, cancel := context.WithTimeout(context.WithoutCancel(ctx), s.cfg.TxTimeout)
	defer cancel()
	rows, qerr := s.d.Pool.Query(c, `SELECT seat_id, booking_id FROM seat_booking WHERE show_id = $1 AND seat_id = ANY($2)`, req.ShowID, seats)
	if qerr != nil {
		return Result{}, false, dbErr(ctx, "read conflicting seats", qerr)
	}
	defer rows.Close()
	mine := 0
	conflicts := map[string]bool{}
	for rows.Next() {
		var seat, booking string
		if err := rows.Scan(&seat, &booking); err != nil {
			return Result{}, false, dbErr(ctx, "scan conflicting seats", err)
		}
		if booking == req.BookingID {
			mine++
		} else {
			conflicts[seat] = true
		}
	}
	if err := rows.Err(); err != nil {
		return Result{}, false, dbErr(ctx, "read conflicting seats", err)
	}
	if len(conflicts) > 0 {
		// Another booking's row stopped this reservation. The holds should never let it get this far.
		metrics.DoubleBookingPrevented.Inc()
		logx.FromContext(ctx).Error("double booking prevented", "alert", "double_booking_prevented",
			"bookingId", req.BookingID, "showId", req.ShowID)
	}
	if mine == len(seats) {
		// A concurrent duplicate of this very booking committed first.
		res, found, e := s.existing(ctx, req)
		if e != nil {
			return Result{}, false, e
		}
		if found {
			return res, false, nil
		}
	}
	if len(conflicts) == 0 && fromDetail != "" {
		conflicts[fromDetail] = true // the owner released it between the violation and the re-read
	}
	if len(conflicts) == 0 {
		conflicts = map[string]bool{}
		for _, st := range seats {
			conflicts[st] = true
		}
	}
	out := make([]string, 0, len(conflicts))
	for st := range conflicts {
		out = append(out, st)
	}
	sort.Strings(out)
	return Result{}, false, &Error{Status: http.StatusConflict, Code: "SEAT_CONFLICT", Message: "seats already owned: " + strings.Join(out, ","), SeatIDs: out}
}

// finishRedis completes (or repairs) the Redis side after Postgres decided:
// RESERVED via ToReserved; when the hold is gone or lost, owner markers so the
// seat map and Hold conflict checks stay correct. Never fails the request.
func (s *Service) finishRedis(ctx context.Context, req Request, res Result, gen int64) {
	remaining := time.Until(res.ReservedUntil)
	if remaining <= 0 {
		return // already past its deadline: the expiry sweeper owns it
	}
	ids := make([]string, len(res.Seats))
	for i, st := range res.Seats {
		ids[i] = st.SeatID
	}
	s.d.Feed.Publish(req.ShowID, feed.Changes(feed.StateReserved, ids...)...)
	log := logx.FromContext(ctx)
	c, cancel := context.WithTimeout(context.WithoutCancel(ctx), s.cfg.OpTimeout)
	defer cancel()
	r, err := s.d.Gate.ToReserved(c, req.ShowID, req.UserID, req.HoldID, req.Fencing.Generation, res.ReservedUntil)
	if err == nil && r.OK {
		return
	}
	// BAD_STATE means "already RESERVED" or "HELD again" (a restored hold): check.
	heldAgain := false
	if err == nil && r.Err == "BAD_STATE" {
		info, found, aerr := s.d.Gate.ActiveHold(c, req.ShowID, req.UserID)
		if aerr == nil && found && info.HoldID == req.HoldID {
			if info.State == "RESERVED" {
				return
			}
			heldAgain = info.State == "HELD"
		}
	}
	marks := make([]redisgate.OwnerMark, len(res.Seats))
	for i, st := range res.Seats {
		marks[i] = redisgate.OwnerMark{SeatID: st.SeatID, BookingID: req.BookingID, TTL: remaining}
	}
	// Conditional: only over an absent key, this booking's marker or this request's
	// own hold. A replay racing a release (and a new owner's key) is left alone.
	if _, merr := s.d.Gate.MarkOwnedIf(c, req.ShowID, req.HoldID, marks); merr != nil {
		log.Warn("redis repair after reserve failed; the retry or the recovery worker will fix it", "bookingId", req.BookingID, "error", merr.Error())
		return
	}
	if heldAgain {
		// The markers replaced the seat keys; drop holdrec and uhold so they do not
		// block the user's next hold. Release leaves the markers alone.
		if derr := s.dropStaleHold(c, holdRef{showID: req.ShowID, holdID: req.HoldID, userID: req.UserID}); derr != nil {
			log.Warn("could not drop the committed booking's hold; it expires by itself", "bookingId", req.BookingID, "error", derr.Error())
		}
	}
	log.Info("redis repaired from postgres after reserve", "bookingId", req.BookingID, "toReservedErr", fmt.Sprint(err), "toReserved", r.Err)
}
