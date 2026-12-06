// Package feed is the live seat map: a snapshot endpoint and a WebSocket feed
// of seat state changes (RFC 0001 section 9).
//
// The feed is a DISPLAY AID. No hold, reserve, confirm or release decision ever
// reads it (project-rules.md invariant 1: Postgres is the authority, Redis holds an
// optimization). Publishing therefore can never fail or delay the operation
// that triggered it: Publish only enqueues onto a bounded in-memory queue and a
// background worker does the Redis round trip.
//
// Versions. Every change gets feedVersion = INCR feedver:{S}, published with the
// change on channel feed:{S} by one Lua script, so a show's versions reach
// subscribers strictly increasing. A client applies the snapshot, then only
// messages with version > snapshot.feedVersion, and re-fetches the snapshot on
// any version that is not exactly last+1 (gap, duplicate or DECREASE). If Redis
// loses its data feedver restarts from 1: that shows as a decrease or gap and
// triggers the same re-fetch. When this service drops or fails to publish a
// change it publishes an explicit resync message (state RESYNC) so clients
// re-fetch instead of silently showing a stale seat.
//
// Known limits: a HELD seat whose hold simply times out in Redis (no code path
// runs) produces no message, and neither does a generation bump (Redis restart,
// failover or restore invalidating every old hold): nothing is published for
// either, so clients must refetch the snapshot periodically. HELD messages and
// snapshot entries carry expiresAt so clients can age them out locally.
package feed

import (
	"context"
	_ "embed"
	"expvar"
	"log/slog"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/redis/go-redis/v9"
)

//go:embed scripts/publish.lua
var publishLua string

// Seat states as shown to clients.
const (
	StateAvailable = "AVAILABLE"
	StateHeld      = "HELD"
	StateReserved  = "RESERVED"
	StateConfirmed = "CONFIRMED"
	// StateResync is only used inside the publish script: it asks clients to
	// re-fetch the snapshot.
	StateResync = "RESYNC"
)

func versionKey(showID string) string { return "feedver:{" + showID + "}" }
func channelKey(showID string) string { return "feed:{" + showID + "}" }

// Change is one seat's new state.
type Change struct {
	SeatID string
	State  string
	// ExpiresAt is only set for HELD (RFC 3339), so clients can age it out.
	ExpiresAt string
}

// Changes builds a list of changes with one state.
func Changes(state string, seatIDs ...string) []Change {
	out := make([]Change, len(seatIDs))
	for i, s := range seatIDs {
		out[i] = Change{SeatID: s, State: state}
	}
	return out
}

// Message is the wire format of one feed message.
type Message struct {
	FeedVersion int64  `json:"feedVersion"`
	SeatID      string `json:"seatId,omitempty"`
	State       string `json:"state,omitempty"`
	ExpiresAt   string `json:"expiresAt,omitempty"`
	Resync      bool   `json:"resync,omitempty"`
}

// PublisherConfig tunes a Publisher.
type PublisherConfig struct {
	Shards  int           // parallel workers; ordering is kept per (show, seat). Default 4.
	Queue   int           // per-shard queue length. Default 4096.
	Batch   int           // changes per script call. Default 128.
	Timeout time.Duration // per Redis call. Default 500ms.
	// ShutdownFlush bounds the best-effort flush of queued changes after Run's
	// ctx is cancelled (all workers together). Default 2s.
	ShutdownFlush time.Duration
	Log           *slog.Logger
}

type item struct {
	show string
	ch   Change
}

// Publisher sends changes to Redis in the background. A nil *Publisher is a
// valid no-op.
type Publisher struct {
	rdb    *redis.Client
	script *redis.Script
	cfg    PublisherConfig
	shards []chan item

	mu     sync.Mutex
	resync map[string]struct{} // shows that need an explicit RESYNC message

	dropped  atomic.Int64
	lastWarn atomic.Int64 // unix nanos, rate limits the failure log
}

// NewPublisher builds a Publisher; call Run to start its workers.
func NewPublisher(rdb *redis.Client, cfg PublisherConfig) *Publisher {
	if cfg.Shards <= 0 {
		cfg.Shards = 4
	}
	if cfg.Queue <= 0 {
		cfg.Queue = 4096
	}
	if cfg.Batch <= 0 {
		cfg.Batch = 128
	}
	if cfg.Timeout <= 0 {
		cfg.Timeout = 500 * time.Millisecond
	}
	if cfg.ShutdownFlush <= 0 {
		cfg.ShutdownFlush = 2 * time.Second
	}
	if cfg.Log == nil {
		cfg.Log = slog.Default()
	}
	p := &Publisher{rdb: rdb, script: redis.NewScript(publishLua), cfg: cfg, resync: map[string]struct{}{}}
	for i := 0; i < cfg.Shards; i++ {
		p.shards = append(p.shards, make(chan item, cfg.Queue))
	}
	return p
}

// Publish enqueues the changes. It never blocks and never fails: when the queue
// is full the change is dropped and the show is flagged for a resync message.
func (p *Publisher) Publish(showID string, changes ...Change) {
	if p == nil || showID == "" || strings.ContainsAny(showID, "{}") {
		return
	}
	for _, c := range changes {
		if c.SeatID == "" {
			continue
		}
		select {
		case p.shards[shardOf(showID, c.SeatID, len(p.shards))] <- item{show: showID, ch: c}:
		default:
			p.dropped.Add(1)
			totalDropped.Add(1)
			p.markResync(showID)
		}
	}
}

// FNV-1a 32-bit constants (hash/fnv), inlined so Publish allocates nothing.
const (
	fnvOffset32 = 2166136261
	fnvPrime32  = 16777619
)

