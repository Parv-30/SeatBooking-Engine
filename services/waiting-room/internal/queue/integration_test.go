//go:build integration

package queue_test

import (
	"context"
	"fmt"
	"sync"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/redis/go-redis/v9"

	"seatflow/libs/platform/admission"
	"seatflow/services/waiting-room/internal/queue"
	"seatflow/services/waiting-room/internal/redistest"
)

func baseCfg() queue.Config {
	return queue.Config{HeartbeatTTL: 15 * time.Second, RejoinCooldown: 10 * time.Second, QueueMaxAge: 2 * time.Hour,
		AdmissionTTL: 10 * time.Minute, JoinRatePerSec: 2, QueueMaxLen: 100000, OpTimeout: 5 * time.Second}
}

func setup(t *testing.T, mut func(*queue.Config)) (*queue.Queue, *redis.Client, string) {
	t.Helper()
	rdb := redistest.Client(t)
	show := redistest.ShowID(t, rdb)
	cfg := baseCfg()
	if mut != nil {
		mut(&cfg)
	}
	return queue.New(rdb, cfg), rdb, show
}

func jtis(n int) []string {
	out := make([]string, n)
	for i := range out {
		out[i] = uuid.NewString()
	}
	return out
}

func admit(t *testing.T, q *queue.Queue, show, owner string, n int) queue.AdmitResult {
	t.Helper()
	r, err := q.Admit(context.Background(), show, owner, n, 5*time.Second, jtis(n))
	if err != nil {
		t.Fatal(err)
	}
	return r
}

func TestJoinTwiceOneEntrySamePosition(t *testing.T) {
	q, rdb, show := setup(t, nil)
	ctx := context.Background()
	for _, u := range []string{"a", "b"} {
		if _, err := q.Join(ctx, show, u); err != nil {
			t.Fatal(err)
		}
	}
	s1, err := q.Join(ctx, show, "c")
	if err != nil || !s1.Added || s1.Position != 3 {
		t.Fatalf("%+v %v", s1, err)
	}
	s2, err := q.Join(ctx, show, "c")
	if err != nil || s2.Added || s2.Position != 3 || s2.Size != 3 {
		t.Fatalf("second join %+v %v", s2, err)
	}
	if n := rdb.ZCard(ctx, "wr:{"+show+"}:q").Val(); n != 3 {
		t.Fatalf("zcard %d", n)
	}
	if rdb.SIsMember(ctx, queue.ActiveKey, show).Val() != true {
		t.Fatal("show not registered for the scheduler")
	}
}

func TestFIFOByServerTime(t *testing.T) {
	q, rdb, show := setup(t, nil)
	ctx := context.Background()
	for i := 0; i < 50; i++ {
		st, err := q.Join(ctx, show, fmt.Sprintf("u%02d", i))
		if err != nil || st.Position != int64(i+1) {
			t.Fatalf("u%02d: %+v %v", i, st, err)
		}
	}
	// scores strictly increase in join order
	zs := rdb.ZRangeWithScores(ctx, "wr:{"+show+"}:q", 0, -1).Val()
	for i, z := range zs {
		if z.Member != fmt.Sprintf("u%02d", i) || (i > 0 && z.Score <= zs[i-1].Score) {
			t.Fatalf("order broken at %d: %v", i, z)
		}
	}
	// score is Redis server time in microseconds, not something a client supplies
	if d := time.Since(time.UnixMicro(int64(zs[0].Score))); d < 0 || d > time.Minute {
		t.Fatalf("score %v not a recent server time (age %v)", zs[0].Score, d)
	}
}

func TestConcurrentJoinsDistinctPositions(t *testing.T) {
	q, _, show := setup(t, nil)
	const n = 1000
	pos := make([]int64, n)
	var wg sync.WaitGroup
	errs := make(chan error, n)
	for i := 0; i < n; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			st, err := q.Join(context.Background(), show, fmt.Sprintf("user-%d", i))
			if err != nil {
				errs <- err
				return
			}
			pos[i] = st.Position
		}()
	}
	wg.Wait()
	close(errs)
	for err := range errs {
		t.Fatal(err)
	}
	seen := map[int64]bool{}
	for _, p := range pos {
		if p < 1 || p > n || seen[p] {
			t.Fatalf("bad or duplicate position %d", p)
		}
		seen[p] = true
	}
	// final positions (not the racy join-time ones) are a permutation too
	final := map[int64]bool{}
	for i := 0; i < n; i++ {
		st, err := q.Status(context.Background(), show, fmt.Sprintf("user-%d", i))
		if err != nil || st.State != queue.StateQueued {
			t.Fatalf("%v %+v", err, st)
		}
		final[st.Position] = true
	}
	if len(final) != n {
		t.Fatalf("%d distinct positions, want %d", len(final), n)
	}
}

