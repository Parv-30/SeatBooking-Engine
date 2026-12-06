// Package hold implements the hold / renew / release HTTP API of the Seat
// Service (RFC 0001 sections 3 and 10).
//
// Idempotency semantics: a successful hold is stored under
// idem:{<show>}:<hash(user)>:<key> with TTL = HoldTTL (the hold's original
// life). Within that window the same user + key + body replays the original
// 201; a different body is 422. The record is NOT extended by renew and NOT
// deleted by release or expiry of a renewed hold, so a replay after release
// returns the original (now dead) hold: clients must use a fresh key per
// attempt. Failed attempts are never stored. If a hold was created but its
// response was lost, a retry with the same seat set and showVersion recovers
// that same hold (same holdId, expiresAt, fencing) instead of 409.
//
// Redis holds are an optimization, Postgres is the authority on seats
// (project-rules.md invariant 1); nothing here writes seat_booking. This package fails
// closed (invariant 5): when the generation manager is not ok, or Redis errors,
// every request gets 503 and there is never a Postgres fallback.
package hold

import (
	"context"
	"crypto/ed25519"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"log/slog"
	"net/http"
	"strings"
	"sync"
	"time"

	"github.com/google/uuid"
	"golang.org/x/sync/singleflight"

	"seatflow/libs/platform/admission"
	"seatflow/libs/platform/logx"
	"seatflow/services/seat/internal/feed"
	"seatflow/services/seat/internal/layout"
	"seatflow/services/seat/internal/redisgate"
)

// Gate is the slice of redisgate.Gate the hold API uses.
type Gate interface {
	Hold(ctx context.Context, p redisgate.HoldParams) (redisgate.Result, error)
	Renew(ctx context.Context, showID, userID, holdID string, gen int64, ttl time.Duration) (redisgate.Result, error)
	Release(ctx context.Context, showID, userID, holdID string, gen int64) (redisgate.Result, error)
	// ActiveHold is a read-only lookup of the caller's own active hold.
	ActiveHold(ctx context.Context, showID, userID string) (redisgate.HoldInfo, bool, error)
}

// Shows gives the current Postgres show_state and (re)loads the Redis layout.
type Shows interface {
	State(ctx context.Context, showID string) (layout.ShowState, error)
	EnsureLoaded(ctx context.Context, showID string) error
}

// Generation is the fencing generation manager.
type Generation interface {
	Current() (int64, bool)
}

// Recovery rebuilds a show's Redis seat keys from Postgres (once per show per
// generation) so a Redis that lost data cannot hand out seats Postgres owns.
type Recovery interface {
	EnsureRebuilt(ctx context.Context, showID string) error
}

// Revocations answers whether an admission token (by jti) was revoked.
type Revocations interface {
	Revoked(ctx context.Context, showID, jti string) (bool, error)
}

// Feed receives seat state changes for the live seat feed. Publish never
// blocks or fails (the feed is a display aid, never read by a hold decision).
type Feed interface {
	Publish(showID string, changes ...feed.Change)
}

type nopFeed struct{}

func (nopFeed) Publish(string, ...feed.Change) {}

// Config tunes the Service.
type Config struct {
	MaxSeats           int
	HoldTTL            time.Duration
	ConcurrencyPerShow int
	AdmissionKey       ed25519.PublicKey
	OpTimeout          time.Duration // per Redis call; default 2s
}

// Deps are the collaborators of a Service.
type Deps struct {
	Gate        Gate
	Shows       Shows
	Gen         Generation
	Revocations Revocations
	Idem        IdemStore
	Events      Events
	// Feed is optional (nil disables live feed publishing).
	Feed Feed
	// Recovery is optional (nil skips it): the lazy rebuild runs before the first
	// hold of a show under a new generation.
	Recovery Recovery
	Log      *slog.Logger
	Now      func() time.Time
}

// Error is an API error: status, machine code and optional extras.
type Error struct {
	Status     int
	Code       string
	Message    string
	Extra      map[string]any
	RetryAfter time.Duration
}

func (e *Error) Error() string { return e.Code + ": " + e.Message }

