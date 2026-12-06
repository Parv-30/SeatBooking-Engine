package hold_test

import (
	"bytes"
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"crypto/rsa"
	"encoding/base64"
	"encoding/json"
	"io"
	"log/slog"
	"math/big"
	"net/http"
	"net/http/httptest"
	"sync"
	"testing"
	"time"

	"github.com/golang-jwt/jwt/v5"

	"seatflow/libs/platform/admission"
	"seatflow/libs/platform/authn"
	"seatflow/services/seat/internal/api"
	"seatflow/services/seat/internal/hold"
)

const (
	testIssuer   = "http://kc.test/realms/seatflow"
	testAudience = "seatflow-api"
	testKID      = "k1"
)

var (
	rsaOnce sync.Once
	rsaKey  *rsa.PrivateKey
)

func signingKey(t testing.TB) *rsa.PrivateKey {
	t.Helper()
	rsaOnce.Do(func() {
		k, err := rsa.GenerateKey(rand.Reader, 2048)
		if err != nil {
			panic(err)
		}
		rsaKey = k
	})
	return rsaKey
}

// jwtEnv is an authn verifier pointed at an httptest JWKS server.
type jwtEnv struct {
	verifier *authn.Verifier
	key      *rsa.PrivateKey
}

func newJWTEnv(t testing.TB) *jwtEnv {
	t.Helper()
	key := signingKey(t)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_ = json.NewEncoder(w).Encode(map[string]any{"keys": []map[string]string{{
			"kty": "RSA", "kid": testKID, "alg": "RS256", "use": "sig",
			"n": base64.RawURLEncoding.EncodeToString(key.PublicKey.N.Bytes()),
			"e": base64.RawURLEncoding.EncodeToString(big.NewInt(int64(key.PublicKey.E)).Bytes()),
		}}})
	}))
	t.Cleanup(srv.Close)
	v, err := authn.New(authn.Config{Issuer: testIssuer, JWKSURL: srv.URL, Audience: testAudience, JWKSRefresh: time.Hour})
	if err != nil {
		t.Fatal(err)
	}
	return &jwtEnv{verifier: v, key: key}
}

type tokOpt func(jwt.MapClaims)

func withRoles(r ...string) tokOpt {
	return func(c jwt.MapClaims) { c["realm_access"] = map[string]any{"roles": r} }
}
func withAud(a string) tokOpt    { return func(c jwt.MapClaims) { c["aud"] = []string{a} } }
func withExp(e time.Time) tokOpt { return func(c jwt.MapClaims) { c["exp"] = e.Unix() } }
func withIssuer(i string) tokOpt { return func(c jwt.MapClaims) { c["iss"] = i } }

func (e *jwtEnv) token(t testing.TB, sub string, opts ...tokOpt) string {
	t.Helper()
	c := jwt.MapClaims{"iss": testIssuer, "aud": []string{testAudience, "account"}, "sub": sub,
		"exp": time.Now().Add(time.Hour).Unix(), "realm_access": map[string]any{"roles": []string{"customer"}}}
	for _, o := range opts {
		o(c)
	}
	tok := jwt.NewWithClaims(jwt.SigningMethodRS256, c)
	tok.Header["kid"] = testKID
	s, err := tok.SignedString(e.key)
	if err != nil {
		t.Fatal(err)
	}
	return s
}

// admissionKeys is a throwaway Ed25519 pair.
type admissionKeys struct {
	pub  ed25519.PublicKey
	priv ed25519.PrivateKey
}

func newAdmissionKeys(t testing.TB) admissionKeys {
	t.Helper()
	pub, priv, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	return admissionKeys{pub, priv}
}

func (k admissionKeys) token(t testing.TB, user, show, jti string, ttl time.Duration) string {
	t.Helper()
	now := time.Now()
	iat, exp := now.Add(-time.Minute), now.Add(ttl)
	if ttl < 0 {
		iat, exp = now.Add(ttl-time.Minute), now.Add(ttl)
	}
	s, err := admission.Sign(k.priv, admission.Claims{UserID: user, ShowID: show, JTI: jti, IssuedAt: iat, ExpiresAt: exp})
	if err != nil {
		t.Fatal(err)
	}
	return s
}

// memEvents is the in-memory Events double (handler tests only).
type memEvents struct {
	mu       sync.Mutex
	held     []hold.SeatHeld
	released []hold.SeatHoldReleased
	err      error
}

func (m *memEvents) SeatHeld(_ context.Context, e hold.SeatHeld) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.held = append(m.held, e)
	return m.err
}

func (m *memEvents) SeatHoldReleased(_ context.Context, e hold.SeatHoldReleased) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.released = append(m.released, e)
	return m.err
}

// call performs one request against h and returns the recorder.
type reqOpt func(*http.Request)

func hdr(k, v string) reqOpt { return func(r *http.Request) { r.Header.Set(k, v) } }

func do(h http.Handler, method, path, bearer string, body any, opts ...reqOpt) *httptest.ResponseRecorder {
	var rd io.Reader
	switch b := body.(type) {
	case nil:
	case string:
		rd = bytes.NewBufferString(b)
	case []byte:
		rd = bytes.NewReader(b)
	default:
		raw, _ := json.Marshal(b)
		rd = bytes.NewReader(raw)
	}
	r := httptest.NewRequest(method, path, rd)
	if bearer != "" {
		r.Header.Set("Authorization", "Bearer "+bearer)
	}
	for _, o := range opts {
		o(r)
	}
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, r)
	return rec
}

func decode(t testing.TB, rec *httptest.ResponseRecorder) map[string]any {
	t.Helper()
	var m map[string]any
	if err := json.Unmarshal(rec.Body.Bytes(), &m); err != nil {
		t.Fatalf("body is not JSON (%d): %q", rec.Code, rec.Body.String())
	}
	return m
}

func discardLog() *slog.Logger { return slog.New(slog.NewTextHandler(io.Discard, nil)) }

func router(t testing.TB, env *jwtEnv, h *hold.Handlers, checks map[string]api.Check) http.Handler {
	t.Helper()
	return api.New(api.Deps{Log: discardLog(), Auth: env.verifier, Hold: h, Checks: checks})
}