func TestJoinRateLimit(t *testing.T) {
	q, _, show := setup(t, nil)
	ctx := context.Background()
	for i := 0; i < 2; i++ {
		if _, err := q.Join(ctx, show, "spammer"); err != nil {
			t.Fatal(err)
		}
	}
	if _, err := q.Join(ctx, show, "spammer"); err != queue.ErrRateLimited {
		t.Fatalf("want rate limited, got %v", err)
	}
	if _, err := q.Join(ctx, show, "someone-else"); err != nil {
		t.Fatalf("limit must be per user: %v", err)
	}
	time.Sleep(1100 * time.Millisecond)
	if _, err := q.Join(ctx, show, "spammer"); err != nil {
		t.Fatalf("window did not reset: %v", err)
	}
}

func TestAdmitRespectsBatchAndFIFOAndWritesLease(t *testing.T) {
	q, rdb, show := setup(t, nil)
	ctx := context.Background()
	for i := 0; i < 10; i++ {
		if _, err := q.Join(ctx, show, fmt.Sprintf("u%d", i)); err != nil {
			t.Fatal(err)
		}
	}
	r := admit(t, q, show, "owner-1", 4)
	if !r.Leader || len(r.Admitted) != 4 || r.Size != 6 {
		t.Fatalf("%+v", r)
	}
	for i, a := range r.Admitted {
		if a.UserID != fmt.Sprintf("u%d", i) || a.Lease.JTI == "" || a.Lease.Exp-a.Lease.Iat != 600 {
			t.Fatalf("admission %d: %+v", i, a)
		}
		st, err := q.Status(ctx, show, a.UserID)
		if err != nil || st.State != queue.StateAdmitted || st.Lease.JTI != a.Lease.JTI {
			t.Fatalf("status %+v %v", st, err)
		}
		if ttl := rdb.PTTL(ctx, "wr:{"+show+"}:lease:"+a.UserID).Val(); ttl <= 0 || ttl > 10*time.Minute {
			t.Fatalf("lease ttl %v", ttl)
		}
	}
	st, _ := q.Status(ctx, show, "u4")
	if st.Position != 1 {
		t.Fatalf("u4 position %d", st.Position)
	}
	// Joining while holding a lease reports the lease and never re-queues.
	js, err := q.Join(ctx, show, "u0")
	if err != nil || js.State != queue.StateAdmitted {
		t.Fatalf("%+v %v", js, err)
	}
	if rdb.ZScore(ctx, "wr:{"+show+"}:q", "u0").Err() != redis.Nil {
		t.Fatal("admitted user back in the queue")
	}
}

func TestStaleHeartbeatDroppedBeforeAdmission(t *testing.T) {
	q, rdb, show := setup(t, func(c *queue.Config) {
		c.HeartbeatTTL = 500 * time.Millisecond
		c.RejoinCooldown = 700 * time.Millisecond
	})
	ctx := context.Background()
	for _, u := range []string{"stale", "fresh"} {
		if _, err := q.Join(ctx, show, u); err != nil {
			t.Fatal(err)
		}
	}
	time.Sleep(650 * time.Millisecond)
	if st, err := q.Status(ctx, show, "fresh"); err != nil || st.State != queue.StateQueued { // heartbeat
		t.Fatalf("%+v %v", st, err)
	}
	r := admit(t, q, show, "o", 5)
	if len(r.Admitted) != 1 || r.Admitted[0].UserID != "fresh" || r.Reaped != 1 {
		t.Fatalf("%+v", r)
	}
	if st, _ := q.Status(ctx, show, "stale"); st.State != queue.StateNone {
		t.Fatalf("stale user still queued: %+v", st)
	}
	if rdb.ZScore(ctx, "wr:{"+show+"}:hb", "stale").Err() != redis.Nil {
		t.Fatal("heartbeat row not removed")
	}
	// abandonment cooldown
	if _, err := q.Join(ctx, show, "stale"); err == nil {
		t.Fatal("rejoin inside cooldown must fail")
	} else if ce, ok := err.(*queue.CooldownError); !ok || ce.RetryAfter <= 0 || ce.RetryAfter > 700*time.Millisecond {
		t.Fatalf("%v", err)
	}
	time.Sleep(800 * time.Millisecond)
	if _, err := q.Join(ctx, show, "stale"); err != nil {
		t.Fatalf("rejoin after cooldown: %v", err)
	}
}

