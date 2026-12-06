package feed

import (
	"context"
	"expvar"
	"hash/fnv"
	"io"
	"log/slog"
	"net"
	"net/http"
	"strconv"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/redis/go-redis/v9"
)

func TestTokenFrom(t *testing.T) {
	tests := []struct {
		name   string
		hdr    map[string][]string
		want   string
		wantOK bool
	}{
		{"none", nil, "", false},
		{"authorization", map[string][]string{"Authorization": {"Bearer abc.def"}}, "abc.def", true},
		{"authorization lowercase scheme", map[string][]string{"Authorization": {"bearer abc"}}, "abc", true},
		{"empty bearer", map[string][]string{"Authorization": {"Bearer "}}, "", false},
		{"subprotocol", map[string][]string{"Sec-Websocket-Protocol": {"seatflow.feed.v1, bearer.aaa.bbb.ccc"}}, "aaa.bbb.ccc", true},
		{"subprotocol separate headers", map[string][]string{"Sec-Websocket-Protocol": {"seatflow.feed.v1", "bearer.xyz"}}, "xyz", true},
		{"subprotocol without token", map[string][]string{"Sec-Websocket-Protocol": {"seatflow.feed.v1, bearer."}}, "", false},
		{"other subprotocol only", map[string][]string{"Sec-Websocket-Protocol": {"chat"}}, "", false},
	}
	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			r := &http.Request{Header: http.Header(tc.hdr)}
			if r.Header == nil {
				r.Header = http.Header{}
			}
			got, ok := tokenFrom(r)
			if got != tc.want || ok != tc.wantOK {
				t.Fatalf("got (%q,%v), want (%q,%v)", got, ok, tc.want, tc.wantOK)
			}
		})
	}
}

func TestQueryTokenIsNotAccepted(t *testing.T) {
	r, _ := http.NewRequest("GET", "http://x/v1/shows/s/feed?access_token=abc", nil)
	if tok, ok := tokenFrom(r); ok {
		t.Fatalf("token taken from the URL: %q (URLs get logged)", tok)
	}
}

func TestShowFromChannel(t *testing.T) {
	tests := []struct {
		in   string
		want string
		ok   bool
	}{
		{"feed:{show-1}", "show-1", true},
		{"feed:{}", "", false},
		{"feed:show", "", false},
		{"other:{show}", "", false},
		{"feed:{a:b.c}", "a:b.c", true},
	}
	for _, tc := range tests {
		got, ok := showFromChannel(tc.in)
		if got != tc.want || ok != tc.ok {
			t.Errorf("showFromChannel(%q) = (%q,%v), want (%q,%v)", tc.in, got, ok, tc.want, tc.ok)
		}
	}
}

func TestValidShowID(t *testing.T) {
	for in, want := range map[string]bool{"show-1": true, "a.b:c_d": true, "": false, "a{b": false, "a}b": false, "a b": false,
		"a,b": false, "a/b": false, "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa": false} {
		if validShowID(in) != want {
			t.Errorf("validShowID(%q) != %v", in, want)
		}
	}
}

func TestClientOverflowKicksWith1013(t *testing.T) {
	c := newClient("s", "u", 4)
	for i := 0; i < 4; i++ {
		c.enqueue([]byte("x"))
	}
	if c.kicked() {
		t.Fatal("kicked before the buffer is full")
	}
	c.enqueue([]byte("overflow")) // must not block
	if !c.kicked() || c.code != websocket.StatusTryAgainLater {
		t.Fatalf("kicked=%v code=%d, want 1013", c.kicked(), c.code)
	}
	c.enqueue([]byte("after kick")) // no panic, no block
	c.kick(websocket.StatusGoingAway, "later kicks do not override")
	if c.code != websocket.StatusTryAgainLater {
		t.Fatalf("first kick must win, got %d", c.code)
	}
}

func TestNilPublisherIsANoop(t *testing.T) {
	var p *Publisher
	p.Publish("s", Changes(StateHeld, "A1")...)
	p.Resync("s")
	if p.Dropped() != 0 {
		t.Fatal("nil publisher dropped something")
	}
}

