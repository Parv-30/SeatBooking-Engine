// Package redisgate is the Redis side of seat holds: atomic Lua scripts behind
// a typed wrapper.
//
// Operational caveats (by design, see the Seat Ownership RFC section 4):
//   - Seat keys written under an old generation block those seats until their TTL
//     (at most 5 minutes) and cannot be released: every script fails closed with
//     STALE_GENERATION once sf:gen moves on.
//   - sf:gen is one global key outside every show hash slot, so Redis Cluster is
//     unsupported (CROSSSLOT). Use a single Redis (with replicas for failover).
//
// Redis is an optimization; Postgres is the authority
// on seats (project-rules.md invariant 1). Every script validates before it writes
// (Lua cannot roll back) and touches only keys declared in KEYS.
package redisgate

import (
	"context"
	"embed"
	"encoding/json"
	"errors"
	"fmt"
	"math/rand"
	"strconv"
	"strings"
	"time"

	"github.com/google/uuid"
	"github.com/redis/go-redis/v9"
)

//go:embed scripts/*.lua
var scriptFS embed.FS

// Result is the decoded script outcome.
type Result struct {
	OK          bool     `json:"ok"`
	Err         string   `json:"err,omitempty"`
	FailedSeats []string `json:"seats,omitempty"`
	Counter     int64    `json:"counter,omitempty"`
	// HoldSeats is the hold's seat list as read from its record by Renew,
	// Release, ToReserving, ToReserved, AbortReserving and RestoreHeld (Go side only; the
	// script re-checks it atomically). The live seat feed uses it.
	HoldSeats []string `json:"-"`
	// Attempt is the random id ToReserving stored in the hold record, set even
	// when ToReserving returns an error (the script may have run). RestoreHeld
	// needs it.
	Attempt string `json:"-"`
}

// HoldParams are the inputs of Hold.
type HoldParams struct {
	ShowID      string
	UserID      string
	HoldID      string
	SeatIDs     []string
	ShowVersion int64
	Generation  int64
	TTL         time.Duration
	MaxSeats    int
	Now         time.Time
}

// Gate runs the hold scripts against one Redis.
type Gate struct {
	rdb                                                                                                               *redis.Client
	hold, renew, release, toReserving, toReserved, abortReserv, restoreHeld, invalidateHold, clearMarker, markOwnedIf *redis.Script
}

// New loads and registers the embedded scripts.
func New(rdb *redis.Client) *Gate {
	load := func(name string) *redis.Script {
		b, err := scriptFS.ReadFile("scripts/" + name + ".lua")
		if err != nil {
			panic(fmt.Sprintf("redisgate: missing script %s: %v", name, err))
		}
		return redis.NewScript(string(b))
	}
	return &Gate{rdb: rdb, hold: load("hold"), renew: load("renew"), release: load("release"),
		toReserving: load("to_reserving"), toReserved: load("to_reserved"), abortReserv: load("abort_reserving"), restoreHeld: load("restore_held"), invalidateHold: load("invalidate_hold"), clearMarker: load("clear_marker"), markOwnedIf: load("mark_owned_if")}
}

func genKey() string                { return "sf:gen" }
func layoutKey(s string) string     { return "layout:{" + s + "}" }
func ctrKey(s string) string        { return "ctr:{" + s + "}" }
func uholdKey(s, u string) string   { return "uhold:{" + s + "}:" + u }
func holdrecKey(s, h string) string { return "holdrec:{" + s + "}:" + h }
func seatKey(s, seat string) string { return "hold:{" + s + "}:" + seat }

// ErrBadIdentifier is returned for ids that would corrupt keys or the seat CSV.
var ErrBadIdentifier = errors.New("redisgate: unsafe identifier")

func checkID(kind, v string) error {
	if v == "" || strings.ContainsAny(v, "{},\\") {
		return fmt.Errorf("%w: %s %q", ErrBadIdentifier, kind, v)
	}
	return nil
}

func checkSeat(v string) error {
	if v == "" || strings.Contains(v, ",") {
		return fmt.Errorf("%w: seat %q", ErrBadIdentifier, v)
	}
	return nil
}

