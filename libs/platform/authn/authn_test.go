package authn

import (
	"crypto/rand"
	"crypto/rsa"
	"encoding/base64"
	"encoding/json"
	"math/big"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/golang-jwt/jwt/v5"
)

const (
	testIss = "http://kc/realms/seatflow"
	testAud = "seatflow-api"
)

type jwksServer struct {
	*httptest.Server
	hits atomic.Int32
	keys atomic.Pointer[map[string]*rsa.PublicKey]
	down atomic.Bool
	hang atomic.Int64 // nanoseconds to stall before answering
}

func newJWKS(t *testing.T, keys map[string]*rsa.PublicKey) *jwksServer {
	t.Helper()
	s := &jwksServer{}
	s.keys.Store(&keys)
	s.Server = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		s.hits.Add(1)
		if d := time.Duration(s.hang.Load()); d > 0 {
			time.Sleep(d)
		}
		if s.down.Load() {
			http.Error(w, "down", http.StatusInternalServerError)
			return
		}
		var out struct {
			Keys []map[string]string `json:"keys"`
		}
		for kid, pub := range *s.keys.Load() {
			out.Keys = append(out.Keys, map[string]string{
				"kty": "RSA", "kid": kid, "alg": "RS256", "use": "sig",
				"n": base64.RawURLEncoding.EncodeToString(pub.N.Bytes()),
				"e": base64.RawURLEncoding.EncodeToString(big.NewInt(int64(pub.E)).Bytes()),
			})
		}
		_ = json.NewEncoder(w).Encode(out)
	}))
	t.Cleanup(s.Close)
	return s
}

func genKey(t *testing.T) *rsa.PrivateKey {
	t.Helper()
	k, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		t.Fatal(err)
	}
	return k
}

func claims(mod func(jwt.MapClaims)) jwt.MapClaims {
	c := jwt.MapClaims{
		"iss": testIss, "aud": []string{testAud, "account"}, "sub": "user-1",
		"exp":          time.Now().Add(time.Hour).Unix(),
		"realm_access": map[string]any{"roles": []string{"customer"}},
	}
	if mod != nil {
		mod(c)
	}
	return c
}

func sign(t *testing.T, key *rsa.PrivateKey, kid string, c jwt.MapClaims) string {
	t.Helper()
	tok := jwt.NewWithClaims(jwt.SigningMethodRS256, c)
	tok.Header["kid"] = kid
	s, err := tok.SignedString(key)
	if err != nil {
		t.Fatal(err)
	}
	return s
}

func setup(t *testing.T) (*Verifier, *rsa.PrivateKey, *jwksServer) {
	t.Helper()
	key := genKey(t)
	js := newJWKS(t, map[string]*rsa.PublicKey{"k1": &key.PublicKey})
	v, err := New(Config{Issuer: testIss, JWKSURL: js.URL, Audience: testAud, JWKSRefresh: time.Hour})
	if err != nil {
		t.Fatal(err)
	}
	return v, key, js
}

func call(v *Verifier, token string, roles ...string) (int, User, bool) {
	var u User
	var found bool
	h := v.Middleware(roles...)(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		u, found = UserFrom(r.Context())
		w.WriteHeader(http.StatusOK)
	}))
	req := httptest.NewRequest("GET", "/", nil)
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	return rec.Code, u, found
}

func TestValidTokenPassesAndUserInContext(t *testing.T) {
	v, key, _ := setup(t)
	code, u, found := call(v, sign(t, key, "k1", claims(nil)))
	if code != 200 || !found || u.ID != "user-1" || len(u.Roles) != 1 || u.Roles[0] != "customer" {
		t.Fatalf("code=%d found=%v user=%+v", code, found, u)
	}
}

