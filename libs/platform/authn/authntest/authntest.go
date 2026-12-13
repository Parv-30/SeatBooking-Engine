// Package authntest signs tokens for a real authn.Verifier backed by an in-process JWKS, for router tests.
package authntest

import (
	"crypto/rand"
	"crypto/rsa"
	"encoding/base64"
	"encoding/json"
	"math/big"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"github.com/golang-jwt/jwt/v5"

	"seatflow/libs/platform/authn"
)

const (
	issuer   = "http://kc.test/realms/seatflow"
	audience = "seatflow-api"
)

// New returns a verifier and a signer of tokens it accepts. An empty azp leaves the claim out.
func New(t testing.TB) (*authn.Verifier, func(azp, role string) string) {
	t.Helper()
	key, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		t.Fatal(err)
	}
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_ = json.NewEncoder(w).Encode(map[string]any{"keys": []map[string]string{{"kty": "RSA", "kid": "k1", "alg": "RS256", "use": "sig",
			"n": base64.RawURLEncoding.EncodeToString(key.PublicKey.N.Bytes()),
			"e": base64.RawURLEncoding.EncodeToString(big.NewInt(int64(key.PublicKey.E)).Bytes())}}})
	}))
	t.Cleanup(srv.Close)
	v, err := authn.New(authn.Config{Issuer: issuer, JWKSURL: srv.URL, Audience: audience})
	if err != nil {
		t.Fatal(err)
	}
	return v, func(azp, role string) string {
		t.Helper()
		c := jwt.MapClaims{"iss": issuer, "aud": []string{audience}, "sub": "caller-1", "exp": time.Now().Add(time.Hour).Unix(),
			"realm_access": map[string]any{"roles": []string{role}}}
		if azp != "" {
			c["azp"] = azp
		}
		tok := jwt.NewWithClaims(jwt.SigningMethodRS256, c)
		tok.Header["kid"] = "k1"
		s, err := tok.SignedString(key)
		if err != nil {
			t.Fatal(err)
		}
		return s
	}
}