func checkHoldIDs(showID, userID, holdID string) error {
	for _, c := range [][2]string{{"showID", showID}, {"userID", userID}, {"holdID", holdID}} {
		if err := checkID(c[0], c[1]); err != nil {
			return err
		}
	}
	return nil
}

var badArgs = Result{Err: "BAD_ARGS"}

func run(ctx context.Context, sc *redis.Script, rdb *redis.Client, keys []string, args []any) (Result, error) {
	txt, err := sc.Run(ctx, rdb, keys, args...).Text()
	if err != nil {
		return Result{}, fmt.Errorf("redisgate: script: %w", err)
	}
	var r Result
	if err := json.Unmarshal([]byte(txt), &r); err != nil {
		return Result{}, fmt.Errorf("redisgate: decode result: %w", err)
	}
	return r, nil
}

// Hold atomically holds all requested seats or none.
func (g *Gate) Hold(ctx context.Context, p HoldParams) (Result, error) {
	if err := checkHoldIDs(p.ShowID, p.UserID, p.HoldID); err != nil {
		return Result{}, err
	}
	for _, s := range p.SeatIDs {
		if err := checkSeat(s); err != nil {
			return Result{}, err
		}
	}
	if p.TTL <= 0 {
		return badArgs, nil
	}
	keys := make([]string, 0, 5+len(p.SeatIDs))
	keys = append(keys, genKey(), layoutKey(p.ShowID), ctrKey(p.ShowID), uholdKey(p.ShowID, p.UserID), holdrecKey(p.ShowID, p.HoldID))
	args := make([]any, 0, 7+len(p.SeatIDs))
	args = append(args, p.Generation, p.UserID, p.HoldID, p.TTL.Milliseconds(), p.Now.UnixMilli(), p.MaxSeats, p.ShowVersion)
	for _, s := range p.SeatIDs {
		keys = append(keys, seatKey(p.ShowID, s))
		args = append(args, s)
	}
	return run(ctx, g.hold, g.rdb, keys, args)
}

// HoldInfo is a user's active hold as recorded in holdrec at creation/renewal.
type HoldInfo struct {
	HoldID      string
	SeatIDs     []string
	ShowVersion int64
	Generation  int64
	Counter     int64
	State       string
	ExpiresAt   time.Time
}

// ActiveHold is a READ-ONLY lookup of the user's active hold (uhold -> holdrec).
// It never writes. ok is false when the user has no hold or the record is
// missing, inconsistent (record names another user) or incomplete. Used to
// recover a hold whose creation response was lost.
func (g *Gate) ActiveHold(ctx context.Context, showID, userID string) (HoldInfo, bool, error) {
	if err := checkID("showID", showID); err != nil {
		return HoldInfo{}, false, err
	}
	if err := checkID("userID", userID); err != nil {
		return HoldInfo{}, false, err
	}
	holdID, err := g.rdb.Get(ctx, uholdKey(showID, userID)).Result()
	if err == redis.Nil {
		return HoldInfo{}, false, nil
	}
	if err != nil {
		return HoldInfo{}, false, fmt.Errorf("redisgate: read uhold: %w", err)
	}
	if checkID("holdID", holdID) != nil {
		return HoldInfo{}, false, nil
	}
	rec, err := g.rdb.HGetAll(ctx, holdrecKey(showID, holdID)).Result()
	if err != nil {
		return HoldInfo{}, false, fmt.Errorf("redisgate: read holdrec: %w", err)
	}
	if rec["userId"] != userID || rec["seats"] == "" || rec["counter"] == "" {
		return HoldInfo{}, false, nil
	}
	ver, e1 := strconv.ParseInt(rec["showVersion"], 10, 64)
	gen, e2 := strconv.ParseInt(rec["generation"], 10, 64)
	ctr, e3 := strconv.ParseInt(rec["counter"], 10, 64)
	exp, e4 := strconv.ParseInt(rec["expiresAt"], 10, 64)
	if e1 != nil || e2 != nil || e3 != nil || e4 != nil {
		return HoldInfo{}, false, nil
	}
	return HoldInfo{HoldID: holdID, SeatIDs: strings.Split(rec["seats"], ","), ShowVersion: ver, Generation: gen,
		Counter: ctr, State: rec["state"], ExpiresAt: time.UnixMilli(exp).UTC()}, true, nil
}