func errf(status int, code, msg string) *Error {
	return &Error{Status: status, Code: code, Message: msg}
}

var (
	errRecovering = &Error{Status: http.StatusServiceUnavailable, Code: "GENERATION_RECOVERING",
		Message: "seat service is recovering, retry shortly", Extra: map[string]any{"category": "SEAT_SERVICE_OVERLOADED"}, RetryAfter: time.Second}
	errRedis = &Error{Status: http.StatusServiceUnavailable, Code: "REDIS_UNAVAILABLE",
		Message: "seat service unavailable, retry shortly", Extra: map[string]any{"category": "SEAT_SERVICE_OVERLOADED"}, RetryAfter: time.Second}
	errOverloaded = &Error{Status: http.StatusServiceUnavailable, Code: "SEAT_SERVICE_OVERLOADED",
		Message: "too many concurrent requests for this show", RetryAfter: time.Second}
	errHoldNotFound = errf(http.StatusNotFound, "HOLD_NOT_FOUND", "hold not found")
	errShowNotFound = errf(http.StatusNotFound, "SHOW_NOT_FOUND", "show not found")
)

// Fencing is the (generation, counter) token of a hold.
type Fencing struct {
	Generation int64 `json:"generation"`
	Counter    int64 `json:"counter"`
}

// HoldResponse is the 201 body.
type HoldResponse struct {
	HoldID    string   `json:"holdId"`
	ExpiresAt string   `json:"expiresAt"`
	SeatIDs   []string `json:"seatIds"`
	Fencing   Fencing  `json:"fencing"`
}

// RenewResponse is the renew 200 body.
type RenewResponse struct {
	HoldID    string `json:"holdId"`
	ExpiresAt string `json:"expiresAt"`
}

// HoldRequest is the parsed, validated input of Service.Hold.
type HoldRequest struct {
	UserID         string
	ShowID         string
	IdemKey        string
	AdmissionToken string
	SeatIDs        []string
	ShowVersion    int64
}

// Reply is a ready-to-write JSON response.
type Reply struct {
	Status int
	Body   []byte
}

// Service holds the hold/renew/release business logic.
type Service struct {
	cfg  Config
	d    Deps
	sems *showSems
	sf   singleflight.Group // coalesces concurrent show_state reads
}

// NewService builds a Service.
func NewService(cfg Config, d Deps) *Service {
	if cfg.OpTimeout <= 0 {
		cfg.OpTimeout = 2 * time.Second
	}
	if d.Now == nil {
		d.Now = time.Now
	}
	if d.Log == nil {
		d.Log = slog.Default()
	}
	if d.Events == nil {
		d.Events = NopEvents{}
	}
	if d.Feed == nil {
		d.Feed = nopFeed{}
	}
	return &Service{cfg: cfg, d: d, sems: newShowSems(cfg.ConcurrencyPerShow)}
}

// ---- validation helpers ----

const (
	maxIDLen      = 64
	maxIdemKeyLen = 128
	maxSeatIDLen  = 16
)

func idChar(c byte, extra string) bool {
	return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || strings.IndexByte(extra, c) >= 0
}

func validToken(s string, maxLen int, extra string) bool {
	if s == "" || len(s) > maxLen {
		return false
	}
	for i := 0; i < len(s); i++ {
		if !idChar(s[i], extra) {
			return false
		}
	}
	return true
}

// ValidShowID reports whether s is a safe show id (also a Redis hash-tag member).
func ValidShowID(s string) bool { return validToken(s, maxIDLen, "_.:-") }

// ValidIdemKey reports whether s is an acceptable Idempotency-Key.
func ValidIdemKey(s string) bool { return validToken(s, maxIdemKeyLen, "_.:-") }

// ValidSeatID reports whether s is an acceptable seat id.
func ValidSeatID(s string) bool { return validToken(s, maxSeatIDLen, "_-") }

// safeUser rejects subjects that would corrupt Redis keys or the seat CSV.
func safeUser(u string) bool {
	return u != "" && len(u) <= 128 && !strings.ContainsAny(u, "{},\\")
}

