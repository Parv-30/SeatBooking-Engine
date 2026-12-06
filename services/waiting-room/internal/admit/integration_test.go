//go:build integration

package admit_test

import (
	"context"
	"fmt"
	"sync"
	"testing"
	"time"

	"seatflow/services/waiting-room/internal/admit"
	"seatflow/services/waiting-room/internal/queue"
	"seatflow/services/waiting-room/internal/redistest"
)

// onlyShow hides every other show registered in the shared dev Redis.
type onlyShow struct {
	*queue.Queue
	show string
}

func (o onlyShow) ActiveShows(ctx context.Context) ([]string, error) {
	all, err := o.Queue.ActiveShows(ctx)
	if err != nil {
		return nil, err
	}
	for _, s := range all {
		if s == o.show {
			return []string{s}, nil
		}
	}
	return nil, nil
}

type fakeClock struct{ t time.Time }

func (c *fakeClock) Now() time.Time { return c.t }

func cfg() queue.Config {
	return queue.Config{HeartbeatTTL: time.Minute, RejoinCooldown: 10 * time.Second, QueueMaxAge: 2 * time.Hour,
		AdmissionTTL: 10 * time.Minute, JoinRatePerSec: 2, QueueMaxLen: 100000, OpTimeout: 5 * time.Second}
}

func fill(t *testing.T, q *queue.Queue, show string, n int) {
	t.Helper()
	for i := 0; i < n; i++ {
		if _, err := q.Join(context.Background(), show, fmt.Sprintf("u%04d", i)); err != nil {
			t.Fatal(err)
		}
	}
}

func TestSchedulerAdmitsAtConfiguredRate(t *testing.T) {
	rdb := redistest.Client(t)
	show := redistest.ShowID(t, rdb)
	q := queue.New(rdb, cfg())
	fill(t, q, show, 300)
	clk := &fakeClock{t: time.Unix(1_700_000_000, 0)}
	s := admit.New(onlyShow{q, show}, admit.Config{Owner: "A", RatePerSec: 100, Tick: 100 * time.Millisecond,
		LeaderTTL: 5 * time.Second, Now: clk.Now})
	for i := 0; i < 10; i++ { // exactly one simulated second
		s.Tick(context.Background())
		clk.t = clk.t.Add(100 * time.Millisecond)
	}
	if got := rdb.ZCard(context.Background(), "wr:{"+show+"}:q").Val(); got != 200 {
		t.Fatalf("queue left %d, want 200 (100 admitted)", got)
	}
	st, _ := q.Status(context.Background(), show, "u0000")
	if st.State != queue.StateAdmitted {
		t.Fatalf("head of queue not admitted: %+v", st)
	}
	st, _ = q.Status(context.Background(), show, "u0100")
	if st.State != queue.StateQueued || st.Position != 1 {
		t.Fatalf("u0100: %+v", st)
	}
}

func TestTwoSchedulersOnlyLeaderAdmitsAndStopReleasesLock(t *testing.T) {
	rdb := redistest.Client(t)
	show := redistest.ShowID(t, rdb)
	q := queue.New(rdb, cfg())
	fill(t, q, show, 200)
	clk := &fakeClock{t: time.Unix(1_700_000_000, 0)}
	var mu sync.Mutex // the clock is shared by both schedulers
	now := func() time.Time { mu.Lock(); defer mu.Unlock(); return clk.t }
	mk := func(owner string) *admit.Scheduler {
		return admit.New(onlyShow{q, show}, admit.Config{Owner: owner, RatePerSec: 100, Tick: 100 * time.Millisecond,
			LeaderTTL: 5 * time.Second, Now: now})
	}
	a, b := mk("A"), mk("B")
	var wg sync.WaitGroup
	for i := 0; i < 10; i++ {
		wg.Add(2)
		go func() { defer wg.Done(); a.Tick(context.Background()) }()
		go func() { defer wg.Done(); b.Tick(context.Background()) }()
		wg.Wait()
		mu.Lock()
		clk.t = clk.t.Add(100 * time.Millisecond)
		mu.Unlock()
	}
	ctx := context.Background()
	left := rdb.ZCard(ctx, "wr:{"+show+"}:q").Val()
	if left != 100 {
		t.Fatalf("queue left %d, want 100: admissions must equal one scheduler's rate, not two", left)
	}
	admitted := map[string]bool{}
	for i := 0; i < 200; i++ {
		if rdb.Exists(ctx, fmt.Sprintf("wr:{%s}:lease:u%04d", show, i)).Val() == 1 {
			admitted[fmt.Sprint(i)] = true
		}
	}
	if len(admitted) != 100 {
		t.Fatalf("%d leases", len(admitted))
	}
	leader := rdb.Get(ctx, "wr:{"+show+"}:leader").Val()
	if leader != "A" && leader != "B" {
		t.Fatalf("leader %q", leader)
	}
	// graceful stop of the leader releases the lock for the other replica
	stopCtx, cancel := context.WithCancel(ctx)
	ch := make(chan time.Time)
	var leaderSched *admit.Scheduler
	if leader == "A" {
		leaderSched = admit.New(onlyShow{q, show}, admit.Config{Owner: "A", RatePerSec: 100, LeaderTTL: 5 * time.Second, Now: now, Ticks: ch})
	} else {
		leaderSched = admit.New(onlyShow{q, show}, admit.Config{Owner: "B", RatePerSec: 100, LeaderTTL: 5 * time.Second, Now: now, Ticks: ch})
	}
	done := make(chan struct{})
	go func() { leaderSched.Run(stopCtx); close(done) }()
	ch <- now()
	ch <- now()
	cancel()
	<-done
	if n := rdb.Exists(ctx, "wr:{"+show+"}:leader").Val(); n != 0 {
		t.Fatal("leader lock not released on shutdown")
	}
}

