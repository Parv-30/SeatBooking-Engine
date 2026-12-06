//go:build integration

package feed_test

// Scenario tests on the REAL stack: Postgres, Redis, the hold and reserve
// services, two feed "replicas" (own Publisher + Hub + HTTP server each) and
// real WebSockets. Run serially: go test -tags integration -race -p 1 ./internal/feed

import (
	"bytes"
	"context"
	"crypto/rand"
	"crypto/rsa"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"log/slog"
	"math/big"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/golang-jwt/jwt/v5"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/redis/go-redis/v9"

	"seatflow/libs/platform/authn"
	"seatflow/services/seat/internal/api"
	"seatflow/services/seat/internal/db/dbtest"
	"seatflow/services/seat/internal/feed"
	"seatflow/services/seat/internal/generation"
	"seatflow/services/seat/internal/hold"
	"seatflow/services/seat/internal/layout"
	"seatflow/services/seat/internal/outbox"
	"seatflow/services/seat/internal/redisgate"
	"seatflow/services/seat/internal/redisgate/redistest"
	"seatflow/services/seat/internal/reserve"
)

const (
	issuer   = "http://kc.test/realms/seatflow"
	audience = "seatflow-api"
	kid      = "k1"
	showVer  = 3
)

func quiet() *slog.Logger { return slog.New(slog.NewTextHandler(io.Discard, nil)) }

var (
	keyOnce sync.Once
	rsaKey  *rsa.PrivateKey
)

type jwtEnv struct {
	verifier *authn.Verifier
	key      *rsa.PrivateKey
}

func newJWTEnv(t testing.TB) *jwtEnv {
	t.Helper()
	keyOnce.Do(func() {
		k, err := rsa.GenerateKey(rand.Reader, 2048)
		if err != nil {
			panic(err)
		}
		rsaKey = k
	})
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_ = json.NewEncoder(w).Encode(map[string]any{"keys": []map[string]string{{
			"kty": "RSA", "kid": kid, "alg": "RS256", "use": "sig",
			"n": base64.RawURLEncoding.EncodeToString(rsaKey.PublicKey.N.Bytes()),
			"e": base64.RawURLEncoding.EncodeToString(big.NewInt(int64(rsaKey.PublicKey.E)).Bytes()),
		}}})
	}))
	t.Cleanup(srv.Close)
	v, err := authn.New(authn.Config{Issuer: issuer, JWKSURL: srv.URL, Audience: audience, JWKSRefresh: time.Hour})
	if err != nil {
		t.Fatal(err)
	}
	return &jwtEnv{verifier: v, key: rsaKey}
}

func (e *jwtEnv) token(t testing.TB, sub string, roles ...string) string {
	t.Helper()
	if len(roles) == 0 {
		roles = []string{"customer"}
	}
	c := jwt.MapClaims{"iss": issuer, "aud": []string{audience}, "sub": sub, "exp": time.Now().Add(time.Hour).Unix(),
		"realm_access": map[string]any{"roles": roles}}
	tok := jwt.NewWithClaims(jwt.SigningMethodRS256, c)
	tok.Header["kid"] = kid
	s, err := tok.SignedString(e.key)
	if err != nil {
		t.Fatal(err)
	}
	return s
}

// replica is one Seat Service instance's feed + hold + reserve wiring.
type replica struct {
	pub    *feed.Publisher
	hub    *feed.Hub
	srv    *httptest.Server
	hold   *hold.Service
	resv   *reserve.Service
	cancel context.CancelFunc
	wg     sync.WaitGroup
}

type stack struct {
	t     *testing.T
	pool  *pgxpool.Pool
	rdb   *redis.Client
	gate  *redisgate.Gate
	gen   *generation.Manager
	env   *jwtEnv
	show  string
	seats []string
	a, b  *replica
}

