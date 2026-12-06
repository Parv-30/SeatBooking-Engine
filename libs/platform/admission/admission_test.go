package admission

import (
	"crypto/ed25519"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"errors"
	"strings"
	"testing"
	"time"
)

func keys(t *testing.T) (ed25519.PublicKey, ed25519.PrivateKey) {
	t.Helper()
	pub, priv, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	return pub, priv
}

var now = time.Date(2026, 12, 6, 10, 0, 0, 0, time.UTC)

func claims() Claims {
	return Claims{UserID: "u1", ShowID: "s1", JTI: "j1", IssuedAt: now, ExpiresAt: now.Add(10 * time.Minute)}
}

func TestRoundTrip(t *testing.T) {
	pub, priv := keys(t)
	tok, err := Sign(priv, claims())
	if err != nil {
		t.Fatal(err)
	}
	got, err := Verify(pub, tok, now.Add(time.Minute))
	if err != nil {
		t.Fatal(err)
	}
	if got.UserID != "u1" || got.ShowID != "s1" || got.JTI != "j1" || !got.ExpiresAt.Equal(claims().ExpiresAt) || !got.IssuedAt.Equal(now) {
		t.Fatalf("got %+v", got)
	}
}

func TestVerifyErrors(t *testing.T) {
	pub, priv := keys(t)
	otherPub, _ := keys(t)
	good, _ := Sign(priv, claims())
	parts := strings.SplitN(good, ".", 2)

	tamper := func(mod func(m map[string]any)) string {
		raw, _ := base64.RawURLEncoding.DecodeString(parts[0])
		m := map[string]any{}
		_ = json.Unmarshal(raw, &m)
		mod(m)
		b, _ := json.Marshal(m)
		return base64.RawURLEncoding.EncodeToString(b) + "." + parts[1]
	}
	// validly signed token with a different audience
	badAud := func() string {
		m := map[string]any{"aud": "other", "sub": "u1", "show": "s1", "jti": "j", "iat": now.Unix(), "exp": now.Add(time.Hour).Unix()}
		b, _ := json.Marshal(m)
		p := base64.RawURLEncoding.EncodeToString(b)
		return p + "." + base64.RawURLEncoding.EncodeToString(ed25519.Sign(priv, []byte(p)))
	}()

	tests := []struct {
		name  string
		pub   ed25519.PublicKey
		token string
		at    time.Time
		want  error
	}{
		{"expired", pub, good, now.Add(11 * time.Minute), ErrExpired},
		{"exactly at expiry", pub, good, now.Add(10 * time.Minute), ErrExpired},
		{"tampered payload", pub, tamper(func(m map[string]any) { m["sub"] = "attacker" }), now, ErrBadSignature},
		{"wrong key", otherPub, good, now, ErrBadSignature},
		{"wrong audience", pub, badAud, now, ErrAudience},
		{"no dot", pub, "abc", now, ErrBadSignature},
		{"bad base64", pub, "!!!.???", now, ErrBadSignature},
		{"empty", pub, "", now, ErrBadSignature},
		{"non-JSON payload validly signed", pub, signRaw(priv, []byte("not json")), now, ErrBadSignature},
		{"truncated signature", pub, parts[0] + "." + parts[1][:len(parts[1])-4], now, ErrBadSignature},
		{"oversized signature", pub, good + good, now, ErrBadSignature},
		{"wrong-length public key", pub[:10], good, now, ErrBadSignature},
		{"nil public key", nil, good, now, ErrBadSignature},
		{"extra dots", pub, good + ".extra", now, ErrBadSignature},
		{"non-ASCII", pub, "héllo.wörld00e9", now, ErrBadSignature},
	}
	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			if got, err := Verify(tc.pub, tc.token, tc.at); !errors.Is(err, tc.want) || got != (Claims{}) {
				t.Fatalf("want %v with zero claims, got %v %+v", tc.want, err, got)
			}
		})
	}
}

func TestOtherUserShowTokenIsValidAndReturned(t *testing.T) {
	pub, priv := keys(t)
	c := claims()
	c.UserID, c.ShowID = "someone-else", "other-show"
	tok, _ := Sign(priv, c)
	got, err := Verify(pub, tok, now)
	if err != nil || got.UserID != "someone-else" || got.ShowID != "other-show" {
		t.Fatalf("got %+v err %v", got, err)
	}
}

func signRaw(priv ed25519.PrivateKey, payload []byte) string {
	p := base64.RawURLEncoding.EncodeToString(payload)
	return p + "." + base64.RawURLEncoding.EncodeToString(ed25519.Sign(priv, []byte(p)))
}

func TestSignRejectsInvalidClaims(t *testing.T) {
	_, priv := keys(t)
	tests := []struct {
		name string
		mod  func(*Claims)
	}{
		{"empty user", func(c *Claims) { c.UserID = "" }},
		{"empty show", func(c *Claims) { c.ShowID = "" }},
		{"empty jti", func(c *Claims) { c.JTI = "" }},
		{"zero expiry", func(c *Claims) { c.ExpiresAt = time.Time{} }},
		{"expiry before issue", func(c *Claims) { c.ExpiresAt = c.IssuedAt.Add(-time.Second) }},
	}
	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			c := claims()
			tc.mod(&c)
			if _, err := Sign(priv, c); err == nil {
				t.Fatal("want error")
			}
		})
	}
}

func TestRevokedKeyFormat(t *testing.T) {
	// Wire contract between Waiting Room (writer) and Seat (reader); the show
	// id must stay inside the hash tag.
	if got := RevokedKey("s1", "j1"); got != "wr:{s1}:revoked:j1" {
		t.Fatalf("got %q", got)
	}
}