// ValidateSeats checks count, charset and uniqueness. A nil error means the
// seat list is acceptable to send to the Gate.
func (s *Service) ValidateSeats(seats []string) *Error {
	if len(seats) == 0 {
		return errf(http.StatusBadRequest, "VALIDATION_ERROR", "seatIds must not be empty")
	}
	if len(seats) > s.cfg.MaxSeats {
		return errf(http.StatusBadRequest, "CAP_EXCEEDED", "too many seats in one hold")
	}
	seen := make(map[string]struct{}, len(seats))
	for _, id := range seats {
		if !ValidSeatID(id) {
			return errf(http.StatusBadRequest, "VALIDATION_ERROR", "invalid seat id")
		}
		if _, dup := seen[id]; dup {
			return errf(http.StatusBadRequest, "DUPLICATE_SEAT", "duplicate seat id")
		}
		seen[id] = struct{}{}
	}
	return nil
}

func bodyHash(seats []string, version int64) string {
	b, _ := json.Marshal(struct {
		S []string `json:"s"`
		V int64    `json:"v"`
	}{seats, version})
	h := sha256.Sum256(b)
	return hex.EncodeToString(h[:])
}

// ---- Hold ----

// Hold creates a hold for the caller.
func (s *Service) Hold(ctx context.Context, req HoldRequest) (Reply, *Error) {
	if !safeUser(req.UserID) {
		return Reply{}, errf(http.StatusForbidden, "FORBIDDEN", "unsupported subject")
	}
	if !ValidShowID(req.ShowID) {
		return Reply{}, errShowNotFound
	}
	if !ValidIdemKey(req.IdemKey) {
		return Reply{}, errf(http.StatusBadRequest, "IDEMPOTENCY_KEY_INVALID", "Idempotency-Key must be 1-128 chars of [A-Za-z0-9_.:-]")
	}
	if e := s.ValidateSeats(req.SeatIDs); e != nil {
		return Reply{}, e
	}
	// Fail closed before touching anything else (invariant 5).
	gen, ok := s.d.Gen.Current()
	if !ok {
		return Reply{}, errRecovering
	}
	// Current show state from Postgres on every request: a committed version
	// bump or status change is visible immediately (no cache).
	st, err := s.showState(ctx, req.ShowID)
	if errors.Is(err, layout.ErrNotFound) {
		return Reply{}, errShowNotFound
	}
	if err != nil {
		logx.FromContext(ctx).Error("show state lookup failed", "error", err.Error())
		return Reply{}, errf(http.StatusServiceUnavailable, "SHOW_STATE_UNAVAILABLE", "show state unavailable")
	}
	if st.Status != layout.StatusOpen {
		return Reply{}, errf(http.StatusConflict, "SHOW_NOT_BOOKABLE", "show is not open for booking")
	}
	if req.ShowVersion != st.ShowVersion {
		return Reply{}, &Error{Status: http.StatusConflict, Code: "SHOW_VERSION_MISMATCH", Message: "show changed, reload it",
			Extra: map[string]any{"currentShowVersion": st.ShowVersion}}
	}
	if st.Hot {
		if e := s.checkAdmission(ctx, req.UserID, req.ShowID, req.AdmissionToken); e != nil {
			return Reply{}, e
		}
	}

	release, ok := s.sems.acquire(req.ShowID)
	if !ok {
		return Reply{}, errOverloaded
	}
	defer release()

	hash := bodyHash(req.SeatIDs, req.ShowVersion)
	ik := IdemKey{ShowID: req.ShowID, UserID: req.UserID, Key: req.IdemKey}
	opCtx, cancel := context.WithTimeout(ctx, s.cfg.OpTimeout)
	begin, err := s.d.Idem.Begin(opCtx, ik, hash)
	cancel()
	if err != nil {
		logx.FromContext(ctx).Error("idempotency store failed", "error", err.Error())
		return Reply{}, errRedis
	}
	switch begin.Outcome {
	case IdemReplay:
		return Reply{Status: begin.Status, Body: begin.Body}, nil
	case IdemReused:
		return Reply{}, errf(http.StatusUnprocessableEntity, "IDEMPOTENCY_KEY_REUSED", "Idempotency-Key was used with a different request body")
	case IdemInProgress:
		return Reply{}, &Error{Status: http.StatusConflict, Code: "IDEMPOTENCY_IN_PROGRESS",
			Message: "a request with this Idempotency-Key is still being processed", RetryAfter: time.Second}
	}
	// IdemStarted: this request owns the placeholder and must finish or abort it.
	finished := false
	defer func() {
		if !finished {
			s.idemAbort(ctx, ik, begin.Nonce)
		}
	}()

	resp, expires, e := s.doHold(ctx, req, gen, st.ShowVersion)
	if e != nil {
		return Reply{}, e
	}
	body, _ := json.Marshal(resp)
	ttl := min(s.cfg.HoldTTL, expires.Sub(s.d.Now()))
	if ttl <= 0 {
		ttl = time.Millisecond
	}
	// Detached so a client disconnect cannot lose the stored answer of a hold
	// that already exists.
	fctx, fcancel := context.WithTimeout(context.WithoutCancel(ctx), s.cfg.OpTimeout)
	ferr := s.d.Idem.Finish(fctx, ik, begin.Nonce, http.StatusCreated, body, ttl)
	fcancel()
	if ferr != nil {
		// The hold exists; the client still gets its 201. A retry would see
		// ACTIVE_HOLD_EXISTS, which protects the invariant.
		logx.FromContext(ctx).Warn("idempotency finish failed", "error", ferr.Error())
	} else {
		finished = true
	}
	s.emitHeld(ctx, req, resp, st.ShowVersion, gen)
	s.publishHeld(req.ShowID, resp.SeatIDs, resp.ExpiresAt)
	return Reply{Status: http.StatusCreated, Body: body}, nil
}

