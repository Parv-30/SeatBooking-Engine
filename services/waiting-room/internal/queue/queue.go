// Package queue is the Redis side of the waiting room. Every state change is
// one Lua script (scripts/*.lua) so it is atomic; the clock is always Redis
// TIME. All keys of one show share the hash tag {showId}:
//
//	wr:{S}:q          ZSET  member userId, score = join time in microseconds
//	wr:{S}:hb         ZSET  member userId, score = last heartbeat in ms
//	wr:{S}:lease:<u>  JSON  {jti,iat,exp}, TTL = admission lease
//	wr:{S}:revoked:<jti>    the key the Seat Service checks with one EXISTS
//	wr:{S}:leader     scheduler leader lock (value = owner id)
//	wr:{S}:cd:<u>     rejoin cooldown after abandonment
//	wr:{S}:rl:<u>     per-user join rate-limit window
//	wr:{S}:seq        last join score (keeps FIFO strictly increasing)
//	wr:active         SET of show ids with a queue (scheduler registry, global)
package queue

import (
	"context"
	"embed"
	"encoding/json"
	"errors"
	"fmt"
	"strconv"
	"time"

	"github.com/redis/go-redis/v9"
)

//go:embed scripts/*.lua
var scriptFS embed.FS

// ActiveKey is the global registry of shows that have (or recently had) a queue.
const ActiveKey = "wr:active"

// revokeGrace keeps a revocation marker slightly past the lease expiry.
const revokeGrace = time.Minute

var (
	ErrRateLimited = errors.New("queue: join rate limit exceeded")
	ErrQueueFull   = errors.New("queue: queue is full")
	// ErrUnavailable wraps every Redis failure; callers fail closed (503).
	ErrUnavailable = errors.New("queue: redis unavailable")
)

// CooldownError is returned when a user abandoned the queue recently.
type CooldownError struct{ RetryAfter time.Duration }

func (e *CooldownError) Error() string { return "queue: rejoin cooldown active" }

// Config tunes the queue. Zero values are not defaulted: use config.Load.
type Config struct {
	HeartbeatTTL   time.Duration
	RejoinCooldown time.Duration
	QueueMaxAge    time.Duration
	AdmissionTTL   time.Duration
	JoinRatePerSec int
	QueueMaxLen    int
	OpTimeout      time.Duration // deadline for every Redis call
}

// Lease is an admission lease as stored in Redis (times in Unix seconds).
type Lease struct {
	JTI string `json:"jti"`
	Iat int64  `json:"iat"`
	Exp int64  `json:"exp"`
}

// State of a user in a show's queue.
type State int

const (
	StateNone State = iota
	StateQueued
	StateAdmitted
)

// Status is a user's place in a show's queue.
type Status struct {
	State    State
	Position int64 // 1-based, StateQueued only
	Size     int64
	Added    bool // Join only: false when the entry already existed
	Lease    Lease
}

// Admission is one user admitted by a scheduler tick.
type Admission struct {
	UserID string
	Lease  Lease
}

// AdmitResult is the outcome of one scheduler tick for one show.
type AdmitResult struct {
	Leader   bool
	Admitted []Admission
	Reaped   int
	Size     int64 // queue length after the tick
}

// Queue implements the waiting-room state in Redis.
type Queue struct {
	rdb                                                     redis.Cmdable
	cfg                                                     Config
	join, status, leave, revoke, admit, release, deactivate *redis.Script
}

// New builds a Queue over a Redis client.
func New(rdb redis.Cmdable, cfg Config) *Queue {
	load := func(n string) *redis.Script {
		b, err := scriptFS.ReadFile("scripts/" + n + ".lua")
		if err != nil {
			panic(err) // embedded at build time
		}
		return redis.NewScript(string(b))
	}
	return &Queue{rdb: rdb, cfg: cfg,
		join: load("join"), status: load("status"), leave: load("leave"), revoke: load("revoke"),
		admit: load("admit"), release: load("release_leader"), deactivate: load("deactivate")}
}