func TestStaleEntryReapedEvenWhenAdmitBatchIsZero(t *testing.T) {
	q, _, show := setup(t, func(c *queue.Config) { c.HeartbeatTTL = 300 * time.Millisecond })
	ctx := context.Background()
	for i := 0; i < 5; i++ {
		if _, err := q.Join(ctx, show, fmt.Sprintf("u%d", i)); err != nil {
			t.Fatal(err)
		}
	}
	time.Sleep(450 * time.Millisecond)
	r := admit(t, q, show, "o", 0)
	if r.Reaped != 5 || r.Size != 0 {
		t.Fatalf("%+v", r)
	}
}

func TestQueueMaxAge(t *testing.T) {
	q, _, show := setup(t, func(c *queue.Config) { c.QueueMaxAge = 400 * time.Millisecond })
	ctx := context.Background()
	if _, err := q.Join(ctx, show, "old"); err != nil {
		t.Fatal(err)
	}
	time.Sleep(550 * time.Millisecond)
	if _, err := q.Join(ctx, show, "young"); err != nil {
		t.Fatal(err)
	}
	if _, err := q.Status(ctx, show, "old"); err != nil { // keeps heartbeating
		t.Fatal(err)
	}
	r := admit(t, q, show, "o", 5)
	if len(r.Admitted) != 1 || r.Admitted[0].UserID != "young" || r.Reaped != 1 {
		t.Fatalf("%+v", r)
	}
}

func TestLeaderFencing(t *testing.T) {
	q, rdb, show := setup(t, nil)
	ctx := context.Background()
	for i := 0; i < 20; i++ {
		_, _ = q.Join(ctx, show, fmt.Sprintf("u%d", i))
	}
	a := admit(t, q, show, "A", 2)
	b := admit(t, q, show, "B", 2)
	if !a.Leader || b.Leader || len(b.Admitted) != 0 {
		t.Fatalf("A %+v B %+v", a, b)
	}
	if got := rdb.Get(ctx, "wr:{"+show+"}:leader").Val(); got != "A" {
		t.Fatalf("leader %q", got)
	}
	// renewal extends only the owner's lease
	if c := admit(t, q, show, "A", 1); !c.Leader {
		t.Fatal("A lost renewal")
	}
	// graceful release lets B take over immediately; A is then fenced out
	if err := q.ReleaseLeader(ctx, show, "B"); err != nil { // wrong owner: no effect
		t.Fatal(err)
	}
	if admit(t, q, show, "B", 1).Leader {
		t.Fatal("B released a lock it does not own")
	}
	if err := q.ReleaseLeader(ctx, show, "A"); err != nil {
		t.Fatal(err)
	}
	if !admit(t, q, show, "B", 1).Leader {
		t.Fatal("B could not take over after release")
	}
	if admit(t, q, show, "A", 1).Leader {
		t.Fatal("deposed leader admitted")
	}
}

func TestLeaderExpiresWithoutRenewal(t *testing.T) {
	q, _, show := setup(t, nil)
	ctx := context.Background()
	_, _ = q.Join(ctx, show, "u")
	if r, err := q.Admit(ctx, show, "A", 0, 300*time.Millisecond, nil); err != nil || !r.Leader {
		t.Fatalf("%+v %v", r, err)
	}
	time.Sleep(450 * time.Millisecond)
	if r := admit(t, q, show, "B", 1); !r.Leader || len(r.Admitted) != 1 {
		t.Fatalf("%+v", r)
	}
}

