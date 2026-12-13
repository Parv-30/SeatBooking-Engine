package admit

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"log/slog"
	"sync"
	"testing"
	"time"

	"github.com/prometheus/client_golang/prometheus/testutil"

	"seatflow/services/waiting-room/internal/metrics"
	"seatflow/services/waiting-room/internal/queue"
)

type fakeStore struct {
	mu       sync.Mutex
	shows    []string
	leader   bool
	err      error
	size     int64
	queued   int // users waiting; Admit pops min(batch, queued)
	batches  []int
	admitted int
	deact    []string
	released []string
}

func (f *fakeStore) ActiveShows(context.Context) ([]string, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.shows, nil
}

func (f *fakeStore) Admit(_ context.Context, show, owner string, batch int, _ time.Duration, jtis []string) (queue.AdmitResult, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.batches = append(f.batches, batch)
	if f.err != nil {
		return queue.AdmitResult{}, f.err
	}
	if !f.leader {
		return queue.AdmitResult{}, nil
	}
	if len(jtis) < batch {
		panic("not enough jtis")
	}
	n := batch
	if n > f.queued {
		n = f.queued
	}
	f.queued -= n
	f.admitted += n
	r := queue.AdmitResult{Leader: true, Size: int64(f.queued)}
	for i := 0; i < n; i++ {
		r.Admitted = append(r.Admitted, queue.Admission{UserID: "u"})
	}
	return r, nil
}

func (f *fakeStore) ReleaseLeader(_ context.Context, show, owner string) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.released = append(f.released, show+"/"+owner)
	return nil
}

func (f *fakeStore) Deactivate(_ context.Context, show string) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.deact = append(f.deact, show)
	return nil
}

type clock struct{ t time.Time }

func (c *clock) Now() time.Time { return c.t }

func newSched(f *fakeStore, rate int) (*Scheduler, *clock) {
	c := &clock{t: time.Unix(1_700_000_000, 0)}
	return New(f, Config{Owner: "me", RatePerSec: rate, Tick: 100 * time.Millisecond, Now: c.Now}), c
}

func ticks(s *Scheduler, c *clock, n int) {
	for i := 0; i < n; i++ {
		s.Tick(context.Background())
		c.t = c.t.Add(100 * time.Millisecond)
	}
}

func TestAdmitsAtConfiguredRate(t *testing.T) {
	for _, tc := range []struct{ rate, ticks, want int }{
		{100, 10, 100}, // 10 per tick
		{100, 30, 300},
		{5, 10, 5}, // fractional: one every other tick
		{3, 100, 30},
		{1, 20, 2},
	} {
		f := &fakeStore{shows: []string{"s"}, leader: true, queued: 100000}
		s, c := newSched(f, tc.rate)
		ticks(s, c, tc.ticks)
		if f.admitted != tc.want {
			t.Errorf("rate %d x %d ticks: admitted %d want %d", tc.rate, tc.ticks, f.admitted, tc.want)
		}
	}
}

func TestBatchBoundedAndStallDoesNotBurst(t *testing.T) {
	f := &fakeStore{shows: []string{"s"}, leader: true, queued: 100000}
	s, c := newSched(f, 5000)
	ticks(s, c, 1)
	if f.batches[0] != 500 {
		t.Fatalf("first tick batch %d", f.batches[0])
	}
	c.t = c.t.Add(time.Hour) // process stalled
	s.Tick(context.Background())
	if got := f.batches[1]; got > MaxBatch {
		t.Fatalf("batch %d exceeds MaxBatch", got)
	}
}

func TestNotLeaderAdmitsNothingAndKeepsNoBudget(t *testing.T) {
	f := &fakeStore{shows: []string{"s"}, leader: false, queued: 1000}
	s, c := newSched(f, 100)
	ticks(s, c, 50)
	if f.admitted != 0 {
		t.Fatal("follower admitted")
	}
	f.leader = true
	s.Tick(context.Background())
	if f.batches[len(f.batches)-1] != 10 {
		t.Fatalf("new leader must not burst: batch %d", f.batches[len(f.batches)-1])
	}
}

func TestDryQueueBanksNoBurst(t *testing.T) {
	f := &fakeStore{shows: []string{"s"}, leader: true, queued: 0}
	s, c := newSched(f, 100)
	ticks(s, c, 30)
	f.queued = 1000
	ticks(s, c, 1)
	if f.admitted != 10 {
		t.Fatalf("admitted %d after idle", f.admitted)
	}
}