func newStack(t *testing.T, hubCfg feed.HubConfig) *stack {
	t.Helper()
	s := &stack{t: t, pool: dbtest.Pool(t), rdb: redistest.Client(t), env: newJWTEnv(t)}
	s.gate = redisgate.New(s.rdb)
	s.show = redistest.ShowID(t, s.rdb)
	s.gen = generation.New(s.pool, s.rdb, quiet(), generation.Config{})
	if err := s.gen.Check(context.Background()); err != nil || !s.gen.Ready() {
		t.Fatalf("generation not ready: %v", err)
	}
	s.seats = layout.GenerateSeatIDs(20, 10)
	store := layout.New(s.pool)
	tx, err := s.pool.Begin(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	if err := store.Upsert(context.Background(), tx, layout.ShowSnapshot{ShowID: s.show, ShowVersion: showVer,
		Status: layout.StatusOpen, LayoutVersion: 1, SeatIDs: s.seats}); err != nil {
		t.Fatal(err)
	}
	if err := tx.Commit(context.Background()); err != nil {
		t.Fatal(err)
	}
	if err := s.gate.LoadLayout(context.Background(), s.show, s.seats); err != nil {
		t.Fatal(err)
	}
	s.a, s.b = s.newReplica(hubCfg, s.rdb), s.newReplica(hubCfg, s.rdb)
	return s
}

// newReplica builds one replica whose feed publisher uses pubRDB (a dead client
// simulates a broken feed).
func (s *stack) newReplica(hubCfg feed.HubConfig, pubRDB *redis.Client) *replica {
	t := s.t
	r := &replica{}
	ctx, cancel := context.WithCancel(context.Background())
	r.cancel = cancel
	hubCfg.Log = quiet()
	r.pub = feed.NewPublisher(pubRDB, feed.PublisherConfig{Log: quiet()})
	r.hub = feed.NewHub(s.rdb, hubCfg)
	r.wg.Add(2)
	go func() { defer r.wg.Done(); r.pub.Run(ctx) }()
	go func() { defer r.wg.Done(); r.hub.Run(ctx) }()

	store := layout.New(s.pool)
	r.hold = hold.NewService(hold.Config{MaxSeats: 6, HoldTTL: 5 * time.Minute, ConcurrencyPerShow: 512}, hold.Deps{
		Gate: s.gate, Shows: hold.LayoutShows{Store: store, Gate: s.gate}, Gen: s.gen,
		Revocations: hold.NewRedisRevocations(s.rdb), Idem: hold.NewRedisIdem(s.rdb), Feed: r.pub, Log: quiet(),
	})
	var err error
	r.resv, err = reserve.NewService(reserve.Config{HardCap: 15 * time.Minute, ReservingTTL: 10 * time.Second}, reserve.Deps{
		Pool: s.pool, Gate: s.gate, Gen: s.gen, Outbox: outbox.New(), Feed: r.pub, Log: quiet(),
	})
	if err != nil {
		t.Fatal(err)
	}
	h := api.New(api.Deps{Log: quiet(), Auth: s.env.verifier,
		Hold: hold.NewHandlers(r.hold, nil), Reserve: reserve.NewHandlers(r.resv),
		Feed: &feed.Handlers{
			Snap: &feed.Snapshotter{Shows: store, Keys: s.gate, RDB: s.rdb, Pool: s.pool},
			Hub:  r.hub, Shows: store, Verifier: s.env.verifier,
		}})
	r.srv = httptest.NewServer(h)
	t.Cleanup(func() {
		r.srv.CloseClientConnections()
		sctx, c := context.WithTimeout(context.Background(), 3*time.Second)
		r.hub.Shutdown(sctx)
		c()
		r.srv.Close()
		cancel()
		r.wg.Wait()
	})
	return r
}

type holdResp struct {
	HoldID  string `json:"holdId"`
	Fencing struct {
		Generation int64 `json:"generation"`
		Counter    int64 `json:"counter"`
	} `json:"fencing"`
}

// doHold holds seats through a replica's HTTP API.
func (s *stack) doHold(r *replica, user string, seats ...string) holdResp {
	s.t.Helper()
	body, _ := json.Marshal(map[string]any{"seatIds": seats, "showVersion": showVer})
	req, _ := http.NewRequest("POST", r.srv.URL+"/v1/shows/"+s.show+"/holds", bytes.NewReader(body))
	req.Header.Set("Authorization", "Bearer "+s.env.token(s.t, user))
	req.Header.Set("Idempotency-Key", uuid.NewString())
	req.Header.Set("Content-Type", "application/json")
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		s.t.Fatal(err)
	}
	defer resp.Body.Close()
	raw, _ := io.ReadAll(resp.Body)
	if resp.StatusCode != 201 {
		s.t.Fatalf("hold %v: %d %s", seats, resp.StatusCode, raw)
	}
	var hr holdResp
	if err := json.Unmarshal(raw, &hr); err != nil {
		s.t.Fatal(err)
	}
	return hr
}

