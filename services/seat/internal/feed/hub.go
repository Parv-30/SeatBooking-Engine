package feed

import (
	"context"
	"errors"
	"log/slog"
	"math/rand/v2"
	"net"
	"strings"
	"sync"
	"time"

	"github.com/coder/websocket"
	"github.com/redis/go-redis/v9"
)

// Registration errors.
var (
	ErrTooManySockets     = errors.New("feed: too many sockets on this replica")
	ErrTooManyUserSockets = errors.New("feed: too many sockets for this user")
	ErrHubClosed          = errors.New("feed: shutting down")
)

// HubConfig tunes a Hub.
type HubConfig struct {
	Buffer           int // per-socket outbound buffer; overflow closes with 1013. Default 256.
	MaxPerUser       int // concurrent sockets per user per replica. Default 5.
	MaxSockets       int // concurrent sockets per replica. Default 20000.
	WriteTimeout     time.Duration
	PingInterval     time.Duration
	PongTimeout      time.Duration
	ReceiveTimeout   time.Duration // pub/sub idle interval before a PING health check
	SubscribeTimeout time.Duration
	Log              *slog.Logger
}

func (c *HubConfig) defaults() {
	if c.Buffer <= 0 {
		c.Buffer = 256
	}
	if c.MaxPerUser <= 0 {
		c.MaxPerUser = 5
	}
	if c.MaxSockets <= 0 {
		c.MaxSockets = 20000
	}
	if c.WriteTimeout <= 0 {
		c.WriteTimeout = 5 * time.Second
	}
	if c.PingInterval <= 0 {
		c.PingInterval = 30 * time.Second
	}
	if c.PongTimeout <= 0 {
		c.PongTimeout = 10 * time.Second
	}
	if c.ReceiveTimeout <= 0 {
		c.ReceiveTimeout = 15 * time.Second
	}
	if c.SubscribeTimeout <= 0 {
		c.SubscribeTimeout = 2 * time.Second
	}
	if c.Log == nil {
		c.Log = slog.Default()
	}
}

// sink is the socket as the hub sees it (the real one is a *websocket.Conn).
type sink interface {
	Write(ctx context.Context, p []byte) error
	Close(code websocket.StatusCode, reason string) error
	Ping(ctx context.Context) error
}

// client is one connected socket. Everything that can block (writes, close
// handshakes) happens on its own goroutine, never on the publisher's.
type client struct {
	showID string
	userID string
	send   chan []byte

	done   chan struct{} // closed by kick
	once   sync.Once
	code   websocket.StatusCode
	reason string
}

func newClient(show, user string, buf int) *client {
	return &client{showID: show, userID: user, send: make(chan []byte, buf), done: make(chan struct{})}
}

// kick asks the client's goroutine to close the socket. Non-blocking.
func (c *client) kick(code websocket.StatusCode, reason string) {
	c.once.Do(func() { c.code, c.reason = code, reason; close(c.done) })
}

func (c *client) kicked() bool {
	select {
	case <-c.done:
		return true
	default:
		return false
	}
}

// enqueue never blocks: a full buffer kicks the client with 1013.
func (c *client) enqueue(p []byte) {
	if c.kicked() {
		return
	}
	select {
	case c.send <- p:
	default:
		c.kick(websocket.StatusTryAgainLater, "too slow, reconnect and re-fetch the snapshot")
	}
}

// Hub fans Redis pub/sub messages out to the sockets of THIS replica. Every
// replica has its own Hub and its own subscription, which is how a hold made
// through one replica reaches sockets connected to another.
type Hub struct {
	rdb *redis.Client
	cfg HubConfig
	ps  *redis.PubSub

	subMu   sync.Mutex // serializes subscription changes
	mu      sync.RWMutex
	shows   map[string]map[*client]struct{}
	perUser map[string]int
	total   int
	closed  bool

	resyncWanted bool // set under mu on a pub/sub error, cleared when resubscribed
	wg           sync.WaitGroup
}

// NewHub builds a Hub; call Run to start its subscriber loop.
func NewHub(rdb *redis.Client, cfg HubConfig) *Hub {
	cfg.defaults()
	return &Hub{rdb: rdb, cfg: cfg, ps: rdb.Subscribe(context.Background()),
		shows: map[string]map[*client]struct{}{}, perUser: map[string]int{}}
}