func prefix(show string) string { return "wr:{" + show + "}:" }

// RevokedKey is the key the Seat Service reads (hold.RedisRevocations).
func RevokedKey(show, jti string) string { return prefix(show) + "revoked:" + jti }

func (q *Queue) run(ctx context.Context, s *redis.Script, keys []string, args ...any) ([]any, error) {
	ctx, cancel := context.WithTimeout(ctx, q.cfg.OpTimeout)
	defer cancel()
	v, err := s.Run(ctx, q.rdb, keys, args...).Slice()
	if err != nil {
		return nil, fmt.Errorf("%w: %v", ErrUnavailable, err)
	}
	return v, nil
}

func asInt(v any) int64 {
	switch x := v.(type) {
	case int64:
		return x
	case string:
		n, _ := strconv.ParseInt(x, 10, 64)
		return n
	}
	return 0
}

func asStr(v any) string {
	if s, ok := v.(string); ok {
		return s
	}
	return ""
}

func decodeLease(v any) (Lease, error) {
	var l Lease
	if err := json.Unmarshal([]byte(asStr(v)), &l); err != nil || l.JTI == "" {
		return Lease{}, fmt.Errorf("queue: corrupt lease: %v", err)
	}
	return l, nil
}

// Join adds user to the show's queue (idempotent: ZADD NX). A user who
// already holds a lease gets StateAdmitted back.
func (q *Queue) Join(ctx context.Context, show, user string) (Status, error) {
	p := prefix(show)
	v, err := q.run(ctx, q.join,
		[]string{p + "q", p + "hb", p + "lease:" + user, p + "cd:" + user, p + "rl:" + user, p + "seq"},
		user, q.cfg.JoinRatePerSec, q.cfg.QueueMaxLen)
	if err != nil {
		return Status{}, err
	}
	switch asStr(v[0]) {
	case "RATE":
		return Status{}, ErrRateLimited
	case "FULL":
		return Status{}, ErrQueueFull
	case "COOLDOWN":
		return Status{}, &CooldownError{RetryAfter: time.Duration(asInt(v[1])) * time.Millisecond}
	case "ADMITTED":
		l, err := decodeLease(v[1])
		return Status{State: StateAdmitted, Lease: l}, err
	case "OK":
		st := Status{State: StateQueued, Position: asInt(v[1]), Size: asInt(v[2]), Added: asInt(v[3]) == 1}
		// Register the show for the scheduler AFTER the entry exists. If this
		// fails the join fails closed; retrying it is idempotent.
		rctx, cancel := context.WithTimeout(ctx, q.cfg.OpTimeout)
		defer cancel()
		if err := q.rdb.SAdd(rctx, ActiveKey, show).Err(); err != nil {
			return Status{}, fmt.Errorf("%w: %v", ErrUnavailable, err)
		}
		return st, nil
	}
	return Status{}, fmt.Errorf("queue: unexpected join reply %v", v)
}

// Status reports the caller's position or lease and records a heartbeat.
func (q *Queue) Status(ctx context.Context, show, user string) (Status, error) {
	p := prefix(show)
	v, err := q.run(ctx, q.status, []string{p + "q", p + "hb", p + "lease:" + user}, user)
	if err != nil {
		return Status{}, err
	}
	switch asStr(v[0]) {
	case "ADMITTED":
		l, err := decodeLease(v[1])
		return Status{State: StateAdmitted, Lease: l}, err
	case "QUEUED":
		return Status{State: StateQueued, Position: asInt(v[1]), Size: asInt(v[2])}, nil
	}
	return Status{State: StateNone}, nil
}

// Leave removes the caller's entry (cooldown applies) or, if already
// admitted, revokes the caller's lease. It reports whether anything existed.
func (q *Queue) Leave(ctx context.Context, show, user string) (bool, error) {
	p := prefix(show)
	v, err := q.run(ctx, q.leave, []string{p + "q", p + "hb", p + "lease:" + user, p + "cd:" + user},
		user, q.cfg.RejoinCooldown.Milliseconds(), p+"revoked:", revokeGrace.Milliseconds())
	if err != nil {
		return false, err
	}
	return asStr(v[0]) != "NONE", nil
}

