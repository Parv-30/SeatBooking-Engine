package hold

import (
	"context"
	"crypto/sha256"
	_ "embed"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"time"

	"github.com/google/uuid"
	"github.com/redis/go-redis/v9"

	"seatflow/libs/platform/admission"
)

//go:embed scripts/idem_finish.lua
var idemFinishSrc string

//go:embed scripts/idem_abort.lua
var idemAbortSrc string

var (
	idemFinish = redis.NewScript(idemFinishSrc)
	idemAbort  = redis.NewScript(idemAbortSrc)
)

// idemInProgressTTL bounds a placeholder left behind by a crashed request.
const idemInProgressTTL = 30 * time.Second

// IdemKey identifies one idempotent request: show, user and client key.
type IdemKey struct{ ShowID, UserID, Key string }

// IdemOutcome is the result of IdemStore.Begin.
type IdemOutcome int

const (
	// IdemStarted: the caller owns a placeholder and must Finish or Abort it.
	IdemStarted IdemOutcome = iota
	// IdemReplay: a finished answer exists for the same body.
	IdemReplay
	// IdemReused: the key was used with a different body.
	IdemReused
	// IdemInProgress: another request with the same key and body is running.
	IdemInProgress
)

// IdemBegin is what Begin returns.
type IdemBegin struct {
	Outcome IdemOutcome
	Nonce   string // IdemStarted only
	Status  int    // IdemReplay only
	Body    []byte // IdemReplay only
}

// IdemStore stores request answers so retries do not create second holds.
type IdemStore interface {
	Begin(ctx context.Context, k IdemKey, bodyHash string) (IdemBegin, error)
	Finish(ctx context.Context, k IdemKey, nonce string, status int, body []byte, ttl time.Duration) error
	Abort(ctx context.Context, k IdemKey, nonce string) error
}

type idemRec struct {
	H string          `json:"h"`
	N string          `json:"n,omitempty"`
	S int             `json:"s"`
	R json.RawMessage `json:"r,omitempty"`
}

// RedisIdem is the Redis-backed IdemStore. Record: key
// idem:{<show>}:<hash(user)>:<key> = {bodyHash, status, response}; a placeholder
// (status 0, with a nonce) is written with SET NX before the hold is made and
// replaced by the final record, so two concurrent identical requests cannot both
// create holds. Only successful (201) answers are kept: a failed attempt aborts
// its placeholder so a retry is evaluated afresh.
type RedisIdem struct{ rdb *redis.Client }

// NewRedisIdem returns the Redis-backed store.
func NewRedisIdem(rdb *redis.Client) *RedisIdem { return &RedisIdem{rdb: rdb} }

// IdemRedisKey is the Redis key of an idempotency record. The user is hashed
// (fixed width) so no user/key pair can collide through ':' ambiguity; the
// show stays in the {hash tag}.
func IdemRedisKey(k IdemKey) string {
	h := sha256.Sum256([]byte(k.UserID))
	return "idem:{" + k.ShowID + "}:" + hex.EncodeToString(h[:16]) + ":" + k.Key
}

func idemKey(k IdemKey) string { return IdemRedisKey(k) }

// Begin implements IdemStore.
func (r *RedisIdem) Begin(ctx context.Context, k IdemKey, bodyHash string) (IdemBegin, error) {
	key := idemKey(k)
	nonce := uuid.NewString()
	ph, _ := json.Marshal(idemRec{H: bodyHash, N: nonce})
	for attempt := 0; attempt < 3; attempt++ {
		ok, err := r.rdb.SetNX(ctx, key, ph, idemInProgressTTL).Result()
		if err != nil {
			return IdemBegin{}, fmt.Errorf("idem: setnx: %w", err)
		}
		if ok {
			return IdemBegin{Outcome: IdemStarted, Nonce: nonce}, nil
		}
		raw, err := r.rdb.Get(ctx, key).Bytes()
		if err == redis.Nil {
			continue // expired between SETNX and GET
		}
		if err != nil {
			return IdemBegin{}, fmt.Errorf("idem: get: %w", err)
		}
		var rec idemRec
		if err := json.Unmarshal(raw, &rec); err != nil {
			return IdemBegin{}, fmt.Errorf("idem: corrupt record: %w", err)
		}
		if rec.H != bodyHash {
			return IdemBegin{Outcome: IdemReused}, nil
		}
		if rec.S == 0 {
			return IdemBegin{Outcome: IdemInProgress}, nil
		}
		return IdemBegin{Outcome: IdemReplay, Status: rec.S, Body: rec.R}, nil
	}
	return IdemBegin{Outcome: IdemInProgress}, nil
}

// Finish implements IdemStore: replaces our placeholder with the answer. The
// script keeps the placeholder's body hash and only acts while the nonce is ours.
func (r *RedisIdem) Finish(ctx context.Context, k IdemKey, nonce string, status int, body []byte, ttl time.Duration) error {
	if !json.Valid(body) {
		return fmt.Errorf("idem: finish: response is not valid JSON")
	}
	err := idemFinish.Run(ctx, r.rdb, []string{idemKey(k)}, nonce, status, string(body), ttl.Milliseconds()).Err()
	if err != nil && err != redis.Nil {
		return fmt.Errorf("idem: finish: %w", err)
	}
	return nil
}

// Abort implements IdemStore: deletes our placeholder, if it is still ours.
func (r *RedisIdem) Abort(ctx context.Context, k IdemKey, nonce string) error {
	if err := idemAbort.Run(ctx, r.rdb, []string{idemKey(k)}, nonce).Err(); err != nil && err != redis.Nil {
		return fmt.Errorf("idem: abort: %w", err)
	}
	return nil
}

// RedisRevocations reads admission revocations written by the Waiting Room.
type RedisRevocations struct{ rdb *redis.Client }

// NewRedisRevocations returns the Redis-backed revocation check.
func NewRedisRevocations(rdb *redis.Client) *RedisRevocations { return &RedisRevocations{rdb: rdb} }

// Revoked is one EXISTS on wr:{<showId>}:revoked:<jti>; absent means not revoked.
func (r *RedisRevocations) Revoked(ctx context.Context, showID, jti string) (bool, error) {
	n, err := r.rdb.Exists(ctx, admission.RevokedKey(showID, jti)).Result()
	if err != nil {
		return false, fmt.Errorf("revocation check: %w", err)
	}
	return n > 0, nil
}
