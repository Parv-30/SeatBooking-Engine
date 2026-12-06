// Package admission signs and verifies waiting-room admission tokens.
// Format: base64url(payload JSON) "." base64url(Ed25519 signature over the
// base64url payload string). Standard library only.
package admission

import (
	"crypto/ed25519"
	"encoding/base64"
	"encoding/json"
	"errors"
	"strings"
	"time"
)

// Audience is the fixed audience of every admission token.
const Audience = "seat-service"

var (
	ErrExpired      = errors.New("admission: token expired")
	ErrBadSignature = errors.New("admission: bad signature or malformed token")
	ErrAudience     = errors.New("admission: wrong audience")
)

// Claims are the admission lease contents. The caller of Verify must compare
// UserID and ShowID with the authenticated user and the requested show.
type Claims struct {
	UserID    string
	ShowID    string
	JTI       string
	IssuedAt  time.Time
	ExpiresAt time.Time
}

type wire struct {
	Aud  string `json:"aud"`
	Sub  string `json:"sub"`
	Show string `json:"show"`
	JTI  string `json:"jti"`
	Iat  int64  `json:"iat"`
	Exp  int64  `json:"exp"`
}

// Sign issues a token for c.
func Sign(priv ed25519.PrivateKey, c Claims) (string, error) {
	if len(priv) != ed25519.PrivateKeySize {
		return "", errors.New("admission: invalid private key")
	}
	if c.UserID == "" || c.ShowID == "" || c.JTI == "" {
		return "", errors.New("admission: UserID, ShowID and JTI are required")
	}
	if c.ExpiresAt.IsZero() || !c.ExpiresAt.After(c.IssuedAt) {
		return "", errors.New("admission: ExpiresAt must be after IssuedAt")
	}
	b, err := json.Marshal(wire{Aud: Audience, Sub: c.UserID, Show: c.ShowID, JTI: c.JTI, Iat: c.IssuedAt.Unix(), Exp: c.ExpiresAt.Unix()})
	if err != nil {
		return "", err
	}
	p := base64.RawURLEncoding.EncodeToString(b)
	return p + "." + base64.RawURLEncoding.EncodeToString(ed25519.Sign(priv, []byte(p))), nil
}

// Verify checks signature, audience and expiry at time now.
func Verify(pub ed25519.PublicKey, token string, now time.Time) (Claims, error) {
	if len(pub) != ed25519.PublicKeySize {
		return Claims{}, ErrBadSignature
	}
	p, s, ok := strings.Cut(token, ".")
	if !ok || p == "" || s == "" {
		return Claims{}, ErrBadSignature
	}
	sig, err := base64.RawURLEncoding.DecodeString(s)
	if err != nil || !ed25519.Verify(pub, []byte(p), sig) {
		return Claims{}, ErrBadSignature
	}
	raw, err := base64.RawURLEncoding.DecodeString(p)
	if err != nil {
		return Claims{}, ErrBadSignature
	}
	var w wire
	if err := json.Unmarshal(raw, &w); err != nil {
		return Claims{}, ErrBadSignature
	}
	if w.Aud != Audience {
		return Claims{}, ErrAudience
	}
	c := Claims{UserID: w.Sub, ShowID: w.Show, JTI: w.JTI, IssuedAt: time.Unix(w.Iat, 0).UTC(), ExpiresAt: time.Unix(w.Exp, 0).UTC()}
	if !now.Before(c.ExpiresAt) {
		return Claims{}, ErrExpired
	}
	return c, nil
}