func TestErrorKeepsBudgetAndIsNotLeaderSignal(t *testing.T) {
	f := &fakeStore{shows: []string{"s"}, leader: true, queued: 1000, err: errors.New("redis down")}
	s, c := newSched(f, 100)
	ticks(s, c, 3)
	if f.admitted != 0 {
		t.Fatal("admitted while erroring")
	}
	f.err = nil
	ticks(s, c, 1)
	if f.admitted == 0 || f.admitted > 100 {
		t.Fatalf("admitted %d after recovery", f.admitted)
	}
}

func TestDeactivatesEmptyShow(t *testing.T) {
	f := &fakeStore{shows: []string{"s"}, leader: true, queued: 0}
	s, c := newSched(f, 100)
	ticks(s, c, 1)
	if len(f.deact) != 1 || f.deact[0] != "s" {
		t.Fatalf("deact %v", f.deact)
	}
	f2 := &fakeStore{shows: []string{"s"}, leader: false}
	s2, c2 := newSched(f2, 100)
	ticks(s2, c2, 1)
	if len(f2.deact) != 0 {
		t.Fatal("follower must not deactivate")
	}
}

func TestRunStopsAndReleasesLeadership(t *testing.T) {
	f := &fakeStore{shows: []string{"led", "other"}, leader: true, queued: 5}
	ch := make(chan time.Time)
	c := &clock{t: time.Unix(1_700_000_000, 0)}
	s := New(f, Config{Owner: "me", RatePerSec: 10, Now: c.Now, Ticks: ch})
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() { s.Run(ctx); close(done) }()
	ch <- c.t
	ch <- c.t // second send returns only after the first Tick finished
	cancel()
	select {
	case <-done:
	case <-time.After(2 * time.Second):
		t.Fatal("Run did not stop")
	}
	if len(f.released) != 2 {
		t.Fatalf("released %v", f.released)
	}
}

func TestKnownFollowerProbesWithEmptyBatchAndTakesOverWithoutBurst(t *testing.T) {
	f := &fakeStore{shows: []string{"s"}, leader: false, queued: 1000}
	s, c := newSched(f, 100)
	ticks(s, c, 5)
	// first tick is optimistic (full batch), every later tick is a probe
	for i, b := range f.batches[1:] {
		if b != 0 {
			t.Fatalf("follower tick %d built a batch of %d (jti ids for a non-leader)", i+1, b)
		}
	}
	f.leader = true
	s.Tick(context.Background()) // probe wins leadership, then one real batch
	if got := f.batches[len(f.batches)-1]; got != 10 {
		t.Fatalf("takeover batch %d, want 10 (one tick of budget, no burst)", got)
	}
}

func TestReleaseAllCoversLeaderWhoseFirstAdmitErrored(t *testing.T) {
	f := &fakeStore{shows: []string{"s"}, leader: true, queued: 5, err: errors.New("redis down")}
	ch := make(chan time.Time)
	c := &clock{t: time.Unix(1_700_000_000, 0)}
	s := New(f, Config{Owner: "me", RatePerSec: 10, Now: c.Now, Ticks: ch})
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() { s.Run(ctx); close(done) }()
	ch <- c.t
	ch <- c.t
	cancel()
	<-done
	// the Admit outcome was unknown (st.last never set): the lock may be ours
	if len(f.released) != 1 || f.released[0] != "s/me" {
		t.Fatalf("released %v", f.released)
	}
}

func TestTickLogsCarryTraceAndCorrelationIDs(t *testing.T) {
	var buf bytes.Buffer
	log := slog.New(slog.NewJSONHandler(&buf, nil))
	f := &fakeStore{shows: []string{"s"}, leader: true, queued: 100}
	c := &clock{t: time.Unix(1_700_000_000, 0)}
	s := New(f, Config{Owner: "me", RatePerSec: 100, Tick: 100 * time.Millisecond, Now: c.Now, Log: log})
	s.Tick(context.Background())
	var m map[string]any
	if err := json.Unmarshal(bytes.TrimSpace(buf.Bytes()), &m); err != nil {
		t.Fatalf("log %q: %v", buf.String(), err)
	}
	if m["traceId"] == "" || m["traceId"] == nil || m["correlationId"] == "" || m["correlationId"] == nil {
		t.Fatalf("missing ids: %v", m)
	}
}

func TestAdmissionsAreCounted(t *testing.T) {
	before := testutil.ToFloat64(metrics.Admitted)
	f := &fakeStore{shows: []string{"s"}, leader: true, queued: 100000}
	s, c := newSched(f, 100)
	ticks(s, c, 5)
	if got := testutil.ToFloat64(metrics.Admitted) - before; got != float64(f.admitted) || got == 0 {
		t.Fatalf("counted %v of %d", got, f.admitted)
	}
}
