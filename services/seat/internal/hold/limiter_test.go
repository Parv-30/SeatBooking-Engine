package hold

import (
	"strconv"
	"testing"
	"time"
)

func TestLimiterRefillAndRetryAfter(t *testing.T) {
	now := time.Unix(1_700_000_000, 0)
	l := NewUserLimiter(5, 5, func() time.Time { return now })
	for i := 0; i < 5; i++ {
		if ok, _ := l.Allow("u"); !ok {
			t.Fatalf("burst request %d denied", i)
		}
	}
	ok, wait := l.Allow("u")
	if ok || wait <= 0 || wait > 250*time.Millisecond {
		t.Fatalf("ok=%v wait=%v", ok, wait)
	}
	now = now.Add(wait)
	if ok, _ := l.Allow("u"); !ok {
		t.Fatal("must be allowed after the advertised wait")
	}
	now = now.Add(time.Hour)
	for i := 0; i < 5; i++ { // refill is capped at the burst
		if ok, _ := l.Allow("u"); !ok {
			t.Fatalf("after idle: %d", i)
		}
	}
	if ok, _ := l.Allow("u"); ok {
		t.Fatal("burst must be capped")
	}
}

func TestLimiterIsBoundedAndEvictsIdle(t *testing.T) {
	now := time.Unix(1_700_000_000, 0)
	l := NewUserLimiter(5, 5, func() time.Time { return now })
	total := limiterShards*limiterMaxPerShard + 5000
	for i := 0; i < total; i++ {
		l.Allow("user-" + strconv.Itoa(i))
	}
	if n := l.size(); n > limiterShards*limiterMaxPerShard {
		t.Fatalf("map grew past its bound: %d", n)
	}
	// After the buckets refill and a sweep interval passes, idle entries go.
	now = now.Add(2 * limiterSweepEvery)
	for i := 0; i < 20000; i++ {
		l.Allow("probe-" + strconv.Itoa(i))
	}
	if n := l.size(); n > 20000+limiterShards { // old idle users evicted; only probes remain (each probe has 4/5 tokens)
		t.Fatalf("idle users were not evicted: %d", n)
	}
}