// holdScript runs one of the follow-up scripts. The seat list is read from the
// hold record only to declare the keys; the script re-checks it atomically.
// extra arguments go before the seat ids (ARGV[6..]).
func (g *Gate) holdScript(ctx context.Context, sc *redis.Script, showID, userID, holdID string, gen int64, ms int64, extra ...any) (Result, error) {
	if err := checkHoldIDs(showID, userID, holdID); err != nil {
		return Result{}, err
	}
	seatsCSV, err := g.rdb.HGet(ctx, holdrecKey(showID, holdID), "seats").Result()
	if err == redis.Nil {
		return Result{Err: "HOLD_NOT_FOUND"}, nil
	}
	if err != nil {
		return Result{}, fmt.Errorf("redisgate: read hold: %w", err)
	}
	seats := strings.Split(seatsCSV, ",")
	keys := make([]string, 0, 3+len(seats))
	keys = append(keys, genKey(), uholdKey(showID, userID), holdrecKey(showID, holdID))
	args := make([]any, 0, 5+len(extra)+len(seats))
	args = append(args, gen, userID, holdID, ms, time.Now().UnixMilli())
	args = append(args, extra...)
	for _, s := range seats {
		keys = append(keys, seatKey(showID, s))
		args = append(args, s)
	}
	r, err := run(ctx, sc, g.rdb, keys, args)
	r.HoldSeats = seats
	return r, err
}

// Renew extends a HELD hold once.
func (g *Gate) Renew(ctx context.Context, showID, userID, holdID string, gen int64, ttl time.Duration) (Result, error) {
	if ttl <= 0 {
		return badArgs, nil
	}
	return g.holdScript(ctx, g.renew, showID, userID, holdID, gen, ttl.Milliseconds())
}

// Release deletes the seat keys that still name this hold plus its records.
func (g *Gate) Release(ctx context.Context, showID, userID, holdID string, gen int64) (Result, error) {
	return g.holdScript(ctx, g.release, showID, userID, holdID, gen, 0)
}

// ToReserving moves HELD -> RESERVING and resets every key TTL to ttl. The hold's
// original expiry and a new attempt id are kept so RestoreHeld can undo it.
func (g *Gate) ToReserving(ctx context.Context, showID, userID, holdID string, gen int64, ttl time.Duration) (Result, error) {
	if ttl <= 0 {
		return badArgs, nil
	}
	attempt := uuid.NewString()
	r, err := g.holdScript(ctx, g.toReserving, showID, userID, holdID, gen, ttl.Milliseconds(), attempt)
	r.Attempt = attempt
	return r, err
}

// ToReserved moves RESERVING -> RESERVED, expiring every key at until.
func (g *Gate) ToReserved(ctx context.Context, showID, userID, holdID string, gen int64, until time.Time) (Result, error) {
	if !until.After(time.Now()) {
		return badArgs, nil
	}
	return g.holdScript(ctx, g.toReserved, showID, userID, holdID, gen, until.UnixMilli())
}

// AbortReserving cleans up a hold stuck in RESERVING (Postgres reserve failed).
func (g *Gate) AbortReserving(ctx context.Context, showID, userID, holdID string, gen int64) (Result, error) {
	return g.holdScript(ctx, g.abortReserv, showID, userID, holdID, gen, 0)
}

// RestoreHeld moves RESERVING -> HELD with the original expiry (never later),
// only for the attempt that did ToReserving. A hold whose original expiry has
// passed is removed instead (EXPIRED).
func (g *Gate) RestoreHeld(ctx context.Context, showID, userID, holdID string, gen int64, attempt string) (Result, error) {
	return g.holdScript(ctx, g.restoreHeld, showID, userID, holdID, gen, 0, attempt)
}