func (s *Service) idemAbort(ctx context.Context, k IdemKey, nonce string) {
	c, cancel := context.WithTimeout(context.WithoutCancel(ctx), s.cfg.OpTimeout)
	defer cancel()
	if err := s.d.Idem.Abort(c, k, nonce); err != nil {
		logx.FromContext(ctx).Warn("idempotency abort failed", "error", err.Error())
	}
}

func (s *Service) doHold(ctx context.Context, req HoldRequest, gen, version int64) (HoldResponse, time.Time, *Error) {
	if s.d.Recovery != nil {
		rctx, rcancel := context.WithTimeout(ctx, 3*s.cfg.OpTimeout)
		rerr := s.d.Recovery.EnsureRebuilt(rctx, req.ShowID)
		rcancel()
		if rerr != nil {
			logx.FromContext(ctx).Error("redis rebuild failed; holds fail closed", "error", rerr.Error())
			return HoldResponse{}, time.Time{}, errRedis
		}
	}
	holdID := uuid.NewString()
	now := s.d.Now()
	p := redisgate.HoldParams{ShowID: req.ShowID, UserID: req.UserID, HoldID: holdID, SeatIDs: req.SeatIDs,
		ShowVersion: version, Generation: gen, TTL: s.cfg.HoldTTL, MaxSeats: s.cfg.MaxSeats, Now: now}

	res, e := s.callHold(ctx, p)
	if e == nil && !res.OK && res.Err == "LAYOUT_NOT_LOADED" {
		// Cold start, Redis restore or generation bump: reload layout from
		// Postgres and retry exactly once.
		lctx, cancel := context.WithTimeout(ctx, s.cfg.OpTimeout)
		lerr := s.d.Shows.EnsureLoaded(lctx, req.ShowID)
		cancel()
		if lerr != nil {
			if errors.Is(lerr, layout.ErrNotFound) {
				return HoldResponse{}, time.Time{}, errShowNotFound
			}
			logx.FromContext(ctx).Error("layout load failed", "error", lerr.Error())
			return HoldResponse{}, time.Time{}, errRedis
		}
		res, e = s.callHold(ctx, p)
	}
	// Orphaned-hold recovery: the Lua may have run while its response was lost
	// (timeout, cancel, crash before the idempotency record). Both an ambiguous
	// Redis error and ACTIVE_HOLD_EXISTS can mean "this caller's earlier attempt
	// succeeded". Read the caller's own hold (read-only) and, if it is exactly
	// this request, return it; never create a second hold.
	if e == errRedis || (e == nil && !res.OK && res.Err == "ACTIVE_HOLD_EXISTS") {
		if r, exp, ok := s.recoverHold(ctx, req, version); ok {
			return r, exp, nil
		}
	}
	if e != nil {
		return HoldResponse{}, time.Time{}, e
	}
	if !res.OK {
		return HoldResponse{}, time.Time{}, mapHoldErr(res)
	}
	// Millisecond precision: identical to what Redis records, so a recovered
	// hold reports the very same expiresAt.
	exp := time.UnixMilli(now.UnixMilli()).Add(s.cfg.HoldTTL).UTC()
	return HoldResponse{
		HoldID:    holdID,
		ExpiresAt: exp.Format(time.RFC3339Nano),
		SeatIDs:   req.SeatIDs,
		Fencing:   Fencing{Generation: gen, Counter: res.Counter},
	}, exp, nil
}