func TestTwoSchedulersConcurrentNobodyAdmittedTwice(t *testing.T) {
	q, rdb, show := setup(t, nil)
	ctx := context.Background()
	const n = 400
	for i := 0; i < n; i++ {
		if _, err := q.Join(ctx, show, fmt.Sprintf("u%d", i)); err != nil {
			t.Fatal(err)
		}
	}
	var mu sync.Mutex
	seen := map[string]string{}
	perOwner := map[string]int{}
	var wg sync.WaitGroup
	for _, owner := range []string{"A", "B", "C"} {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for i := 0; i < 40; i++ {
				r, err := q.Admit(ctx, show, owner, 5, 5*time.Second, jtis(5))
				if err != nil {
					t.Error(err)
					return
				}
				mu.Lock()
				for _, a := range r.Admitted {
					if prev, dup := seen[a.UserID]; dup {
						t.Errorf("%s admitted twice (%s and %s)", a.UserID, prev, owner)
					}
					seen[a.UserID] = owner
					perOwner[owner]++
				}
				mu.Unlock()
			}
		}()
	}
	wg.Wait()
	owners := 0
	for _, c := range perOwner {
		if c > 0 {
			owners++
		}
	}
	if owners != 1 {
		t.Fatalf("admissions by owner: %v (only the leader may admit)", perOwner)
	}
	var leases int
	for i := 0; i < n; i++ {
		if rdb.Exists(ctx, fmt.Sprintf("wr:{%s}:lease:u%d", show, i)).Val() == 1 {
			leases++
		}
	}
	if leases != len(seen) || leases != 200 {
		t.Fatalf("leases %d, admitted %d, want 200 (one leader x 40 ticks x 5)", leases, len(seen))
	}
	if rdb.ZCard(ctx, "wr:{"+show+"}:q").Val() != int64(n-leases) {
		t.Fatal("users lost or duplicated between queue and leases")
	}
}

func TestLeaveRemovesEntryAndRevokesLease(t *testing.T) {
	q, rdb, show := setup(t, nil)
	ctx := context.Background()
	_, _ = q.Join(ctx, show, "a")
	_, _ = q.Join(ctx, show, "b")
	if ok, err := q.Leave(ctx, show, "a"); err != nil || !ok {
		t.Fatalf("%v %v", ok, err)
	}
	if st, _ := q.Status(ctx, show, "a"); st.State != queue.StateNone {
		t.Fatalf("%+v", st)
	}
	if st, _ := q.Status(ctx, show, "b"); st.Position != 1 {
		t.Fatalf("b position %d", st.Position)
	}
	if rdb.ZScore(ctx, "wr:{"+show+"}:hb", "a").Err() != redis.Nil {
		t.Fatal("hb remains")
	}
	if ok, _ := q.Leave(ctx, show, "a"); ok {
		t.Fatal("second leave must report nothing to remove")
	}
	// leaving after admission revokes the lease so Seat rejects the token
	r := admit(t, q, show, "o", 1)
	jti := r.Admitted[0].Lease.JTI
	if ok, err := q.Leave(ctx, show, "b"); err != nil || !ok {
		t.Fatal(err)
	}
	if rev, _ := q.IsRevoked(ctx, show, jti); !rev {
		t.Fatal("lease not revoked on leave")
	}
}

func TestRevokedLeaseRejectedByCheck(t *testing.T) {
	q, rdb, show := setup(t, nil)
	ctx := context.Background()
	_, _ = q.Join(ctx, show, "a")
	r := admit(t, q, show, "o", 1)
	jti := r.Admitted[0].Lease.JTI
	if rev, _ := q.IsRevoked(ctx, show, jti); rev {
		t.Fatal("revoked before revoke")
	}
	if ok, err := q.Revoke(ctx, show, "a"); err != nil || !ok {
		t.Fatalf("%v %v", ok, err)
	}
	// exactly the key and check the Seat Service uses
	if n := rdb.Exists(ctx, admission.RevokedKey(show, jti)).Val(); n != 1 {
		t.Fatal("seat revocation key missing")
	}
	if ttl := rdb.PTTL(ctx, admission.RevokedKey(show, jti)).Val(); ttl < 10*time.Minute {
		t.Fatalf("marker must outlive the lease, ttl %v", ttl)
	}
	if st, _ := q.Status(ctx, show, "a"); st.State != queue.StateNone {
		t.Fatalf("lease still visible: %+v", st)
	}
	if ok, _ := q.Revoke(ctx, show, "a"); ok {
		t.Fatal("second revoke must report no live lease")
	}
}

func TestQueueFull(t *testing.T) {
	q, _, show := setup(t, func(c *queue.Config) { c.QueueMaxLen = 2 })
	ctx := context.Background()
	_, _ = q.Join(ctx, show, "a")
	_, _ = q.Join(ctx, show, "b")
	if _, err := q.Join(ctx, show, "c"); err != queue.ErrQueueFull {
		t.Fatalf("%v", err)
	}
	if st, err := q.Join(ctx, show, "a"); err != nil || st.Added { // existing entries unaffected
		t.Fatalf("%+v %v", st, err)
	}
}