// Sockets is the number of connected sockets (tests, metrics).
func (h *Hub) Sockets() int {
	h.mu.RLock()
	defer h.mu.RUnlock()
	return h.total
}

// Subscribed is the number of shows with a live subscription (tests, metrics).
func (h *Hub) Subscribed() int {
	h.mu.RLock()
	defer h.mu.RUnlock()
	return len(h.shows)
}

// register adds a client, subscribing to the show's channel when it is the
// first one. Limits are enforced here.
func (h *Hub) register(c *client) error {
	h.mu.Lock()
	if h.closed {
		h.mu.Unlock()
		return ErrHubClosed
	}
	if h.total >= h.cfg.MaxSockets {
		h.mu.Unlock()
		return ErrTooManySockets
	}
	if h.perUser[c.userID] >= h.cfg.MaxPerUser {
		h.mu.Unlock()
		return ErrTooManyUserSockets
	}
	set := h.shows[c.showID]
	first := set == nil
	if first {
		set = map[*client]struct{}{}
		h.shows[c.showID] = set
	}
	set[c] = struct{}{}
	h.perUser[c.userID]++
	h.total++
	h.wg.Add(1)
	h.mu.Unlock()
	if first {
		h.syncSub(c.showID)
	}
	return nil
}

// unregister removes a client and unsubscribes when it was the last one.
func (h *Hub) unregister(c *client) {
	h.mu.Lock()
	set := h.shows[c.showID]
	if _, present := set[c]; !present {
		h.mu.Unlock()
		return
	}
	delete(set, c)
	h.perUser[c.userID]--
	if h.perUser[c.userID] <= 0 {
		delete(h.perUser, c.userID)
	}
	h.total--
	last := len(set) == 0
	if last {
		delete(h.shows, c.showID)
	}
	h.mu.Unlock()
	h.wg.Done()
	if last {
		h.syncSub(c.showID)
	}
}

// syncSub makes the Redis subscription of one show match the socket registry
// (subscribed iff a local socket exists). Serialized, so interleaved first/last
// registrations converge on the registry's state. Subscribe and Unsubscribe are
// idempotent. go-redis remembers a channel even when Subscribe fails and
// resubscribes on reconnect, which also triggers a resync broadcast.
func (h *Hub) syncSub(show string) {
	h.subMu.Lock()
	defer h.subMu.Unlock()
	h.mu.RLock()
	_, want := h.shows[show]
	h.mu.RUnlock()
	ctx, cancel := context.WithTimeout(context.Background(), h.cfg.SubscribeTimeout)
	defer cancel()
	var err error
	if want {
		err = h.ps.Subscribe(ctx, channelKey(show))
	} else {
		err = h.ps.Unsubscribe(ctx, channelKey(show))
	}
	if err != nil {
		h.cfg.Log.Warn("seat feed subscription change failed; retried on reconnect", "showId", show, "subscribe", want, "error", err.Error())
	}
}

// dispatch delivers one raw feed message to the show's local sockets.
func (h *Hub) dispatch(show string, payload []byte) {
	h.mu.RLock()
	defer h.mu.RUnlock()
	for c := range h.shows[show] {
		c.enqueue(payload)
	}
}

var resyncPayload = []byte(`{"feedVersion":0,"resync":true}`)

// broadcastResync tells every local socket to re-fetch the snapshot.
func (h *Hub) broadcastResync() {
	h.mu.RLock()
	defer h.mu.RUnlock()
	for _, set := range h.shows {
		for c := range set {
			c.enqueue(resyncPayload)
		}
	}
}

func showFromChannel(ch string) (string, bool) {
	s, ok := strings.CutPrefix(ch, "feed:{")
	if !ok {
		return "", false
	}
	s, ok = strings.CutSuffix(s, "}")
	return s, ok && s != ""
}