func TestRejections(t *testing.T) {
	v, key, _ := setup(t)
	other := genKey(t)
	hs := jwt.NewWithClaims(jwt.SigningMethodHS256, claims(nil))
	hs.Header["kid"] = "k1"
	// HS256 signed using the public key bytes as secret (classic alg confusion)
	hsTok, _ := hs.SignedString(key.PublicKey.N.Bytes())
	none := jwt.NewWithClaims(jwt.SigningMethodNone, claims(nil))
	none.Header["kid"] = "k1"
	noneTok, _ := none.SignedString(jwt.UnsafeAllowNoneSignatureType)

	tests := []struct {
		name  string
		token string
	}{
		{"missing", ""},
		{"expired", sign(t, key, "k1", claims(func(c jwt.MapClaims) { c["exp"] = time.Now().Add(-time.Hour).Unix() }))},
		{"wrong aud", sign(t, key, "k1", claims(func(c jwt.MapClaims) { c["aud"] = []string{"other"} }))},
		{"wrong iss", sign(t, key, "k1", claims(func(c jwt.MapClaims) { c["iss"] = "http://evil" }))},
		{"unsigned alg none", noneTok},
		{"HS256 with public key", hsTok},
		{"wrong signing key", sign(t, other, "k1", claims(nil))},
		{"malformed", "not.a.jwt"},
		{"garbage", "abc"},
	}
	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			if code, _, found := call(v, tc.token); code != 401 || found {
				t.Fatalf("want 401, got %d (found=%v)", code, found)
			}
		})
	}
}

func TestRoles(t *testing.T) {
	v, key, _ := setup(t)
	cust := sign(t, key, "k1", claims(nil))
	adm := sign(t, key, "k1", claims(func(c jwt.MapClaims) {
		c["realm_access"] = map[string]any{"roles": []string{"admin"}}
	}))
	if code, _, _ := call(v, cust, "admin"); code != 403 {
		t.Fatalf("customer on admin route: want 403, got %d", code)
	}
	if code, _, _ := call(v, adm, "admin"); code != 200 {
		t.Fatalf("admin on admin route: want 200, got %d", code)
	}
	if code, _, _ := call(v, cust, "admin", "customer"); code != 200 {
		t.Fatalf("any-of roles: want 200, got %d", code)
	}
	if code, _, _ := call(v, cust); code != 200 {
		t.Fatalf("no role requirement: want 200, got %d", code)
	}
}

func TestNewValidatesConfig(t *testing.T) {
	if _, err := New(Config{}); err == nil {
		t.Fatal("empty config must fail")
	}
}

func warm(t *testing.T, v *Verifier, key *rsa.PrivateKey) {
	t.Helper()
	if code, _, _ := call(v, sign(t, key, "k1", claims(nil))); code != 200 {
		t.Fatalf("warm-up failed: %d", code)
	}
}

func TestForcedRefreshUnknownKid(t *testing.T) {
	v, key, js := setup(t)
	warm(t, v, key)
	rogue := genKey(t)
	base := js.hits.Load()

	// (a) unknown kid: exactly one extra JWKS hit, 401
	if code, _, _ := call(v, sign(t, rogue, "nope", claims(nil))); code != 401 {
		t.Fatalf("want 401, got %d", code)
	}
	if got := js.hits.Load() - base; got != 1 {
		t.Fatalf("want 1 forced refresh, got %d", got)
	}
	// (b) second bad kid inside the rate window: no further hit
	for i := 0; i < 5; i++ {
		if code, _, _ := call(v, sign(t, rogue, "other", claims(nil))); code != 401 {
			t.Fatalf("want 401, got %d", code)
		}
	}
	if got := js.hits.Load() - base; got != 1 {
		t.Fatalf("rate limit violated: %d hits", got)
	}
}

func TestForcedRefreshPicksUpRotatedKey(t *testing.T) { // (c)
	v, key, js := setup(t)
	warm(t, v, key)
	newKey := genKey(t)
	js.keys.Store(&map[string]*rsa.PublicKey{"k2": &newKey.PublicKey})
	base := js.hits.Load()
	if code, _, _ := call(v, sign(t, newKey, "k2", claims(nil))); code != 200 {
		t.Fatalf("want 200 after rotation, got %d", code)
	}
	if got := js.hits.Load() - base; got != 1 {
		t.Fatalf("want 1 hit, got %d", got)
	}
}

