//go:build integration

package feed

import (
	"context"
	"encoding/json"
	"io"
	"log/slog"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/redis/go-redis/v9"

	"seatflow/services/seat/internal/redisgate/redistest"
)

func quiet() *slog.Logger { return slog.New(slog.NewTextHandler(io.Discard, nil)) }

type fakeSink struct {
	mu       sync.Mutex
	got      []Message
	block    chan struct{} // non-nil: Write blocks until ctx is done
	closed   chan struct{}
	closeErr websocket.StatusCode
	once     sync.Once
}

func newSink(blocking bool) *fakeSink {
	s := &fakeSink{closed: make(chan struct{})}
	if blocking {
		s.block = make(chan struct{})
	}
	return s
}

func (s *fakeSink) Write(ctx context.Context, p []byte) error {
	if s.block != nil {
		<-ctx.Done() // a peer that never reads
		return ctx.Err()
	}
	var m Message
	if err := json.Unmarshal(p, &m); err != nil {
		return err
	}
	s.mu.Lock()
	s.got = append(s.got, m)
	s.mu.Unlock()
	return nil
}
func (s *fakeSink) Close(code websocket.StatusCode, _ string) error {
	s.once.Do(func() { s.mu.Lock(); s.closeErr = code; s.mu.Unlock(); close(s.closed) })
	return nil
}
func (s *fakeSink) Ping(context.Context) error { return nil }
func (s *fakeSink) code() websocket.StatusCode { s.mu.Lock(); defer s.mu.Unlock(); return s.closeErr }
func (s *fakeSink) count() int                 { s.mu.Lock(); defer s.mu.Unlock(); return len(s.got) }

func newTestHub(t *testing.T, rdb *redis.Client, cfg HubConfig) (*Hub, context.Context) {
	t.Helper()
	cfg.Log = quiet()
	h := NewHub(rdb, cfg)
	ctx, cancel := context.WithCancel(context.Background())
	var wg sync.WaitGroup
	wg.Add(1)
	go func() { defer wg.Done(); h.Run(ctx) }()
	t.Cleanup(func() {
		sctx, scancel := context.WithTimeout(context.Background(), 3*time.Second)
		h.Shutdown(sctx)
		scancel()
		cancel()
		wg.Wait()
	})
	return h, ctx
}

func startPublisher(t *testing.T, rdb *redis.Client) *Publisher {
	t.Helper()
	p := NewPublisher(rdb, PublisherConfig{Log: quiet()})
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() { p.Run(ctx); close(done) }()
	t.Cleanup(func() { cancel(); <-done })
	return p
}