func TestPublisherQueueFullDropsAndFlagsResync(t *testing.T) {
	p := NewPublisher(nil, PublisherConfig{Shards: 1, Queue: 2})
	p.Publish("s", Changes(StateHeld, "A1", "A2", "A3", "A4")...) // never blocks, nobody drains
	if p.Dropped() != 2 {
		t.Fatalf("dropped = %d, want 2", p.Dropped())
	}
	p.mu.Lock()
	_, flagged := p.resync["s"]
	p.mu.Unlock()
	if !flagged {
		t.Fatal("a drop must flag the show for a RESYNC message")
	}
	p.Publish("bad{show", Changes(StateHeld, "A1")...) // unsafe id ignored
	p.Publish("", Changes(StateHeld, "A1")...)
	if p.Dropped() != 2 {
		t.Fatal("unsafe show ids must be ignored, not counted")
	}
}

func TestShardOfMatchesFNV1aAndDoesNotAllocate(t *testing.T) {
	for _, tc := range []struct{ show, seat string }{{"show-1", "A1"}, {"", ""}, {"a-long-show-id-0123456789", "ZZ99"}} {
		for _, n := range []int{1, 4, 7} {
			h := fnv.New32a()
			_, _ = h.Write([]byte(tc.show))
			_, _ = h.Write([]byte{0})
			_, _ = h.Write([]byte(tc.seat))
			if got, want := shardOf(tc.show, tc.seat, n), int(h.Sum32()%uint32(n)); got != want {
				t.Fatalf("shardOf(%q,%q,%d) = %d, want %d", tc.show, tc.seat, n, got, want)
			}
		}
	}
	if a := testing.AllocsPerRun(100, func() { _ = shardOf("show-1", "A1", 4) }); a != 0 {
		t.Fatalf("shardOf allocates %v times", a)
	}
}

func TestPublishCountsDropsInTotalCounter(t *testing.T) {
	p := NewPublisher(nil, PublisherConfig{Shards: 1, Queue: 1}) // never Run: the queue fills
	before := DroppedTotal()
	p.Publish("show-1", Changes(StateHeld, "A1", "A2", "A3")...)
	if p.Dropped() != 2 || DroppedTotal()-before != 2 {
		t.Fatalf("dropped %d (total delta %d), want 2", p.Dropped(), DroppedTotal()-before)
	}
	if v := expvar.Get("seat_feed_dropped_total"); v == nil || v.String() == "" {
		t.Fatal("expvar seat_feed_dropped_total not published")
	}
}

// The shutdown flush of queued changes is bounded by ONE deadline, however slow
// Redis is: here every Redis call hangs until its own timeout.
func TestPublisherShutdownFlushIsBounded(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	go func() { // accept and never answer
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			defer c.Close()
		}
	}()
	rdb := redis.NewClient(&redis.Options{Addr: ln.Addr().String(), MaxRetries: -1, DialTimeout: 50 * time.Millisecond, ReadTimeout: 100 * time.Millisecond, WriteTimeout: 100 * time.Millisecond})
	defer rdb.Close()
	p := NewPublisher(rdb, PublisherConfig{Shards: 1, Queue: 100, Batch: 1, Timeout: 100 * time.Millisecond,
		ShutdownFlush: 300 * time.Millisecond, Log: slog.New(slog.NewTextHandler(io.Discard, nil))})
	for i := 0; i < 100; i++ {
		p.Publish("show-1", Change{SeatID: "S" + strconv.Itoa(i), State: StateHeld})
	}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() { p.Run(ctx); close(done) }()
	cancel()
	start := time.Now()
	select {
	case <-done:
	case <-time.After(5 * time.Second):
		t.Fatal("Run did not return: the shutdown flush is unbounded")
	}
	// Unbounded this would take about 100 calls x 100ms = 10s.
	if d := time.Since(start); d > 1500*time.Millisecond {
		t.Fatalf("shutdown took %v with a 300ms flush budget", d)
	}
}

func TestAuthorizedByHeader(t *testing.T) {
	for h, want := range map[string]bool{"Bearer abc": true, "bearer abc": true, "Bearer ": false, "": false, "Basic abc": false} {
		r := &http.Request{Header: http.Header{}}
		if h != "" {
			r.Header.Set("Authorization", h)
		}
		if authorizedByHeader(r) != want {
			t.Fatalf("%q: want %v", h, want)
		}
	}
}
