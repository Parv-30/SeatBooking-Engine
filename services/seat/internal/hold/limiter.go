package hold

import (
	"hash/fnv"
	"math"
	"sync"
	"time"
)

const (
	limiterShards      = 64
	limiterMaxPerShard = 4096 // bounds memory: 64 * 4096 tracked users
	limiterSweepEvery  = time.Minute
)

type bucket struct {
	tokens float64
	last   time.Time
}

type limShard struct {
	mu        sync.Mutex
	m         map[string]*bucket
	lastSweep time.Time
}

// UserLimiter is an in-memory, per-process token bucket per user (no Redis on
// the hot path). The map is sharded and bounded: idle buckets (fully refilled)
// are evicted periodically and whenever a shard is full.
type UserLimiter struct {
	rate   float64 // tokens per second
	burst  float64
	now    func() time.Time
	shards [limiterShards]limShard
}

// NewUserLimiter returns a limiter allowing rate requests/s with the given burst.
func NewUserLimiter(rate float64, burst int, now func() time.Time) *UserLimiter {
	if now == nil {
		now = time.Now
	}
	l := &UserLimiter{rate: rate, burst: float64(burst), now: now}
	for i := range l.shards {
		l.shards[i].m = make(map[string]*bucket)
	}
	return l
}

// Allow takes one token for user. When denied, retryAfter is the wait until a
// token is available.
func (l *UserLimiter) Allow(user string) (ok bool, retryAfter time.Duration) {
	h := fnv.New32a()
	_, _ = h.Write([]byte(user))
	sh := &l.shards[h.Sum32()%limiterShards]
	now := l.now()

	sh.mu.Lock()
	defer sh.mu.Unlock()
	if now.Sub(sh.lastSweep) > limiterSweepEvery {
		l.sweep(sh, now)
		sh.lastSweep = now
	}
	b := sh.m[user]
	if b == nil {
		if len(sh.m) >= limiterMaxPerShard {
			l.sweep(sh, now)
			for k := range sh.m { // still full: drop an arbitrary entry
				if len(sh.m) < limiterMaxPerShard {
					break
				}
				delete(sh.m, k)
			}
		}
		b = &bucket{tokens: l.burst, last: now}
		sh.m[user] = b
	} else {
		b.tokens = math.Min(l.burst, b.tokens+now.Sub(b.last).Seconds()*l.rate)
		b.last = now
	}
	if b.tokens >= 1 {
		b.tokens--
		return true, 0
	}
	wait := time.Duration((1 - b.tokens) / l.rate * float64(time.Second))
	return false, wait
}

// sweep removes buckets that would be full again, i.e. idle users.
func (l *UserLimiter) sweep(sh *limShard, now time.Time) {
	for k, b := range sh.m {
		if b.tokens+now.Sub(b.last).Seconds()*l.rate >= l.burst {
			delete(sh.m, k)
		}
	}
}

// size is the number of tracked users (tests).
func (l *UserLimiter) size() int {
	n := 0
	for i := range l.shards {
		l.shards[i].mu.Lock()
		n += len(l.shards[i].m)
		l.shards[i].mu.Unlock()
	}
	return n
}