// Run is the subscriber loop: it receives pub/sub messages until ctx is done,
// reconnecting with backoff. After any connection error it tells all sockets to
// resync once the subscriptions are re-established (messages published while
// disconnected are lost).
func (h *Hub) Run(ctx context.Context) {
	backoff := 100 * time.Millisecond
	for ctx.Err() == nil && !h.isClosed() {
		msg, err := h.ps.ReceiveTimeout(ctx, h.cfg.ReceiveTimeout)
		if err != nil {
			// Shutdown closes the subscription on purpose: that is terminal, not an error.
			if ctx.Err() != nil || h.isClosed() || errors.Is(err, redis.ErrClosed) {
				break
			}
			var ne net.Error
			if errors.As(err, &ne) && ne.Timeout() {
				pctx, cancel := context.WithTimeout(ctx, h.cfg.SubscribeTimeout)
				_ = h.ps.Ping(pctx) // a dead connection surfaces on the next receive
				cancel()
				continue
			}
			h.cfg.Log.Warn("seat feed subscriber error; reconnecting", "error", err.Error())
			h.mu.Lock()
			h.resyncWanted = true
			h.mu.Unlock()
			h.broadcastResync()
			sleep := backoff + time.Duration(rand.Int64N(int64(backoff)/2+1))
			select {
			case <-ctx.Done():
			case <-time.After(sleep):
			}
			backoff = min(backoff*2, 5*time.Second)
			continue
		}
		backoff = 100 * time.Millisecond
		switch m := msg.(type) {
		case *redis.Message:
			if show, ok := showFromChannel(m.Channel); ok {
				h.dispatch(show, []byte(m.Payload))
			}
		case *redis.Subscription:
			if m.Kind != "subscribe" {
				continue
			}
			h.mu.Lock()
			fire := h.resyncWanted && m.Count >= len(h.shows)
			if fire {
				h.resyncWanted = false
			}
			h.mu.Unlock()
			if fire {
				h.broadcastResync()
			}
		}
	}
}

func (h *Hub) isClosed() bool {
	h.mu.RLock()
	defer h.mu.RUnlock()
	return h.closed
}

// Shutdown closes every socket with 1001 (going away), waits for their
// goroutines (bounded by ctx) and closes the subscription. Marking the hub
// closed comes first, so Run treats the later pub/sub close as terminal instead
// of a connection error to retry (no warn noise, no resync broadcast). Hijacked
// sockets are invisible to http.Server.Shutdown, so main must call this itself.
func (h *Hub) Shutdown(ctx context.Context) {
	h.mu.Lock()
	h.closed = true
	for _, set := range h.shows {
		for c := range set {
			c.kick(websocket.StatusGoingAway, "server shutting down")
		}
	}
	h.mu.Unlock()
	done := make(chan struct{})
	go func() { h.wg.Wait(); close(done) }()
	select {
	case <-done:
	case <-ctx.Done():
	}
	_ = h.ps.Close()
}

// serve runs one client until it is kicked, its socket fails or ctx ends. It
// owns every write and the keepalive. The caller has registered c.
func (h *Hub) serve(ctx context.Context, c *client, s sink) {
	defer h.unregister(c)
	// A kick aborts a write that is stuck on a peer that is not reading.
	wbase, wcancel := context.WithCancel(ctx)
	defer wcancel()
	go func() {
		select {
		case <-c.done:
			wcancel()
		case <-wbase.Done():
		}
	}()
	pingErr := make(chan struct{})
	go func() {
		t := time.NewTicker(h.cfg.PingInterval)
		defer t.Stop()
		for {
			select {
			case <-ctx.Done():
				return
			case <-c.done:
				return
			case <-t.C:
				pctx, cancel := context.WithTimeout(ctx, h.cfg.PongTimeout)
				err := s.Ping(pctx)
				cancel()
				if err != nil {
					close(pingErr)
					return
				}
			}
		}
	}()
	for {
		select {
		case <-ctx.Done(): // peer closed or read side failed
			_ = s.Close(websocket.StatusNormalClosure, "")
			return
		case <-pingErr:
			_ = s.Close(websocket.StatusGoingAway, "keepalive failed")
			return
		case <-c.done:
			_ = s.Close(c.code, c.reason)
			return
		case p := <-c.send:
			wctx, cancel := context.WithTimeout(wbase, h.cfg.WriteTimeout)
			err := s.Write(wctx, p)
			cancel()
			if err != nil {
				if c.kicked() {
					_ = s.Close(c.code, c.reason)
				} else {
					_ = s.Close(websocket.StatusInternalError, "write failed")
				}
				return
			}
		}
	}
}