func (s *stack) doRelease(r *replica, user, holdID string) {
	s.t.Helper()
	req, _ := http.NewRequest("DELETE", r.srv.URL+"/v1/shows/"+s.show+"/holds/"+holdID, nil)
	req.Header.Set("Authorization", "Bearer "+s.env.token(s.t, user))
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		s.t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != 204 && resp.StatusCode != 200 {
		s.t.Fatalf("release: %d", resp.StatusCode)
	}
}

func (s *stack) reserveHold(r *replica, user string, h holdResp) (string, reserve.Result) {
	s.t.Helper()
	bk := "bk-" + uuid.NewString()[:8]
	res, err := r.resv.Reserve(context.Background(), reserve.Request{BookingID: bk, ShowID: s.show, HoldID: h.HoldID, UserID: user,
		ShowVersion: showVer, Fencing: reserve.Fencing{Generation: h.Fencing.Generation, Counter: h.Fencing.Counter},
		Deadline: time.Now().Add(10 * time.Minute)})
	if err != nil {
		s.t.Fatalf("reserve: %v", err)
	}
	return bk, res
}

func (s *stack) snapshot(r *replica, user string) feed.Snapshot {
	s.t.Helper()
	req, _ := http.NewRequest("GET", r.srv.URL+"/v1/shows/"+s.show+"/seats", nil)
	req.Header.Set("Authorization", "Bearer "+s.env.token(s.t, user))
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		s.t.Fatal(err)
	}
	defer resp.Body.Close()
	raw, _ := io.ReadAll(resp.Body)
	if resp.StatusCode != 200 {
		s.t.Fatalf("snapshot: %d %s", resp.StatusCode, raw)
	}
	var snap feed.Snapshot
	if err := json.Unmarshal(raw, &snap); err != nil {
		s.t.Fatal(err)
	}
	return snap
}

func states(snap feed.Snapshot) map[string]string {
	m := map[string]string{}
	for _, v := range snap.Seats {
		m[v.SeatID] = v.State
	}
	return m
}

// wsClient is a connected feed socket that collects messages.
type wsClient struct {
	conn *websocket.Conn
	mu   sync.Mutex
	got  []feed.Message
	err  error // why the read loop ended
	done chan struct{}
}

func (s *stack) connect(r *replica, user string) *wsClient {
	s.t.Helper()
	url := "ws" + strings.TrimPrefix(r.srv.URL, "http") + "/v1/shows/" + s.show + "/feed"
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	conn, resp, err := websocket.Dial(ctx, url, &websocket.DialOptions{
		Subprotocols: []string{feed.Subprotocol, "bearer." + s.env.token(s.t, user)}})
	if err != nil {
		code := 0
		if resp != nil {
			code = resp.StatusCode
		}
		s.t.Fatalf("dial: %v (status %d)", err, code)
	}
	if conn.Subprotocol() != feed.Subprotocol {
		s.t.Fatalf("negotiated subprotocol %q (must never echo the token)", conn.Subprotocol())
	}
	c := &wsClient{conn: conn, done: make(chan struct{})}
	go func() {
		defer close(c.done)
		for {
			_, p, err := conn.Read(context.Background())
			if err != nil {
				c.mu.Lock()
				c.err = err
				c.mu.Unlock()
				return
			}
			var m feed.Message
			if json.Unmarshal(p, &m) == nil {
				c.mu.Lock()
				c.got = append(c.got, m)
				c.mu.Unlock()
			}
		}
	}()
	s.t.Cleanup(func() { _ = conn.CloseNow() })
	return c
}

func (c *wsClient) messages() []feed.Message {
	c.mu.Lock()
	defer c.mu.Unlock()
	return append([]feed.Message(nil), c.got...)
}