// LoadLayout replaces the show's seat-id set.
func (g *Gate) LoadLayout(ctx context.Context, showID string, seatIDs []string) error {
	if err := checkID("showID", showID); err != nil {
		return err
	}
	for _, s := range seatIDs {
		if err := checkSeat(s); err != nil {
			return err
		}
	}
	args := make([]any, len(seatIDs))
	for i, s := range seatIDs {
		args[i] = s
	}
	_, err := g.rdb.TxPipelined(ctx, func(p redis.Pipeliner) error {
		p.Del(ctx, layoutKey(showID))
		if len(args) > 0 {
			p.SAdd(ctx, layoutKey(showID), args...)
		}
		return nil
	})
	return err
}

// SeatStates reports FREE or HELD per seat with one MGET.
func (g *Gate) SeatStates(ctx context.Context, showID string, seatIDs []string) (map[string]string, error) {
	out := make(map[string]string, len(seatIDs))
	if len(seatIDs) == 0 {
		return out, nil
	}
	keys := make([]string, len(seatIDs))
	for i, s := range seatIDs {
		keys[i] = seatKey(showID, s)
	}
	vals, err := g.rdb.MGet(ctx, keys...).Result()
	if err != nil {
		return nil, fmt.Errorf("redisgate: mget: %w", err)
	}
	for i, v := range vals {
		if v == nil {
			out[seatIDs[i]] = "FREE"
		} else {
			out[seatIDs[i]] = "HELD"
		}
	}
	return out, nil
}

// SeatKeyState is one seat as the live seat map sees its Redis key.
type SeatKeyState struct {
	// State is "FREE" (no key), "HELD" (a hold's key) or "RESERVED" (an owner
	// marker: Postgres says a booking owns the seat).
	State string
	// TTL is the remaining life of a HELD key (zero when unknown or no expiry).
	TTL time.Duration
}

// SeatKeyStates reads the seat keys with chunked MGET plus a pipelined PTTL for
// held seats. It is read-only and only feeds the display snapshot: no hold or
// reserve decision depends on it.
func (g *Gate) SeatKeyStates(ctx context.Context, showID string, seatIDs []string) (map[string]SeatKeyState, error) {
	if err := checkID("showID", showID); err != nil {
		return nil, err
	}
	out := make(map[string]SeatKeyState, len(seatIDs))
	const chunk = 1000
	for from := 0; from < len(seatIDs); from += chunk {
		part := seatIDs[from:min(from+chunk, len(seatIDs))]
		keys := make([]string, len(part))
		for i, s := range part {
			keys[i] = seatKey(showID, s)
		}
		vals, err := g.rdb.MGet(ctx, keys...).Result()
		if err != nil {
			return nil, fmt.Errorf("redisgate: mget: %w", err)
		}
		var heldIdx []int
		for i, v := range vals {
			raw, _ := v.(string)
			switch {
			case v == nil:
				out[part[i]] = SeatKeyState{State: "FREE"}
			case isMarkerValue(raw):
				out[part[i]] = SeatKeyState{State: "RESERVED"}
			default:
				out[part[i]] = SeatKeyState{State: "HELD"}
				heldIdx = append(heldIdx, i)
			}
		}
		if len(heldIdx) == 0 {
			continue
		}
		cmds, _ := g.rdb.Pipelined(ctx, func(p redis.Pipeliner) error {
			for _, i := range heldIdx {
				p.PTTL(ctx, keys[i])
			}
			return nil
		})
		for n, i := range heldIdx {
			if n < len(cmds) {
				if d, err := cmds[n].(*redis.DurationCmd).Result(); err == nil && d > 0 {
					out[part[i]] = SeatKeyState{State: "HELD", TTL: d}
				}
			}
		}
	}
	return out, nil
}

func isMarkerValue(v string) bool {
	var m struct {
		H string `json:"h"`
	}
	return json.Unmarshal([]byte(v), &m) == nil && strings.HasPrefix(m.H, OwnerMarkPrefix)
}

// SetGeneration publishes the current generation (generation manager only).
func (g *Gate) SetGeneration(ctx context.Context, gen int64) error {
	return g.rdb.Set(ctx, genKey(), strconv.FormatInt(gen, 10), 0).Err()
}

