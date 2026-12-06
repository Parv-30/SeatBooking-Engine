package feed

import (
	"net/http"
	"testing"

	"github.com/coder/websocket"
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