func (c *wsClient) waitFor(t *testing.T, what string, cond func([]feed.Message) bool) []feed.Message {
	t.Helper()
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		if m := c.messages(); cond(m) {
			return m
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatalf("timed out waiting for %s; got %+v", what, c.messages())
	return nil
}

func has(msgs []feed.Message, seat, state string) bool {
	for _, m := range msgs {
		if m.SeatID == seat && m.State == state {
			return true
		}
	}
	return false
}

func waitSubscribed(t *testing.T, rdb *redis.Client, show string, n int64) {
	t.Helper()
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		m, _ := rdb.PubSubNumSub(context.Background(), "feed:{"+show+"}").Result()
		if m["feed:{"+show+"}"] >= n {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatalf("no subscription on feed:{%s}", show)
}

func TestSnapshotReflectsHoldReservationAndConfirmation(t *testing.T) {
	s := newStack(t, feed.HubConfig{})
	s.hold0(t)
}

// hold0 is split out so the scenario reads top to bottom.
func (s *stack) hold0(t *testing.T) {
	empty := s.snapshot(s.a, "viewer")
	if empty.ShowVersion != showVer || len(empty.Seats) != 20 {
		t.Fatalf("empty snapshot: %+v", empty)
	}
	for _, v := range empty.Seats {
		if v.State != feed.StateAvailable {
			t.Fatalf("fresh show must be all AVAILABLE, got %+v", v)
		}
	}
	s0, s1, s2 := s.seats[0], s.seats[1], s.seats[2]
	s.doHold(s.a, "u-held", s0)
	h2 := s.doHold(s.a, "u-reserved", s1)
	h3 := s.doHold(s.a, "u-confirmed", s2)
	_, _ = s.reserveHold(s.a, "u-reserved", h2)
	bk3, res3 := s.reserveHold(s.a, "u-confirmed", h3)
	if _, err := s.a.resv.Confirm(context.Background(), bk3, res3.Seats); err != nil {
		t.Fatal(err)
	}
	snap := s.snapshot(s.b, "viewer") // any replica sees the same truth
	st := states(snap)
	if st[s0] != feed.StateHeld || st[s1] != feed.StateReserved || st[s2] != feed.StateConfirmed {
		t.Fatalf("held/reserved/confirmed = %s/%s/%s", st[s0], st[s1], st[s2])
	}
	if st[s.seats[3]] != feed.StateAvailable {
		t.Fatalf("untouched seat: %s", st[s.seats[3]])
	}
	var heldView feed.SeatView
	for _, v := range snap.Seats {
		if v.SeatID == s0 {
			heldView = v
		}
	}
	if heldView.ExpiresAt == "" {
		t.Fatal("a HELD seat must carry expiresAt so clients can age it out")
	}
	if snap.FeedVersion < 1 {
		t.Fatalf("feedVersion %d: changes must have advanced it", snap.FeedVersion)
	}
}

func TestSnapshotPostgresOverridesStaleRedis(t *testing.T) {
	s := newStack(t, feed.HubConfig{})
	ctx := context.Background()
	stale, confirmed, pending := s.seats[5], s.seats[6], s.seats[7]
	// Redis says "owned by a booking" for a seat Postgres does not own: stale marker.
	if err := s.gate.MarkOwned(ctx, s.show, []redisgate.OwnerMark{{SeatID: stale, BookingID: "ghost", TTL: time.Minute}}); err != nil {
		t.Fatal(err)
	}
	// Postgres owns two seats Redis knows nothing about / thinks are merely held.
	ins := func(seat, booking, status string) {
		if _, err := s.pool.Exec(ctx, `INSERT INTO seat_booking (show_id, seat_id, booking_id, ownership_version, status, reserved_until)
			VALUES ($1,$2,$3,nextval('ownership_seq'),$4, CASE WHEN $4='CONFIRMED' THEN 'infinity'::timestamptz ELSE now() + interval '10 minutes' END)`,
			s.show, seat, booking, status); err != nil {
			t.Fatal(err)
		}
	}
	ins(confirmed, "bk-c", "CONFIRMED")
	ins(pending, "bk-p", "PENDING_PAYMENT")
	// Redis shows `pending` as merely HELD by someone.
	s.doHold(s.a, "someone", pending)
	st := states(s.snapshot(s.a, "viewer"))
	if st[stale] != feed.StateAvailable {
		t.Fatalf("stale Redis owner marker must not show the seat as taken, got %s", st[stale])
	}
	if st[confirmed] != feed.StateConfirmed {
		t.Fatalf("Postgres CONFIRMED must win over an empty Redis key, got %s", st[confirmed])
	}
	if st[pending] != feed.StateReserved {
		t.Fatalf("Postgres PENDING_PAYMENT must win over Redis HELD, got %s", st[pending])
	}
}

func TestTwoReplicasBothDeliverAHoldMadeThroughTheOther(t *testing.T) {
	s := newStack(t, feed.HubConfig{})
	onA, onB := s.connect(s.a, "watcher-a"), s.connect(s.b, "watcher-b")
	waitSubscribed(t, s.rdb, s.show, 2)

	seat := s.seats[4]
	h := s.doHold(s.a, "holder", seat) // made through replica A
	for name, c := range map[string]*wsClient{"replica A socket": onA, "replica B socket": onB} {
		msgs := c.waitFor(t, name+" to see HELD", func(m []feed.Message) bool { return has(m, seat, feed.StateHeld) })
		for _, m := range msgs {
			if m.SeatID == seat && m.ExpiresAt == "" {
				t.Fatalf("%s: HELD message without expiresAt", name)
			}
		}
	}
	// And a hold made through B reaches A's socket.
	seat2 := s.seats[9]
	h2 := s.doHold(s.b, "holder2", seat2)
	onA.waitFor(t, "A to see B's hold", func(m []feed.Message) bool { return has(m, seat2, feed.StateHeld) })

	// Release, reserve, confirm: every state change is visible on both.
	s.doRelease(s.a, "holder", h.HoldID)
	onB.waitFor(t, "release", func(m []feed.Message) bool { return has(m, seat, feed.StateAvailable) })
	bk, res := s.reserveHold(s.b, "holder2", h2)
	onA.waitFor(t, "reserve", func(m []feed.Message) bool { return has(m, seat2, feed.StateReserved) })
	if _, err := s.b.resv.Confirm(context.Background(), bk, res.Seats); err != nil {
		t.Fatal(err)
	}
	onA.waitFor(t, "confirm", func(m []feed.Message) bool { return has(m, seat2, feed.StateConfirmed) })
	if _, err := s.b.resv.Release(context.Background(), bk, res.Seats, reserve.ReasonCancelled); err != nil {
		t.Fatal(err)
	}
	onB.waitFor(t, "cancel", func(m []feed.Message) bool {
		n := 0
		for _, x := range m {
			if x.SeatID == seat2 && x.State == feed.StateAvailable {
				n++
			}
		}
		return n == 1
	})

	// Versions on each socket are strictly increasing, and consecutive: nothing
	// was published to this show by anyone else.
	for name, c := range map[string]*wsClient{"A": onA, "B": onB} {
		m := c.messages()
		for i := 1; i < len(m); i++ {
			if m[i].FeedVersion <= m[i-1].FeedVersion {
				t.Fatalf("socket %s: version did not increase: %+v", name, m)
			}
			if m[i].FeedVersion != m[i-1].FeedVersion+1 {
				t.Fatalf("socket %s: version gap %d -> %d", name, m[i-1].FeedVersion, m[i].FeedVersion)
			}
		}
	}
	// A snapshot taken now has the version of the last message, so a client that
	// applies only newer messages is exactly current.
	last := onA.messages()
	if snap := s.snapshot(s.a, "viewer"); snap.FeedVersion != last[len(last)-1].FeedVersion {
		t.Fatalf("snapshot feedVersion %d, last message %d", snap.FeedVersion, last[len(last)-1].FeedVersion)
	}
}

func TestConcurrentHoldsGetStrictlyIncreasingVersions(t *testing.T) {
	s := newStack(t, feed.HubConfig{})
	c := s.connect(s.b, "watcher")
	waitSubscribed(t, s.rdb, s.show, 1)
	var wg sync.WaitGroup
	for i := 0; i < 12; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			r := s.a
			if i%2 == 1 {
				r = s.b
			}
			s.doHold(r, fmt.Sprintf("racer-%d", i), s.seats[i])
		}()
	}
	wg.Wait()
	msgs := c.waitFor(t, "12 hold messages", func(m []feed.Message) bool { return len(m) >= 12 })
	for i := 1; i < len(msgs); i++ {
		if msgs[i].FeedVersion != msgs[i-1].FeedVersion+1 {
			t.Fatalf("not strictly consecutive at %d: %d -> %d", i, msgs[i-1].FeedVersion, msgs[i].FeedVersion)
		}
	}
}