func TestStaleCacheServedWhenJWKSDown(t *testing.T) { // (d)
	key := genKey(t)
	js := newJWKS(t, map[string]*rsa.PublicKey{"k1": &key.PublicKey})
	v, _ := New(Config{Issuer: testIss, JWKSURL: js.URL, Audience: testAud,
		JWKSRefresh: 50 * time.Millisecond, MinFetchInterval: 400 * time.Millisecond,
		HTTPClient: &http.Client{Timeout: 3 * time.Second}})
	warm(t, v, key)
	js.down.Store(true)
	js.hang.Store(int64(2 * time.Second)) // a slow, failing JWKS must not stall requests
	time.Sleep(450 * time.Millisecond)    // TTL and min fetch interval have both passed
	base := js.hits.Load()

	start := time.Now()
	for i := 0; i < 20; i++ {
		if code, _, _ := call(v, sign(t, key, "k1", claims(nil))); code != 200 {
			t.Fatalf("stale cache must keep serving, got %d", code)
		}
	}
	if d := time.Since(start); d > time.Second {
		t.Fatalf("requests blocked on the JWKS fetch: %v", d)
	}
	time.Sleep(100 * time.Millisecond)
	if got := js.hits.Load() - base; got != 1 {
		t.Fatalf("want exactly 1 fetch attempt inside the min interval, got %d", got)
	}
}

// callBody is call, but returns the response body too.
func callBody(v *Verifier, token string) (int, string) {
	h := v.Middleware()(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(http.StatusOK) }))
	req := httptest.NewRequest("GET", "/", nil)
	req.Header.Set("Authorization", "Bearer "+token)
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	return rec.Code, rec.Body.String()
}

// Stale keys are served only up to MaxStaleness; after that verification fails
// closed (503 AUTH_UNAVAILABLE) until a fetch succeeds again.
func TestStaleKeysNotServedPastMaxStaleness(t *testing.T) {
	key := genKey(t)
	js := newJWKS(t, map[string]*rsa.PublicKey{"k1": &key.PublicKey})
	v, _ := New(Config{Issuer: testIss, JWKSURL: js.URL, Audience: testAud,
		JWKSRefresh: 20 * time.Millisecond, MinFetchInterval: 20 * time.Millisecond, MaxStaleness: 400 * time.Millisecond})
	warm(t, v, key)
	js.down.Store(true)
	tok := sign(t, key, "k1", claims(nil))
	if code, _ := callBody(v, tok); code != 200 {
		t.Fatalf("inside MaxStaleness the stale keys must serve, got %d", code)
	}
	time.Sleep(450 * time.Millisecond)
	code, body := callBody(v, tok)
	if code != 503 || !strings.Contains(body, `"code":"AUTH_UNAVAILABLE"`) {
		t.Fatalf("past MaxStaleness: %d %s, want 503 AUTH_UNAVAILABLE", code, body)
	}
	js.down.Store(false) // Keycloak is back: service resumes
	time.Sleep(30 * time.Millisecond)
	if code, _ := callBody(v, tok); code != 200 {
		t.Fatalf("after recovery: %d", code)
	}
}

// FetchTimeout bounds a fetch even when the supplied client has no timeout.
func TestFetchTimeoutBoundsCustomClient(t *testing.T) {
	key := genKey(t)
	js := newJWKS(t, map[string]*rsa.PublicKey{"k1": &key.PublicKey})
	js.hang.Store(int64(3 * time.Second))
	v, _ := New(Config{Issuer: testIss, JWKSURL: js.URL, Audience: testAud,
		HTTPClient: &http.Client{}, FetchTimeout: 150 * time.Millisecond})
	start := time.Now()
	code, body := callBody(v, sign(t, key, "k1", claims(nil)))
	if d := time.Since(start); d > time.Second {
		t.Fatalf("request waited %v for a hanging JWKS", d)
	}
	if code != 503 || !strings.Contains(body, "AUTH_UNAVAILABLE") {
		t.Fatalf("%d %s", code, body)
	}
}