func (s *Service) recoverHold(ctx context.Context, req HoldRequest, version int64) (HoldResponse, time.Time, bool) {
	c, cancel := context.WithTimeout(ctx, s.cfg.OpTimeout)
	defer cancel()
	info, ok, err := s.d.Gate.ActiveHold(c, req.ShowID, req.UserID)
	if err != nil || !ok || info.State != "HELD" || info.ShowVersion != version ||
		!info.ExpiresAt.After(s.d.Now()) || !sameSet(info.SeatIDs, req.SeatIDs) {
		return HoldResponse{}, time.Time{}, false
	}
	logx.FromContext(ctx).Info("recovered orphaned hold", "showId", req.ShowID, "holdId", info.HoldID)
	return HoldResponse{
		HoldID:    info.HoldID,
		ExpiresAt: info.ExpiresAt.Format(time.RFC3339Nano),
		SeatIDs:   info.SeatIDs,
		Fencing:   Fencing{Generation: info.Generation, Counter: info.Counter},
	}, info.ExpiresAt, true
}

func sameSet(a, b []string) bool {
	if len(a) != len(b) {
		return false
	}
	m := make(map[string]struct{}, len(a))
	for _, x := range a {
		m[x] = struct{}{}
	}
	for _, x := range b {
		if _, ok := m[x]; !ok {
			return false
		}
	}
	return len(m) == len(b)
}

// showState reads show_state with a timeout, coalescing concurrent lookups of
// the same show into one query (a spike sends thousands of holds at one row).
// There is no cache: a lookup that starts after a committed change sees it.
func (s *Service) showState(ctx context.Context, showID string) (layout.ShowState, error) {
	ch := s.sf.DoChan(showID, func() (any, error) {
		c, cancel := context.WithTimeout(context.WithoutCancel(ctx), s.cfg.OpTimeout)
		defer cancel()
		return s.d.Shows.State(c, showID)
	})
	select {
	case r := <-ch:
		if r.Err != nil {
			return layout.ShowState{}, r.Err
		}
		return r.Val.(layout.ShowState), nil
	case <-ctx.Done():
		return layout.ShowState{}, ctx.Err()
	}
}

func (s *Service) callHold(ctx context.Context, p redisgate.HoldParams) (redisgate.Result, *Error) {
	c, cancel := context.WithTimeout(ctx, s.cfg.OpTimeout)
	defer cancel()
	res, err := s.d.Gate.Hold(c, p)
	if err != nil {
		return redisgate.Result{}, gateErr(ctx, err)
	}
	return res, nil
}

func gateErr(ctx context.Context, err error) *Error {
	if errors.Is(err, redisgate.ErrBadIdentifier) {
		return errf(http.StatusBadRequest, "VALIDATION_ERROR", "invalid identifier")
	}
	logx.FromContext(ctx).Error("redis call failed", "error", err.Error())
	return errRedis
}