func TestFeedFailureNeverFailsOrDelaysAHold(t *testing.T) {
	s := newStack(t, feed.HubConfig{})
	dead := redis.NewClient(&redis.Options{Addr: "127.0.0.1:1", DialTimeout: 200 * time.Millisecond, MaxRetries: -1})
	t.Cleanup(func() { dead.Close() })
	broken := s.newReplica(feed.HubConfig{}, dead) // its publisher cannot reach Redis
	start := time.Now()
	h := s.doHold(broken, "holder", s.seats[0])
	if d := time.Since(start); d > 2*time.Second {
		t.Fatalf("hold took %v with a broken feed", d)
	}
	if st := states(s.snapshot(s.a, "viewer"))[s.seats[0]]; st != feed.StateHeld {
		t.Fatalf("the hold must still exist, snapshot says %s", st)
	}
	bk, res := s.reserveHold(broken, "holder", h)
	if _, err := broken.resv.Confirm(context.Background(), bk, res.Seats); err != nil {
		t.Fatalf("confirm with a broken feed: %v", err)
	}
	if st := states(s.snapshot(s.a, "viewer"))[s.seats[0]]; st != feed.StateConfirmed {
		t.Fatalf("seat state %s", st)
	}
}

func TestWebSocketRequiresValidJWTBeforeUpgrade(t *testing.T) {
	s := newStack(t, feed.HubConfig{})
	url := s.a.srv.URL + "/v1/shows/" + s.show + "/feed"
	get := func(mod func(*http.Request)) *http.Response {
		req, _ := http.NewRequest("GET", url, nil)
		req.Header.Set("Connection", "Upgrade")
		req.Header.Set("Upgrade", "websocket")
		req.Header.Set("Sec-WebSocket-Version", "13")
		req.Header.Set("Sec-WebSocket-Key", "dGhlIHNhbXBsZSBub25jZQ==")
		req.Header.Set("Sec-WebSocket-Protocol", feed.Subprotocol)
		if mod != nil {
			mod(req)
		}
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		resp.Body.Close()
		return resp
	}
	if r := get(nil); r.StatusCode != 401 {
		t.Fatalf("no token: %d, want 401", r.StatusCode)
	}
	if r := get(func(r *http.Request) { r.Header.Set("Authorization", "Bearer not.a.jwt") }); r.StatusCode != 401 {
		t.Fatalf("garbage token: %d, want 401", r.StatusCode)
	}
	if r := get(func(r *http.Request) {
		r.Header.Set("Sec-WebSocket-Protocol", feed.Subprotocol+", bearer.not.a.jwt")
	}); r.StatusCode != 401 {
		t.Fatalf("garbage subprotocol token: %d, want 401", r.StatusCode)
	}
	// A token in the query string is ignored (URLs are logged).
	q := s.env.token(t, "u")
	if r := get(func(r *http.Request) { r.URL, _ = r.URL.Parse(url + "?access_token=" + q) }); r.StatusCode != 401 {
		t.Fatalf("token in the query: %d, want 401", r.StatusCode)
	}
	if r := get(func(r *http.Request) { r.Header.Set("Authorization", "Bearer "+s.env.token(t, "u", "support")) }); r.StatusCode != 403 {
		t.Fatalf("wrong role: %d, want 403", r.StatusCode)
	}
	if r := get(func(r *http.Request) {
		r.URL, _ = r.URL.Parse(s.a.srv.URL + "/v1/shows/no-such-show/feed")
		r.Header.Set("Authorization", "Bearer "+s.env.token(t, "u"))
	}); r.StatusCode != 404 {
		t.Fatalf("unknown show: %d, want 404", r.StatusCode)
	}
	// A valid token in the Authorization header (non-browser clients) upgrades.
	if r := get(func(r *http.Request) { r.Header.Set("Authorization", "Bearer "+s.env.token(t, "u")) }); r.StatusCode != 101 {
		t.Fatalf("valid token: %d, want 101", r.StatusCode)
	}
	if s.a.hub.Sockets() > 1 {
		t.Fatalf("rejected requests must not leave sockets behind, have %d", s.a.hub.Sockets())
	}
	// The snapshot needs a JWT too.
	req, _ := http.NewRequest("GET", s.a.srv.URL+"/v1/shows/"+s.show+"/seats", nil)
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != 401 {
		t.Fatalf("snapshot without token: %d", resp.StatusCode)
	}
}