func TestStaleDroppedByScheduler(t *testing.T) {
	rdb := redistest.Client(t)
	show := redistest.ShowID(t, rdb)
	c := cfg()
	c.HeartbeatTTL = 400 * time.Millisecond
	q := queue.New(rdb, c)
	fill(t, q, show, 5)
	time.Sleep(550 * time.Millisecond)
	if _, err := q.Status(context.Background(), show, "u0004"); err != nil { // only the last user heartbeats
		t.Fatal(err)
	}
	clk := &fakeClock{t: time.Unix(1_700_000_000, 0)}
	s := admit.New(onlyShow{q, show}, admit.Config{Owner: "A", RatePerSec: 1000, LeaderTTL: 5 * time.Second, Now: clk.Now})
	s.Tick(context.Background())
	for i := 0; i < 4; i++ {
		if st, _ := q.Status(context.Background(), show, fmt.Sprintf("u%04d", i)); st.State != queue.StateNone {
			t.Fatalf("stale u%04d: %+v", i, st)
		}
	}
	if st, _ := q.Status(context.Background(), show, "u0004"); st.State != queue.StateAdmitted {
		t.Fatalf("fresh user not admitted: %+v", st)
	}
	// queue drained: the next tick unregisters the show
	s.Tick(context.Background())
	if rdb.SIsMember(context.Background(), queue.ActiveKey, show).Val() {
		t.Fatal("empty show still registered")
	}
}

// Crash window: the queue entry exists but the show is absent from wr:active.
// The scheduler cannot see it until the user's next heartbeat/join re-registers
// the show; after that it admits normally.
func TestSchedulerAdmitsAfterOrphanedShowIsReRegistered(t *testing.T) {
	rdb := redistest.Client(t)
	show := redistest.ShowID(t, rdb)
	q := queue.New(rdb, cfg())
	ctx := context.Background()
	fill(t, q, show, 5)
	rdb.SRem(ctx, queue.ActiveKey, show) // simulated crash between entry and registration
	clk := &fakeClock{t: time.Unix(1_700_000_000, 0)}
	s := admit.New(onlyShow{q, show}, admit.Config{Owner: "A", RatePerSec: 100, Tick: 100 * time.Millisecond,
		LeaderTTL: 5 * time.Second, Now: clk.Now})
	s.Tick(ctx)
	if n := rdb.ZCard(ctx, "wr:{"+show+"}:q").Val(); n != 5 {
		t.Fatalf("orphaned show admitted (%d left): precondition of the test is wrong", n)
	}
	if _, err := q.Status(ctx, show, "u0000"); err != nil { // the client's next poll
		t.Fatal(err)
	}
	clk.t = clk.t.Add(100 * time.Millisecond)
	s.Tick(ctx)
	if st, _ := q.Status(ctx, show, "u0000"); st.State != queue.StateAdmitted {
		t.Fatalf("scheduler did not admit after re-registration: %+v", st)
	}
}