func TestDeactivateOnlyWhenEmpty(t *testing.T) {
	q, rdb, show := setup(t, nil)
	ctx := context.Background()
	_, _ = q.Join(ctx, show, "a")
	if err := q.Deactivate(ctx, show); err != nil {
		t.Fatal(err)
	}
	if !rdb.SIsMember(ctx, queue.ActiveKey, show).Val() {
		t.Fatal("non-empty show deactivated")
	}
	_, _ = q.Leave(ctx, show, "a")
	if err := q.Deactivate(ctx, show); err != nil {
		t.Fatal(err)
	}
	if rdb.SIsMember(ctx, queue.ActiveKey, show).Val() {
		t.Fatal("empty show still registered")
	}
}

func TestAllShowKeysShareOneHashSlot(t *testing.T) {
	q, rdb, show := setup(t, func(c *queue.Config) { c.HeartbeatTTL = 100 * time.Millisecond })
	ctx := context.Background()
	_, _ = q.Join(ctx, show, "a")
	_, _ = q.Join(ctx, show, "b")
	admit(t, q, show, "o", 1)
	_, _ = q.Leave(ctx, show, "b")
	_, _ = q.Revoke(ctx, show, "a")
	keys, err := rdb.Keys(ctx, "*"+show+"*").Result()
	if err != nil || len(keys) == 0 {
		t.Fatalf("%v %v", keys, err)
	}
	for _, k := range keys {
		if len(k) < 4 || k[:3] != "wr:" || k[3:4] != "{" || k[4:4+len(show)] != show || k[4+len(show)] != '}' {
			t.Errorf("key %q lacks the {show} hash tag", k)
		}
	}
}

func TestJoinRegistersShowAtomically(t *testing.T) {
	q, rdb, show := setup(t, nil)
	ctx := context.Background()
	if _, err := q.Join(ctx, show, "a"); err != nil {
		t.Fatal(err)
	}
	if !rdb.SIsMember(ctx, queue.ActiveKey, show).Val() {
		t.Fatal("join must register the show in the same script")
	}
}

// Simulates the old crash window: the entry exists but the show is missing
// from wr:active. A re-join and a heartbeat (/me) must both repair it.
func TestOrphanedQueueEntryIsReRegistered(t *testing.T) {
	q, rdb, show := setup(t, nil)
	ctx := context.Background()
	orphan := func() {
		rdb.SRem(ctx, queue.ActiveKey, show)
		if rdb.SIsMember(ctx, queue.ActiveKey, show).Val() {
			t.Fatal("setup: still registered")
		}
	}
	if _, err := q.Join(ctx, show, "a"); err != nil {
		t.Fatal(err)
	}
	orphan()
	if st, err := q.Status(ctx, show, "a"); err != nil || st.State != queue.StateQueued {
		t.Fatalf("%+v %v", st, err)
	}
	if !rdb.SIsMember(ctx, queue.ActiveKey, show).Val() {
		t.Fatal("Status heartbeat did not re-register the show")
	}
	orphan()
	if st, err := q.Join(ctx, show, "a"); err != nil || st.Added {
		t.Fatalf("%+v %v", st, err)
	}
	if !rdb.SIsMember(ctx, queue.ActiveKey, show).Val() {
		t.Fatal("re-join of an existing entry did not re-register the show")
	}
}

// Contract with the Seat Service: Revoke writes exactly the key that
// admission.RevokedKey (the helper Seat's RedisRevocations.Revoked reads) names.
func TestRevokeWritesTheKeySeatReads(t *testing.T) {
	q, rdb, show := setup(t, nil)
	ctx := context.Background()
	_, _ = q.Join(ctx, show, "a")
	jti := admit(t, q, show, "o", 1).Admitted[0].Lease.JTI
	if _, err := q.Revoke(ctx, show, "a"); err != nil {
		t.Fatal(err)
	}
	if rdb.Exists(ctx, admission.RevokedKey(show, jti)).Val() != 1 {
		t.Fatalf("Revoke did not write %s", admission.RevokedKey(show, jti))
	}
	if admission.RevokedKey(show, jti) != queue.RevokedKey(show, jti) {
		t.Fatal("queue.RevokedKey diverged from the shared helper")
	}
}