func mapHoldErr(r redisgate.Result) *Error {
	switch r.Err {
	case "SEAT_HELD":
		return &Error{Status: http.StatusConflict, Code: "SEAT_ALREADY_HELD", Message: "one or more seats are already held",
			Extra: map[string]any{"seatIds": r.FailedSeats}}
	case "ACTIVE_HOLD_EXISTS":
		return errf(http.StatusConflict, "ACTIVE_HOLD_EXISTS", "you already have an active hold for this show")
	case "CAP_EXCEEDED", "DUPLICATE_SEAT", "UNKNOWN_SEAT":
		return errf(http.StatusBadRequest, r.Err, "invalid seat selection")
	case "STALE_GENERATION":
		return errRecovering
	case "LAYOUT_NOT_LOADED":
		return errf(http.StatusServiceUnavailable, "LAYOUT_UNAVAILABLE", "show layout unavailable, retry shortly")
	case "BAD_ARGS":
		return errf(http.StatusBadRequest, "VALIDATION_ERROR", "invalid request")
	}
	return errf(http.StatusInternalServerError, "INTERNAL", "internal error")
}

// ---- admission ----

func (s *Service) checkAdmission(ctx context.Context, userID, showID, token string) *Error {
	if token == "" {
		return errf(http.StatusForbidden, "ADMISSION_REQUIRED", "an admission token is required for this show")
	}
	bad := errf(http.StatusForbidden, "ADMISSION_INVALID", "admission token is invalid or expired")
	c, err := admission.Verify(s.cfg.AdmissionKey, token, s.d.Now())
	if err != nil || c.UserID != userID || c.ShowID != showID {
		return bad
	}
	rctx, cancel := context.WithTimeout(ctx, s.cfg.OpTimeout)
	defer cancel()
	revoked, err := s.d.Revocations.Revoked(rctx, showID, c.JTI)
	if err != nil {
		logx.FromContext(ctx).Error("revocation check failed", "error", err.Error())
		return errRedis
	}
	if revoked {
		return bad
	}
	// A valid lease is never consumed: a failed hold or retry reuses it.
	return nil
}

// ---- Renew / Release ----

// Renew extends the caller's HELD hold once.
func (s *Service) Renew(ctx context.Context, userID, showID, holdID string) (Reply, *Error) {
	var out Reply
	var seats []string
	e := s.ownerOp(ctx, userID, showID, holdID, func(c context.Context, gen int64) (redisgate.Result, error) {
		res, err := s.d.Gate.Renew(c, showID, userID, holdID, gen, s.cfg.HoldTTL)
		seats = res.HoldSeats
		return res, err
	}, func() {
		exp := s.d.Now().Add(s.cfg.HoldTTL).UTC().Format(time.RFC3339Nano)
		b, _ := json.Marshal(RenewResponse{HoldID: holdID, ExpiresAt: exp})
		out = Reply{Status: http.StatusOK, Body: b}
		s.publishHeld(showID, seats, exp) // the new expiry
	})
	return out, e
}

// Release releases the caller's hold.
func (s *Service) Release(ctx context.Context, userID, showID, holdID string) *Error {
	var gen int64
	var seats []string
	e := s.ownerOp(ctx, userID, showID, holdID, func(c context.Context, g int64) (redisgate.Result, error) {
		gen = g
		res, err := s.d.Gate.Release(c, showID, userID, holdID, g)
		seats = res.HoldSeats
		return res, err
	}, func() {})
	if e == nil {
		s.d.Feed.Publish(showID, feed.Changes(feed.StateAvailable, seats...)...)
		ev := SeatHoldReleased{ShowID: showID, HoldID: holdID, UserID: userID, Reason: "RELEASED", Generation: gen}
		ectx, cancel := context.WithTimeout(context.WithoutCancel(ctx), s.cfg.OpTimeout)
		defer cancel()
		if err := s.d.Events.SeatHoldReleased(ectx, ev); err != nil {
			logx.FromContext(ctx).Warn("emit SeatHoldReleased failed", "error", err.Error())
		}
	}
	return e
}