// shardOf is FNV-1a over showID, a zero byte and seatID, modulo n. The same
// (show, seat) always maps to the same shard, which keeps per-seat order.
func shardOf(showID, seatID string, n int) int {
	h := uint32(fnvOffset32)
	for i := 0; i < len(showID); i++ {
		h = (h ^ uint32(showID[i])) * fnvPrime32
	}
	h *= fnvPrime32 // the zero separator byte: xor 0 is a no-op
	for i := 0; i < len(seatID); i++ {
		h = (h ^ uint32(seatID[i])) * fnvPrime32
	}
	return int(h % uint32(n))
}

// totalDropped counts changes dropped by every Publisher in the process; it is
// exported as the expvar "seat_feed_dropped_total" (served by expvar.Handler
// wherever a service chooses to mount it).
var totalDropped atomic.Int64

func init() {
	expvar.Publish("seat_feed_dropped_total", expvar.Func(func() any { return totalDropped.Load() }))
}

// DroppedTotal is the process-wide number of feed changes dropped because a
// publisher queue was full (every drop also triggers a client resync).
func DroppedTotal() int64 { return totalDropped.Load() }

// Resync asks every client of the show to re-fetch the snapshot (show
// cancelled or changed, holds invalidated, Redis repaired).
func (p *Publisher) Resync(showID string) {
	if p == nil || showID == "" || strings.ContainsAny(showID, "{}") {
		return
	}
	p.markResync(showID)
}

// Dropped is the number of changes dropped because a queue was full.
func (p *Publisher) Dropped() int64 {
	if p == nil {
		return 0
	}
	return p.dropped.Load()
}

func (p *Publisher) markResync(show string) {
	p.mu.Lock()
	p.resync[show] = struct{}{}
	p.mu.Unlock()
}

// Run starts the workers and blocks until ctx is done; queued changes are
// flushed (best effort) before it returns.
func (p *Publisher) Run(ctx context.Context) {
	if p == nil {
		return
	}
	var wg sync.WaitGroup
	// One deadline for the whole shutdown flush, however many workers and
	// batches are queued and however slow Redis is.
	var flushBy atomic.Int64
	stop := context.AfterFunc(ctx, func() { flushBy.Store(time.Now().Add(p.cfg.ShutdownFlush).UnixNano()) })
	defer stop()
	for _, ch := range p.shards {
		wg.Add(1)
		go func() { defer wg.Done(); p.worker(ctx, ch, &flushBy) }()
	}
	wg.Add(1)
	go func() { defer wg.Done(); p.resyncLoop(ctx) }()
	wg.Wait()
}

func (p *Publisher) worker(ctx context.Context, ch chan item, flushBy *atomic.Int64) {
	batch := make([]item, 0, p.cfg.Batch)
	for {
		select {
		case it := <-ch:
			batch = append(batch[:0], it)
		case <-ctx.Done():
			for { // flush what is queued, then stop
				batch = batch[:0]
			flushAll:
				for len(batch) < p.cfg.Batch {
					select {
					case it := <-ch:
						batch = append(batch, it)
					default:
						break flushAll
					}
				}
				if len(batch) == 0 {
					return
				}
				if by := flushBy.Load(); by != 0 && time.Now().UnixNano() > by {
					// Out of shutdown time: the rest is lost; clients resync on reconnect anyway.
					lost := int64(len(batch) + len(ch))
					p.dropped.Add(lost)
					totalDropped.Add(lost)
					p.cfg.Log.Warn("seat feed queue not fully flushed at shutdown", "lost", lost)
					return
				}
				p.flush(batch)
			}
		}
	drain:
		for len(batch) < p.cfg.Batch {
			select {
			case it := <-ch:
				batch = append(batch, it)
			default:
				break drain
			}
		}
		p.flush(batch)
	}
}

// flush publishes a batch, one script call per show, preserving order.
func (p *Publisher) flush(batch []item) {
	var order []string
	byShow := map[string][]Change{}
	for _, it := range batch {
		if _, ok := byShow[it.show]; !ok {
			order = append(order, it.show)
		}
		byShow[it.show] = append(byShow[it.show], it.ch)
	}
	for _, show := range order {
		args := make([]any, 0, 3*len(byShow[show]))
		for _, c := range byShow[show] {
			args = append(args, c.SeatID, c.State, c.ExpiresAt)
		}
		if err := p.call(show, args); err != nil {
			p.warn("seat feed publish failed; clients will be told to resync", show, err)
			p.markResync(show)
		}
	}
}

func (p *Publisher) call(show string, args []any) error {
	// Detached from any request: the operation that caused the change is done.
	ctx, cancel := context.WithTimeout(context.Background(), p.cfg.Timeout)
	defer cancel()
	return p.script.Run(ctx, p.rdb, []string{versionKey(show), channelKey(show)}, args...).Err()
}

func (p *Publisher) warn(msg, show string, err error) {
	now := time.Now().UnixNano()
	last := p.lastWarn.Load()
	if now-last < int64(5*time.Second) || !p.lastWarn.CompareAndSwap(last, now) {
		return
	}
	p.cfg.Log.Warn(msg, "showId", show, "error", err.Error(), "dropped", p.dropped.Load())
}

func (p *Publisher) resyncLoop(ctx context.Context) {
	t := time.NewTicker(500 * time.Millisecond)
	defer t.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-t.C:
		}
		p.mu.Lock()
		shows := make([]string, 0, len(p.resync))
		for s := range p.resync {
			shows = append(shows, s)
		}
		p.resync = map[string]struct{}{}
		p.mu.Unlock()
		for _, s := range shows {
			if err := p.call(s, []any{"", StateResync, ""}); err != nil {
				p.warn("seat feed resync publish failed; will retry", s, err)
				p.markResync(s)
			}
		}
	}
}