// Revoke is the service-side revocation of a user's live lease. It reports
// whether a live lease existed.
func (q *Queue) Revoke(ctx context.Context, show, user string) (bool, error) {
	p := prefix(show)
	v, err := q.run(ctx, q.revoke, []string{p + "lease:" + user}, p+"revoked:", revokeGrace.Milliseconds())
	if err != nil {
		return false, err
	}
	return asInt(v[0]) == 1, nil
}

// IsRevoked is the check Seat performs (exposed for tests and tooling).
func (q *Queue) IsRevoked(ctx context.Context, show, jti string) (bool, error) {
	ctx, cancel := context.WithTimeout(ctx, q.cfg.OpTimeout)
	defer cancel()
	n, err := q.rdb.Exists(ctx, RevokedKey(show, jti)).Result()
	if err != nil {
		return false, fmt.Errorf("%w: %v", ErrUnavailable, err)
	}
	return n > 0, nil
}

// ActiveShows lists the shows the scheduler should look at.
func (q *Queue) ActiveShows(ctx context.Context) ([]string, error) {
	ctx, cancel := context.WithTimeout(ctx, q.cfg.OpTimeout)
	defer cancel()
	s, err := q.rdb.SMembers(ctx, ActiveKey).Result()
	if err != nil {
		return nil, fmt.Errorf("%w: %v", ErrUnavailable, err)
	}
	return s, nil
}

// Admit runs one fenced scheduler tick. jtis must hold at least batch ids.
func (q *Queue) Admit(ctx context.Context, show, owner string, batch int, leaderTTL time.Duration, jtis []string) (AdmitResult, error) {
	if batch < 0 || len(jtis) < batch {
		return AdmitResult{}, errors.New("queue: need one jti per admission slot")
	}
	p := prefix(show)
	args := []any{owner, leaderTTL.Milliseconds(), p, batch, q.cfg.HeartbeatTTL.Milliseconds(),
		q.cfg.QueueMaxAge.Microseconds(), q.cfg.RejoinCooldown.Milliseconds(),
		q.cfg.AdmissionTTL.Milliseconds(), int64(q.cfg.AdmissionTTL / time.Second)}
	for _, j := range jtis[:batch] {
		args = append(args, j)
	}
	v, err := q.run(ctx, q.admit, []string{p + "leader", p + "q", p + "hb"}, args...)
	if err != nil {
		return AdmitResult{}, err
	}
	if asStr(v[0]) != "OK" {
		return AdmitResult{}, nil
	}
	r := AdmitResult{Leader: true, Reaped: int(asInt(v[1])), Size: asInt(v[2])}
	for i := 3; i+3 < len(v); i += 4 {
		r.Admitted = append(r.Admitted, Admission{UserID: asStr(v[i]),
			Lease: Lease{JTI: asStr(v[i+1]), Iat: asInt(v[i+2]), Exp: asInt(v[i+3])}})
	}
	return r, nil
}

// ReleaseLeader gives up the show's leader lock if owner still holds it.
func (q *Queue) ReleaseLeader(ctx context.Context, show, owner string) error {
	_, err := q.runInt(ctx, q.release, []string{prefix(show) + "leader"}, owner)
	return err
}

// Deactivate unregisters the show if its queue is empty (atomic).
func (q *Queue) Deactivate(ctx context.Context, show string) error {
	_, err := q.runInt(ctx, q.deactivate, []string{ActiveKey, prefix(show) + "q"}, show)
	return err
}

func (q *Queue) runInt(ctx context.Context, s *redis.Script, keys []string, args ...any) (int64, error) {
	ctx, cancel := context.WithTimeout(ctx, q.cfg.OpTimeout)
	defer cancel()
	n, err := s.Run(ctx, q.rdb, keys, args...).Int64()
	if err != nil {
		return 0, fmt.Errorf("%w: %v", ErrUnavailable, err)
	}
	return n, nil
}