func (s *Service) ownerOp(ctx context.Context, userID, showID, holdID string,
	call func(context.Context, int64) (redisgate.Result, error), ok func()) *Error {
	if !safeUser(userID) {
		return errf(http.StatusForbidden, "FORBIDDEN", "unsupported subject")
	}
	if !ValidShowID(showID) {
		return errShowNotFound
	}
	if _, err := uuid.Parse(holdID); err != nil {
		return errHoldNotFound
	}
	gen, genOK := s.d.Gen.Current()
	if !genOK {
		return errRecovering
	}
	// Existence check bounds the per-show semaphore map to real shows. The
	// status is irrelevant: users may always release or renew-fail on any show.
	if _, err := s.showState(ctx, showID); err != nil {
		if errors.Is(err, layout.ErrNotFound) {
			return errShowNotFound
		}
		logx.FromContext(ctx).Error("show state lookup failed", "error", err.Error())
		return errf(http.StatusServiceUnavailable, "SHOW_STATE_UNAVAILABLE", "show state unavailable")
	}
	release, acquired := s.sems.acquire(showID)
	if !acquired {
		return errOverloaded
	}
	defer release()
	c, cancel := context.WithTimeout(ctx, s.cfg.OpTimeout)
	defer cancel()
	res, err := call(c, gen)
	if err != nil {
		return gateErr(ctx, err)
	}
	if res.OK {
		ok()
		return nil
	}
	switch res.Err {
	// Another user's hold is indistinguishable from a missing one (no probing).
	case "HOLD_NOT_FOUND", "NOT_OWNER", "HOLD_MISMATCH":
		return errHoldNotFound
	case "STALE_GENERATION":
		return errRecovering
	case "RENEW_LIMIT":
		return errf(http.StatusConflict, "RENEW_LIMIT", "this hold was already renewed once")
	case "HOLD_LOST":
		return errf(http.StatusConflict, "HOLD_LOST", "the hold no longer owns all its seats")
	case "BAD_STATE":
		return errf(http.StatusConflict, "HOLD_NOT_RENEWABLE", "the hold is already being reserved")
	case "BAD_ARGS":
		return errf(http.StatusBadRequest, "VALIDATION_ERROR", "invalid request")
	}
	return errf(http.StatusInternalServerError, "INTERNAL", "internal error")
}

// publishHeld tells the live feed that seats are HELD until expiresAt. Best
// effort and non-blocking: a feed problem never affects the hold.
func (s *Service) publishHeld(showID string, seatIDs []string, expiresAt string) {
	ch := make([]feed.Change, len(seatIDs))
	for i, id := range seatIDs {
		ch[i] = feed.Change{SeatID: id, State: feed.StateHeld, ExpiresAt: expiresAt}
	}
	s.d.Feed.Publish(showID, ch...)
}

func (s *Service) emitHeld(ctx context.Context, req HoldRequest, resp HoldResponse, version, gen int64) {
	exp, _ := time.Parse(time.RFC3339Nano, resp.ExpiresAt)
	ev := SeatHeld{ShowID: req.ShowID, HoldID: resp.HoldID, UserID: req.UserID, SeatIDs: req.SeatIDs,
		ShowVersion: version, Generation: gen, Counter: resp.Fencing.Counter, ExpiresAt: exp}
	ectx, cancel := context.WithTimeout(context.WithoutCancel(ctx), s.cfg.OpTimeout)
	defer cancel()
	if err := s.d.Events.SeatHeld(ectx, ev); err != nil {
		logx.FromContext(ctx).Warn("emit SeatHeld failed", "error", err.Error())
	}
}

// ---- per-show concurrency bound ----

type showSems struct {
	limit int
	mu    sync.RWMutex
	m     map[string]chan struct{}
}

func newShowSems(limit int) *showSems {
	if limit <= 0 {
		limit = 512
	}
	return &showSems{limit: limit, m: map[string]chan struct{}{}}
}

// acquire never blocks: when the show is at its bound it returns ok=false.
func (s *showSems) acquire(show string) (release func(), ok bool) {
	s.mu.RLock()
	ch := s.m[show]
	s.mu.RUnlock()
	if ch == nil {
		s.mu.Lock()
		if ch = s.m[show]; ch == nil {
			ch = make(chan struct{}, s.limit)
			s.m[show] = ch
		}
		s.mu.Unlock()
	}
	select {
	case ch <- struct{}{}:
		return func() { <-ch }, true
	default:
		return nil, false
	}
}