func TestWebSocketRejectsForeignOriginAndEnforcesLimits(t *testing.T) {
	s := newStack(t, feed.HubConfig{MaxPerUser: 1})
	url := "ws" + strings.TrimPrefix(s.a.srv.URL, "http") + "/v1/shows/" + s.show + "/feed"
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	tok := s.env.token(t, "limited")
	_, resp, err := websocket.Dial(ctx, url, &websocket.DialOptions{
		Subprotocols: []string{feed.Subprotocol, "bearer." + tok},
		HTTPHeader:   http.Header{"Origin": []string{"https://evil.example"}}})
	if err == nil || resp == nil || resp.StatusCode != 403 {
		t.Fatalf("foreign origin must be refused with 403, got err=%v resp=%v", err, resp)
	}
	s.connect(s.a, "limited")
	_, resp, err = websocket.Dial(ctx, url, &websocket.DialOptions{Subprotocols: []string{feed.Subprotocol, "bearer." + tok}})
	if err == nil || resp == nil || resp.StatusCode != 429 {
		t.Fatalf("second socket of one user must get 429, got err=%v resp=%v", err, resp)
	}
}

// A non-browser client may authenticate with the Authorization header alone and
// offer no subprotocol: the socket is accepted and receives the feed.
func TestWebSocketAcceptsAuthorizationHeaderWithoutSubprotocol(t *testing.T) {
	s := newStack(t, feed.HubConfig{})
	url := "ws" + strings.TrimPrefix(s.a.srv.URL, "http") + "/v1/shows/" + s.show + "/feed"
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	conn, _, err := websocket.Dial(ctx, url, &websocket.DialOptions{
		HTTPHeader: http.Header{"Authorization": []string{"Bearer " + s.env.token(t, "cli-client")}}})
	if err != nil {
		t.Fatalf("dial without subprotocol: %v", err)
	}
	defer conn.CloseNow()
	if conn.Subprotocol() != "" {
		t.Fatalf("negotiated %q, want none", conn.Subprotocol())
	}
	waitSubscribed(t, s.rdb, s.show, 1)
	seat := s.seats[5]
	s.doHold(s.b, "holder", seat)
	for {
		_, p, err := conn.Read(ctx)
		if err != nil {
			t.Fatalf("socket closed or failed before the change arrived (a 1002 close was the old behavior): %v", err)
		}
		var m feed.Message
		if json.Unmarshal(p, &m) == nil && m.SeatID == seat && m.State == feed.StateHeld {
			return
		}
	}
}

