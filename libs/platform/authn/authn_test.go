package authn

import (
	"crypto/rand"
	"crypto/rsa"
	"encoding/base64"
	"encoding/json"
	"math/big"
	"net/http"
	"net/http/httptest"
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
}

func newJWKS(t *testing.T, keys map[string]*rsa.PublicKey) *jwksServer {
	t.Helper()
	s := &jwksServer{}
	s.keys.Store(&keys)
	s.Server = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		s.hits.Add(1)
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

func TestUnknownKidRefreshesOnceThen401(t *testing.T) {
	v, _, js := setup(t)
	rogue := genKey(t)
	before := js.hits.Load()
	code, _, _ := call(v, sign(t, rogue, "nope", claims(nil)))
	if code != 401 {
		t.Fatalf("want 401, got %d", code)
	}
	if got := js.hits.Load() - before; got != 1 {
		t.Fatalf("want exactly 1 JWKS refresh, got %d", got)
	}
}

func TestUnknownKidRefreshPicksUpRotatedKey(t *testing.T) {
	v, _, js := setup(t)
	newKey := genKey(t)
	js.keys.Store(&map[string]*rsa.PublicKey{"k2": &newKey.PublicKey})
	if code, _, _ := call(v, sign(t, newKey, "k2", claims(nil))); code != 200 {
		t.Fatalf("want 200 after rotation, got %d", code)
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