func waitFor(t *testing.T, what string, d time.Duration, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(d)
	for time.Now().Before(deadline) {
		if cond() {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatalf("timed out waiting for %s", what)
}

// waitNumSub polls Redis (PUBSUB NUMSUB) until the show's feed channel has at
// least n subscribers.
func waitNumSub(t *testing.T, rdb *redis.Client, show string, n int64) {
	t.Helper()
	ch := channelKey(show)
	waitFor(t, "subscription on "+ch, 3*time.Second, func() bool {
		m, err := rdb.PubSubNumSub(context.Background(), ch).Result()
		return err == nil && m[ch] >= n
	})
}

// After Shutdown the subscriber loop ends by itself and logs nothing: closing
// the subscription on purpose is not a connection error to retry.
func TestHubShutdownEndsRunWithoutWarnNoise(t *testing.T) {
	rdb := redistest.Client(t)
	show := redistest.ShowID(t, rdb)
	logs := &strings.Builder{}
	var mu sync.Mutex
	h := NewHub(rdb, HubConfig{Log: slog.New(slog.NewTextHandler(lockedWriter{&mu, logs}, nil))})
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel() // Run must end WITHOUT this being called first
	runDone := make(chan struct{})
	go func() { h.Run(ctx); close(runDone) }()

	c := newClient(show, "u", 8)
	if err := h.register(c); err != nil {
		t.Fatal(err)
	}
	sink := newSink(false)
	go h.serve(ctx, c, sink)
	waitNumSub(t, rdb, show, 1)

	sctx, scancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer scancel()
	h.Shutdown(sctx)
	select {
	case <-runDone:
	case <-time.After(3 * time.Second):
		t.Fatal("Run did not end after Shutdown")
	}
	mu.Lock()
	defer mu.Unlock()
	if logs.Len() != 0 {
		t.Fatalf("shutdown logged: %s", logs.String())
	}
	if sink.code() != websocket.StatusGoingAway {
		t.Fatalf("client closed with %d, want 1001", sink.code())
	}
}

type lockedWriter struct {
	mu *sync.Mutex
	w  *strings.Builder
}

func (l lockedWriter) Write(p []byte) (int, error) {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.w.Write(p)
}

// A client that never reads is disconnected with 1013 without delaying a fast
// client, and the publisher is never blocked.
func TestSlowClientIsDisconnectedWithout1013DelayingFastClient(t *testing.T) {
	rdb := redistest.Client(t)
	show := redistest.ShowID(t, rdb)
	hub, ctx := newTestHub(t, rdb, HubConfig{Buffer: 256, WriteTimeout: 5 * time.Second})
	pub := startPublisher(t, rdb)

	slow, fast := newSink(true), newSink(false)
	cs, cf := newClient(show, "slow-user", 256), newClient(show, "fast-user", 256)
	for _, c := range []*client{cs, cf} {
		if err := hub.register(c); err != nil {
			t.Fatal(err)
		}
	}
	go hub.serve(ctx, cs, slow)
	go hub.serve(ctx, cf, fast)
	waitNumSub(t, rdb, show, 1) // SUBSCRIBE has landed

	const n = 1000
	start := time.Now()
	seats := make([]string, 0, 20)
	for i := 0; i < 20; i++ {
		seats = append(seats, "S"+string(rune('A'+i)))
	}
	// Paced bursts of 20 (a realistic fan-in): the fast client's 256 buffer
	// absorbs them while the slow one, which never reads, overflows after 256.
	for i := 0; i < n/len(seats); i++ {
		pub.Publish(show, Changes(StateHeld, seats...)...)
		time.Sleep(3 * time.Millisecond)
	}
	waitFor(t, "fast client to receive everything", 5*time.Second, func() bool { return fast.count() == n || fast.code() != 0 })
	t.Logf("fast got %d closeErr=%d dropped=%d", fast.count(), fast.code(), pub.Dropped())
	if d := time.Since(start); d > 4*time.Second {
		t.Fatalf("fast client took %v: the slow client delayed it", d)
	}
	select {
	case <-slow.closed:
		if slow.code() != websocket.StatusTryAgainLater {
			t.Fatalf("slow client closed with %d, want 1013", slow.code())
		}
	case <-time.After(3 * time.Second):
		t.Fatal("slow client was not disconnected")
	}
	// Strictly consecutive versions on the fast socket.
	fast.mu.Lock()
	got := append([]Message(nil), fast.got...)
	fast.mu.Unlock()
	for i := 1; i < len(got); i++ {
		if got[i].FeedVersion != got[i-1].FeedVersion+1 {
			t.Fatalf("versions not consecutive at %d: %d then %d", i, got[i-1].FeedVersion, got[i].FeedVersion)
		}
	}
	if fast.code() != 0 {
		t.Fatalf("fast client was closed with %d", fast.code())
	}
}

// Subscriptions are refcounted per show.
func TestSubscriptionIsRefcounted(t *testing.T) {
	rdb := redistest.Client(t)
	show := redistest.ShowID(t, rdb)
	hub, ctx := newTestHub(t, rdb, HubConfig{})
	numsub := func() int64 {
		m, err := rdb.PubSubNumSub(context.Background(), channelKey(show)).Result()
		if err != nil {
			t.Fatal(err)
		}
		return m[channelKey(show)]
	}
	a, b := newClient(show, "u1", 8), newClient(show, "u2", 8)
	sa, sb := newSink(false), newSink(false)
	for _, c := range []*client{a, b} {
		if err := hub.register(c); err != nil {
			t.Fatal(err)
		}
	}
	go hub.serve(ctx, a, sa)
	go hub.serve(ctx, b, sb)
	waitFor(t, "subscribed once", 3*time.Second, func() bool { return numsub() == 1 })
	a.kick(websocket.StatusNormalClosure, "")
	waitFor(t, "first socket gone", 3*time.Second, func() bool { return hub.Sockets() == 1 })
	if numsub() != 1 || hub.Subscribed() != 1 {
		t.Fatalf("one socket left but numsub=%d subscribed=%d", numsub(), hub.Subscribed())
	}
	b.kick(websocket.StatusNormalClosure, "")
	waitFor(t, "unsubscribed", 3*time.Second, func() bool { return numsub() == 0 && hub.Subscribed() == 0 })
}

// Per-user and per-replica limits.
func TestSocketLimits(t *testing.T) {
	rdb := redistest.Client(t)
	show := redistest.ShowID(t, rdb)
	hub, _ := newTestHub(t, rdb, HubConfig{MaxPerUser: 2, MaxSockets: 3})
	mk := func(user string) *client {
		c := newClient(show, user, 8)
		t.Cleanup(func() { hub.unregister(c) })
		return c
	}
	if err := hub.register(mk("u")); err != nil {
		t.Fatal(err)
	}
	if err := hub.register(mk("u")); err != nil {
		t.Fatal(err)
	}
	if err := hub.register(mk("u")); err != ErrTooManyUserSockets {
		t.Fatalf("third socket of one user: %v", err)
	}
	if err := hub.register(mk("v")); err != nil {
		t.Fatal(err)
	}
	if err := hub.register(mk("w")); err != ErrTooManySockets {
		t.Fatalf("replica cap: %v", err)
	}
}

// After a subscriber connection error the hub tells sockets to resync.
func TestResyncAfterSubscriberReconnect(t *testing.T) {
	base := redistest.Client(t)
	show := redistest.ShowID(t, base)
	// A dedicated, named client so only OUR pub/sub connection is killed (the
	// dev Redis is shared).
	opt := *base.Options()
	name := "feedtest-" + show
	opt.ClientName = name
	rdb := redis.NewClient(&opt)
	t.Cleanup(func() { rdb.Close() })

	hub, ctx := newTestHub(t, rdb, HubConfig{ReceiveTimeout: 200 * time.Millisecond})
	c := newClient(show, "u", 64)
	sink := newSink(false)
	if err := hub.register(c); err != nil {
		t.Fatal(err)
	}
	go hub.serve(ctx, c, sink)
	waitFor(t, "subscribed", 3*time.Second, func() bool {
		m, _ := base.PubSubNumSub(context.Background(), channelKey(show)).Result()
		return m[channelKey(show)] == 1
	})
	list, err := base.Do(context.Background(), "CLIENT", "LIST", "TYPE", "pubsub").Text()
	if err != nil {
		t.Fatalf("cannot list clients: %v", err)
	}
	killed := 0
	for _, line := range strings.Split(list, "\n") {
		if !strings.Contains(line, "name="+name+" ") {
			continue
		}
		for _, f := range strings.Fields(line) {
			if id, ok := strings.CutPrefix(f, "id="); ok {
				if err := base.Do(context.Background(), "CLIENT", "KILL", "ID", id).Err(); err == nil {
					killed++
				}
			}
		}
	}
	if killed == 0 {
		t.Fatalf("found no pub/sub connection named %s in %q", name, list)
	}
	waitFor(t, "resync message", 10*time.Second, func() bool {
		sink.mu.Lock()
		defer sink.mu.Unlock()
		for _, m := range sink.got {
			if m.Resync {
				return true
			}
		}
		return false
	})
	// And the feed works again after the reconnect.
	pub := startPublisher(t, base)
	before := sink.count()
	pub.Publish(show, Change{SeatID: "A1", State: StateHeld})
	waitFor(t, "message after reconnect", 5*time.Second, func() bool { return sink.count() > before })
}