func TestColdStartJWKSDownBoundedFetches(t *testing.T) { // (e)
	key := genKey(t)
	js := newJWKS(t, map[string]*rsa.PublicKey{"k1": &key.PublicKey})
	js.down.Store(true)
	v, _ := New(Config{Issuer: testIss, JWKSURL: js.URL, Audience: testAud})
	tok := sign(t, key, "k1", claims(nil))
	var wg sync.WaitGroup
	codes := make([]int, 50)
	bodies := make([]string, 50)
	start := time.Now()
	for i := range codes {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			codes[i], bodies[i] = callBody(v, tok)
		}(i)
	}
	wg.Wait()
	if d := time.Since(start); d > 2*time.Second {
		t.Fatalf("not prompt: %v", d)
	}
	for i, c := range codes {
		if c != 503 || !strings.Contains(bodies[i], `"code":"AUTH_UNAVAILABLE"`) {
			t.Fatalf("want 503 AUTH_UNAVAILABLE, got %d %s", c, bodies[i])
		}
	}
	if got := js.hits.Load(); got > 2 {
		t.Fatalf("unbounded fetches: %d", got)
	}
}

func TestBearerCaseInsensitiveAndChallenge(t *testing.T) {
	v, key, _ := setup(t)
	h := v.Middleware()(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {}))
	req := httptest.NewRequest("GET", "/", nil)
	req.Header.Set("Authorization", "bearer "+sign(t, key, "k1", claims(nil)))
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	if rec.Code != 200 {
		t.Fatalf("lowercase bearer: %d", rec.Code)
	}
	rec = httptest.NewRecorder()
	h.ServeHTTP(rec, httptest.NewRequest("GET", "/", nil))
	if rec.Code != 401 || rec.Header().Get("WWW-Authenticate") != "Bearer" {
		t.Fatalf("code=%d hdr=%q", rec.Code, rec.Header().Get("WWW-Authenticate"))
	}
}

func TestClientMiddleware(t *testing.T) {
	v, key, _ := setup(t)
	tok := func(azp any) string {
		return sign(t, key, "k1", claims(func(c jwt.MapClaims) {
			c["realm_access"] = map[string]any{"roles": []string{"service"}}
			if azp != nil {
				c["azp"] = azp
			}
		}))
	}
	for _, tc := range []struct {
		name    string
		allowed []string
		azp     any
		want    int
	}{
		{"listed", []string{"a", "b"}, "b", 200},
		{"not listed", []string{"a"}, "b", 403},
		{"no azp", []string{"a"}, nil, 403},
		{"azp not a string", []string{"a"}, []string{"a"}, 403},
		{"empty list admits nobody", nil, "a", 403},
		{"empty entry does not admit a token without azp", []string{""}, nil, 403},
	} {
		h := v.ClientMiddleware("service", tc.allowed)(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {}))
		r := httptest.NewRequest("GET", "/", nil)
		r.Header.Set("Authorization", "Bearer "+tok(tc.azp))
		w := httptest.NewRecorder()
		h.ServeHTTP(w, r)
		if w.Code != tc.want {
			t.Errorf("%s: %d, want %d", tc.name, w.Code, tc.want)
		}
	}
}

func TestParseClients(t *testing.T) {
	for in, want := range map[string]string{"": "def", "  ": "def", "a": "a", " a , b ,": "a|b"} {
		got, err := ParseClients(in, "def")
		if err != nil || strings.Join(got, "|") != want {
			t.Errorf("%q: %v %v, want %s", in, got, err, want)
		}
	}
	if _, err := ParseClients(" , ", "def"); err == nil {
		t.Error("a list naming no client must be an error")
	}
}