// A real socket whose client never reads is disconnected by the server (1013
// when the close frame fits through the full TCP buffers, otherwise the
// connection is dropped and the client sees an abnormal close; 1013 is best
// effort), the hub frees the slot, and other clients are unaffected.
func TestRealSlowSocketIsDisconnected(t *testing.T) {
	s := newStack(t, feed.HubConfig{Buffer: 64, WriteTimeout: 500 * time.Millisecond})
	healthy := s.connect(s.a, "healthy") // keeps reading, so it must survive
	healthy.conn.SetReadLimit(1 << 20)   // the flood messages are large
	url := "ws" + strings.TrimPrefix(s.a.srv.URL, "http") + "/v1/shows/" + s.show + "/feed"
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	// A second client that never reads (no Read call at all).
	conn, _, err := websocket.Dial(ctx, url, &websocket.DialOptions{Subprotocols: []string{feed.Subprotocol, "bearer." + s.env.token(t, "stuck")}})
	if err != nil {
		t.Fatal(err)
	}
	defer conn.CloseNow()
	waitSubscribed(t, s.rdb, s.show, 1)
	if got := s.a.hub.Sockets(); got != 2 {
		t.Fatalf("sockets = %d, want 2", got)
	}
	// Flood the show's channel with large messages: far more than loopback TCP
	// buffers plus the hub's 64-message queue can hold.
	big := strings.Repeat("x", 256<<10)
	sent := 0
	for i := 0; i < 1500 && s.a.hub.Sockets() > 1; i++ {
		sent++
		if err := s.rdb.Publish(ctx, "feed:{"+s.show+"}", big).Err(); err != nil {
			t.Fatal(err)
		}
		time.Sleep(time.Millisecond)
	}
	deadline := time.Now().Add(10 * time.Second)
	for s.a.hub.Sockets() > 1 && time.Now().Before(deadline) {
		time.Sleep(20 * time.Millisecond)
	}
	t.Logf("stuck client disconnected after %d messages of %d bytes", sent, len(big))
	if got := s.a.hub.Sockets(); got != 1 {
		t.Fatalf("hub still has %d sockets: the stuck client was not disconnected", got)
	}
	// The client now observes the disconnect: 1013, or an abnormal close.
	var readErr error
	for readErr == nil {
		_, _, readErr = conn.Read(ctx)
	}
	if code := websocket.CloseStatus(readErr); code != websocket.StatusTryAgainLater && code != -1 {
		t.Fatalf("close status %d (%v), want 1013 or an abnormal close", code, readErr)
	}
	// The healthy client is still connected.
	select {
	case <-healthy.done:
		t.Fatal("the healthy client was disconnected too")
	default:
	}
}

