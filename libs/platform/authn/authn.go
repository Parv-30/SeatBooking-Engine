// Package authn verifies Keycloak-issued JWTs against a cached JWKS and exposes
// the caller identity through the request context. Services call it themselves;
// they never rely on the gateway alone (project-rules.md invariant 12).
package authn

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rsa"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math/big"
	"net/http"
	"strings"
	"sync"
	"time"

	"github.com/golang-jwt/jwt/v5"

	"seatflow/libs/platform/httpx"
)

// Config configures a Verifier.
type Config struct {
	Issuer      string
	JWKSURL     string
	Audience    string
	JWKSRefresh time.Duration // cache lifetime of the JWKS; default 10m
	HTTPClient  *http.Client  // default: 5s timeout
}

// User is the authenticated caller.
type User struct {
	ID    string // JWT sub
	Roles []string
}

// HasRole reports whether the user holds the role.
func (u User) HasRole(role string) bool {
	for _, r := range u.Roles {
		if r == role {
			return true
		}
	}
	return false
}

type ctxKey struct{}

// UserFrom returns the authenticated user stored by Middleware.
func UserFrom(ctx context.Context) (User, bool) {
	u, ok := ctx.Value(ctxKey{}).(User)
	return u, ok
}

// WithUser stores u in ctx (for tests and internal callers).
func WithUser(ctx context.Context, u User) context.Context {
	return context.WithValue(ctx, ctxKey{}, u)
}

// minForcedRefresh bounds how often an unknown kid can force a JWKS fetch, so
// garbage tokens cannot turn the service into a JWKS-endpoint hammer.
const minForcedRefresh = 5 * time.Second

// Verifier validates bearer tokens.
type Verifier struct {
	cfg Config

	mu         sync.Mutex
	keys       map[string]any
	fetchedAt  time.Time
	lastForced time.Time
}

// New builds a Verifier. The JWKS is fetched lazily on first use so a service can
// start while Keycloak is still booting.
func New(cfg Config) (*Verifier, error) {
	if cfg.Issuer == "" || cfg.JWKSURL == "" || cfg.Audience == "" {
		return nil, errors.New("authn: Issuer, JWKSURL and Audience are required")
	}
	if cfg.JWKSRefresh <= 0 {
		cfg.JWKSRefresh = 10 * time.Minute
	}
	if cfg.HTTPClient == nil {
		cfg.HTTPClient = &http.Client{Timeout: 5 * time.Second}
	}
	return &Verifier{cfg: cfg}, nil
}

// Middleware requires a valid bearer token and, if roles are given, at least one
// of them. 401 for authentication failures, 403 for role mismatch.
func (v *Verifier) Middleware(roles ...string) func(http.Handler) http.Handler {
	return func(next http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			h := r.Header.Get("Authorization")
			raw, ok := strings.CutPrefix(h, "Bearer ")
			if !ok || raw == "" {
				httpx.WriteError(w, http.StatusUnauthorized, "UNAUTHORIZED", "missing bearer token", nil)
				return
			}
			u, err := v.Verify(r.Context(), raw)
			if err != nil {
				httpx.WriteError(w, http.StatusUnauthorized, "UNAUTHORIZED", "invalid token", nil)
				return
			}
			if len(roles) > 0 {
				allowed := false
				for _, role := range roles {
					if u.HasRole(role) {
						allowed = true
						break
					}
				}
				if !allowed {
					httpx.WriteError(w, http.StatusForbidden, "FORBIDDEN", "insufficient role", nil)
					return
				}
			}
			next.ServeHTTP(w, r.WithContext(WithUser(r.Context(), u)))
		})
	}
}

// Verify validates a raw JWT and returns the user.
func (v *Verifier) Verify(ctx context.Context, raw string) (User, error) {
	tok, err := jwt.Parse(raw, func(t *jwt.Token) (any, error) {
		kid, _ := t.Header["kid"].(string)
		if kid == "" {
			return nil, errors.New("missing kid")
		}
		return v.key(ctx, kid)
	},
		jwt.WithValidMethods([]string{"RS256", "ES256"}),
		jwt.WithIssuer(v.cfg.Issuer),
		jwt.WithAudience(v.cfg.Audience),
		jwt.WithExpirationRequired(),
	)
	if err != nil {
		return User{}, err
	}
	mc, ok := tok.Claims.(jwt.MapClaims)
	if !ok {
		return User{}, errors.New("bad claims")
	}
	sub, _ := mc["sub"].(string)
	if sub == "" {
		return User{}, errors.New("missing sub")
	}
	u := User{ID: sub}
	if ra, ok := mc["realm_access"].(map[string]any); ok {
		if rs, ok := ra["roles"].([]any); ok {
			for _, r := range rs {
				if s, ok := r.(string); ok {
					u.Roles = append(u.Roles, s)
				}
			}
		}
	}
	return u, nil
}

func (v *Verifier) key(ctx context.Context, kid string) (any, error) {
	v.mu.Lock()
	defer v.mu.Unlock()
	now := time.Now()
	fetched := false
	if v.keys == nil || now.Sub(v.fetchedAt) > v.cfg.JWKSRefresh {
		if err := v.fetchLocked(ctx, now); err != nil {
			return nil, err
		}
		fetched = true
	}
	if k, ok := v.keys[kid]; ok {
		return k, nil
	}
	// Unknown kid on a fresh cache: key rotation may have happened. One refresh,
	// rate limited, then give up.
	if !fetched && now.Sub(v.lastForced) >= minForcedRefresh {
		v.lastForced = now
		if err := v.fetchLocked(ctx, now); err != nil {
			return nil, err
		}
		if k, ok := v.keys[kid]; ok {
			return k, nil
		}
	}
	return nil, fmt.Errorf("unknown kid")
}

func (v *Verifier) fetchLocked(ctx context.Context, now time.Time) error {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, v.cfg.JWKSURL, nil)
	if err != nil {
		return err
	}
	resp, err := v.cfg.HTTPClient.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("jwks: status %d", resp.StatusCode)
	}
	var doc struct {
		Keys []struct {
			Kty string `json:"kty"`
			Kid string `json:"kid"`
			Crv string `json:"crv"`
			N   string `json:"n"`
			E   string `json:"e"`
			X   string `json:"x"`
			Y   string `json:"y"`
		} `json:"keys"`
	}
	if err := json.NewDecoder(io.LimitReader(resp.Body, 1<<20)).Decode(&doc); err != nil {
		return err
	}
	keys := make(map[string]any, len(doc.Keys))
	for _, k := range doc.Keys {
		switch k.Kty {
		case "RSA":
			n, e := b64Int(k.N), b64Int(k.E)
			if n == nil || e == nil || !e.IsInt64() {
				continue
			}
			keys[k.Kid] = &rsa.PublicKey{N: n, E: int(e.Int64())}
		case "EC":
			if k.Crv != "P-256" {
				continue
			}
			x, y := b64Int(k.X), b64Int(k.Y)
			if x == nil || y == nil {
				continue
			}
			pub := &ecdsa.PublicKey{Curve: elliptic.P256(), X: x, Y: y}
			if !pub.Curve.IsOnCurve(x, y) {
				continue
			}
			keys[k.Kid] = pub
		}
	}
	if len(keys) == 0 {
		return errors.New("jwks: no usable keys")
	}
	v.keys, v.fetchedAt = keys, now
	return nil
}

func b64Int(s string) *big.Int {
	b, err := base64.RawURLEncoding.DecodeString(s)
	if err != nil || len(b) == 0 {
		return nil
	}
	return new(big.Int).SetBytes(b)
}