// EnsureLayout loads the show's seat-id set only when layout:{S} is missing,
// without ever exposing a partial set: the members are built under a temporary
// key (same hash tag, so the same slot) and published with RENAMENX, which is
// atomic and a no-op when another loader (or LoadLayout) won the race.
func (g *Gate) EnsureLayout(ctx context.Context, showID string, seatIDs []string) error {
	if err := checkID("showID", showID); err != nil {
		return err
	}
	if len(seatIDs) == 0 {
		return nil
	}
	for _, s := range seatIDs {
		if err := checkSeat(s); err != nil {
			return err
		}
	}
	n, err := g.rdb.Exists(ctx, layoutKey(showID)).Result()
	if err != nil {
		return fmt.Errorf("redisgate: ensure layout: %w", err)
	}
	if n > 0 {
		return nil
	}
	tmp := layoutKey(showID) + ":tmp:" + strconv.FormatInt(time.Now().UnixNano(), 36) + strconv.Itoa(rand.Int())
	args := make([]any, len(seatIDs))
	for i, s := range seatIDs {
		args[i] = s
	}
	_, err = g.rdb.TxPipelined(ctx, func(p redis.Pipeliner) error {
		p.SAdd(ctx, tmp, args...)
		p.Expire(ctx, tmp, time.Minute) // never leak the temp key
		return nil
	})
	if err != nil {
		return fmt.Errorf("redisgate: ensure layout: %w", err)
	}
	defer g.rdb.Del(context.WithoutCancel(ctx), tmp)
	if err := g.rdb.RenameNX(ctx, tmp, layoutKey(showID)).Err(); err != nil {
		return fmt.Errorf("redisgate: ensure layout: %w", err)
	}
	return nil
}

// globEscape escapes MATCH metacharacters so a show id can never widen a SCAN
// pattern onto another show's keys.
func globEscape(s string) string {
	return strings.NewReplacer(`\`, `\\`, `*`, `\*`, `?`, `\?`, `[`, `\[`, `]`, `\]`).Replace(s)
}

// InvalidateHolds deletes the show's stale holds and is idempotent, so it can
// be re-run on redelivery to heal a crash or Redis outage after the Postgres
// commit. Without all, only holds whose holdrec showVersion is below
// currentVersion go (a hold made at the current version survives); with all
// (show CANCELLED) every hold goes. Each hold is removed by invalidate_hold.lua
// with all its keys declared and compare-by-holdId, so it never clobbers a
// newer owner of a seat. SCAN with COUNT, never KEYS. Never touches ctr:{S},
// layout:{S} or another show's keys. Seat keys whose holdrec already expired
// are left to their own TTL. It returns the number of holds removed.
func (g *Gate) InvalidateHolds(ctx context.Context, showID string, currentVersion int64, all bool) (int, error) {
	if err := checkID("showID", showID); err != nil {
		return 0, err
	}
	pat := "holdrec:{" + globEscape(showID) + "}:*"
	prefix := "holdrec:{" + showID + "}:"
	removed := 0
	var cursor uint64
	for {
		keys, next, err := g.rdb.Scan(ctx, cursor, pat, 500).Result()
		if err != nil {
			return removed, fmt.Errorf("redisgate: scan %s: %w", pat, err)
		}
		for _, rk := range keys {
			if !strings.HasPrefix(rk, prefix) {
				continue
			}
			holdID := strings.TrimPrefix(rk, prefix)
			vals, err := g.rdb.HMGet(ctx, rk, "userId", "seats").Result()
			if err != nil {
				return removed, fmt.Errorf("redisgate: read holdrec: %w", err)
			}
			user, _ := vals[0].(string)
			seats, _ := vals[1].(string)
			kk := []string{rk, uholdKey(showID, user)}
			if seats != "" {
				for _, st := range strings.Split(seats, ",") {
					kk = append(kk, seatKey(showID, st))
				}
			}
			flag := "0"
			if all {
				flag = "1"
			}
			n, err := g.invalidateHold.Run(ctx, g.rdb, kk, holdID, strconv.FormatInt(currentVersion, 10), flag).Int()
			if err != nil {
				return removed, fmt.Errorf("redisgate: invalidate hold: %w", err)
			}
			removed += n
		}
		if cursor = next; cursor == 0 {
			return removed, nil
		}
	}
}