func TestShutdownClosesSocketsWithGoingAway(t *testing.T) {
	s := newStack(t, feed.HubConfig{})
	c := s.connect(s.a, "watcher")
	waitSubscribed(t, s.rdb, s.show, 1)
	sctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	s.a.hub.Shutdown(sctx)
	select {
	case <-c.done:
	case <-time.After(5 * time.Second):
		t.Fatal("socket still open after Shutdown")
	}
	c.mu.Lock()
	err := c.err
	c.mu.Unlock()
	if websocket.CloseStatus(err) != websocket.StatusGoingAway {
		t.Fatalf("close status %d (%v), want 1001", websocket.CloseStatus(err), err)
	}
}

func TestExpirySweepIsVisibleOnTheFeed(t *testing.T) {
	s := newStack(t, feed.HubConfig{})
	c := s.connect(s.b, "watcher")
	waitSubscribed(t, s.rdb, s.show, 1)
	seat := s.seats[11]
	h := s.doHold(s.a, "payer", seat)
	_, err := s.a.resv.Reserve(context.Background(), reserve.Request{BookingID: "bk-" + uuid.NewString()[:8], ShowID: s.show,
		HoldID: h.HoldID, UserID: "payer", ShowVersion: showVer,
		Fencing:  reserve.Fencing{Generation: h.Fencing.Generation, Counter: h.Fencing.Counter},
		Deadline: time.Now().Add(1100 * time.Millisecond)})
	if err != nil {
		t.Fatal(err)
	}
	c.waitFor(t, "RESERVED", func(m []feed.Message) bool { return has(m, seat, feed.StateReserved) })
	time.Sleep(1300 * time.Millisecond)
	sw := reserve.NewSweeper(s.a.resv, reserve.SweeperConfig{})
	if res, err := sw.Sweep(context.Background()); err != nil || res.Seats != 1 {
		t.Fatalf("sweep: %+v %v", res, err)
	}
	c.waitFor(t, "AVAILABLE after expiry", func(m []feed.Message) bool { return has(m, seat, feed.StateAvailable) })
	if st := states(s.snapshot(s.a, "viewer"))[seat]; st != feed.StateAvailable {
		t.Fatalf("snapshot after expiry: %s", st)
	}
}
