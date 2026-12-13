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
	"slices"
	"strings"
	"sync"
	"time"

	"github.com/golang-jwt/jwt/v5"

	"seatflow/libs/platform/httpx"
)

// ErrJWKSUnavailable is returned when no signing keys are known and they cannot
// be fetched right now. The middleware maps it to 503.
var ErrJWKSUnavailable = errors.New("authn: signing keys unavailable")

// Config configures a Verifier.
type Config struct {
	Issuer      string
	JWKSURL     string
	Audience    string
	JWKSRefresh time.Duration // cache lifetime of the JWKS; default 10m
	// MinFetchInterval is the minimum gap between JWKS fetch attempts for TTL
	// refreshes and cold-start retries (default 2s). Failed fetches are bounded by it.
	MinFetchInterval time.Duration
	// ForcedRefreshInterval bounds fetches forced by an unknown kid (default 5s).
	ForcedRefreshInterval time.Duration
	HTTPClient            *http.Client // default: 5s timeout
	// FetchTimeout bounds one JWKS fetch whatever HTTPClient is (default 5s).
	FetchTimeout time.Duration
	// MaxStaleness is how long cached keys keep being served while refreshes
	// fail (default 24h). Past it the keys are dropped and verification fails
	// closed with ErrJWKSUnavailable until a fetch succeeds, so a revoked or
	// rotated-out key cannot be trusted forever during a long Keycloak outage.
	MaxStaleness time.Duration
}

// User is the authenticated caller.
type User struct {
	ID     string // JWT sub
	Client string // JWT azp: the client the token was issued to
	Roles  []string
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

type fetchCall struct {
	done chan struct{}
	err  error
}

// Verifier validates bearer tokens.
type Verifier struct {
	cfg Config

	mu          sync.Mutex
	keys        map[string]any
	fetchedAt   time.Time
	lastAttempt time.Time
	lastForced  time.Time
	inflight    *fetchCall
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
	if cfg.MinFetchInterval <= 0 {
		cfg.MinFetchInterval = 2 * time.Second
	}
	if cfg.ForcedRefreshInterval <= 0 {
		cfg.ForcedRefreshInterval = 5 * time.Second
	}
	if cfg.FetchTimeout <= 0 {
		cfg.FetchTimeout = 5 * time.Second
	}
	if cfg.MaxStaleness <= 0 {
		cfg.MaxStaleness = 24 * time.Hour
	}
	if cfg.HTTPClient == nil {
		cfg.HTTPClient = &http.Client{Timeout: 5 * time.Second}
	}
	return &Verifier{cfg: cfg}, nil
}

func unauthorized(w http.ResponseWriter, msg string) {
	w.Header().Set("WWW-Authenticate", "Bearer")
	httpx.WriteError(w, http.StatusUnauthorized, "UNAUTHORIZED", msg, nil)
}

func bearer(h string) (string, bool) {
	if len(h) > 7 && strings.EqualFold(h[:7], "Bearer ") {
		return strings.TrimSpace(h[7:]), true
	}
	return "", false
}

// Middleware requires a valid bearer token and, if roles are given, at least one
// of them. 401 for authentication failures, 403 for role mismatch, 503 when the
// signing keys cannot be obtained at all.
func (v *Verifier) Middleware(roles ...string) func(http.Handler) http.Handler {
	return func(next http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			raw, ok := bearer(r.Header.Get("Authorization"))
			if !ok || raw == "" {
				unauthorized(w, "missing bearer token")
				return
			}
			u, err := v.Verify(r.Context(), raw)
			if err != nil {
				if errors.Is(err, ErrJWKSUnavailable) {
					httpx.WriteError(w, http.StatusServiceUnavailable, "AUTH_UNAVAILABLE", "signing keys unavailable", nil)
					return
				}
				unauthorized(w, "invalid token")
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

// ClientMiddleware requires the role AND a token issued to one of the listed
// clients (azp), for internal service-to-service routes. It fails closed: an
// empty list admits nobody.
func (v *Verifier) ClientMiddleware(role string, clients []string) func(http.Handler) http.Handler {
	authenticate := v.Middleware(role)
	return func(next http.Handler) http.Handler {
		return authenticate(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			u, _ := UserFrom(r.Context())
			if u.Client == "" || !slices.Contains(clients, u.Client) {
				httpx.WriteError(w, http.StatusForbidden, "FORBIDDEN", "caller not allowed", nil)
				return
			}
			next.ServeHTTP(w, r)
		}))
	}
}

// ParseClients reads a comma-separated allow list of client ids. A blank value
// means def; a value with no client id in it is an error.
func ParseClients(value, def string) ([]string, error) {
	if strings.TrimSpace(value) == "" {
		value = def
	}
	var out []string
	for _, c := range strings.Split(value, ",") {
		if c = strings.TrimSpace(c); c != "" {
			out = append(out, c)
		}
	}
	if len(out) == 0 {
		return nil, errors.New("authn: the client allow list names no client")
	}
	return out, nil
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
	u.Client, _ = mc["azp"].(string)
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

// key returns the verification key for kid. Rules:
//   - cold cache: one shared fetch, callers wait for it; failures are retried at
//     most once per MinFetchInterval and meanwhile yield ErrJWKSUnavailable;
//   - stale cache (TTL passed): keep serving the old keys, refresh in the background;
//   - unknown kid on a warm cache: at most one forced refresh per ForcedRefreshInterval.
//
// The mutex is never held across network I/O.
func (v *Verifier) key(ctx context.Context, kid string) (any, error) {
	v.mu.Lock()
	now := time.Now()
	fetched := false
	if v.keys != nil && now.Sub(v.fetchedAt) > v.cfg.MaxStaleness {
		v.keys = nil // too old to trust: take the cold-start path (fetch or fail closed)
	}
	if v.keys == nil {
		if v.inflight != nil || now.Sub(v.lastAttempt) >= v.cfg.MinFetchInterval {
			c := v.startLocked(now)
			v.mu.Unlock()
			if err := v.wait(ctx, c); err != nil && !errors.Is(err, ErrJWKSUnavailable) {
				return nil, err
			}
			v.mu.Lock()
			fetched = true
		}
	} else if now.Sub(v.fetchedAt) > v.cfg.JWKSRefresh && v.inflight == nil && now.Sub(v.lastAttempt) >= v.cfg.MinFetchInterval {
		v.startLocked(now) // background; this request uses the stale cache
	}
	if v.keys == nil {
		v.mu.Unlock()
		return nil, ErrJWKSUnavailable
	}
	if k, ok := v.keys[kid]; ok {
		v.mu.Unlock()
		return k, nil
	}
	if !fetched && now.Sub(v.lastForced) >= v.cfg.ForcedRefreshInterval {
		v.lastForced = now
		c := v.startLocked(now)
		v.mu.Unlock()
		_ = v.wait(ctx, c)
		v.mu.Lock()
		k, ok := v.keys[kid]
		v.mu.Unlock()
		if ok {
			return k, nil
		}
		return nil, errors.New("unknown kid")
	}
	v.mu.Unlock()
	return nil, errors.New("unknown kid")
}

func (v *Verifier) wait(ctx context.Context, c *fetchCall) error {
	select {
	case <-c.done:
		return c.err
	case <-ctx.Done():
		return ctx.Err()
	}
}

// startLocked starts (or joins) the single in-flight fetch. Caller holds v.mu.
func (v *Verifier) startLocked(now time.Time) *fetchCall {
	if v.inflight != nil {
		return v.inflight
	}
	c := &fetchCall{done: make(chan struct{})}
	v.inflight = c
	v.lastAttempt = now
	go func() {
		keys, err := v.fetch()
		v.mu.Lock()
		if err == nil {
			v.keys, v.fetchedAt = keys, time.Now()
		}
		v.inflight = nil
		v.mu.Unlock()
		if err != nil {
			err = fmt.Errorf("%w: %v", ErrJWKSUnavailable, err)
		}
		c.err = err
		close(c.done)
	}()
	return c
}

func (v *Verifier) fetch() (map[string]any, error) {
	ctx, cancel := context.WithTimeout(context.Background(), v.cfg.FetchTimeout)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, v.cfg.JWKSURL, nil)
	if err != nil {
		return nil, err
	}
	resp, err := v.cfg.HTTPClient.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("jwks: status %d", resp.StatusCode)
	}
	var doc struct {
		Keys []struct {
			Kty string `json:"kty"`
			Kid string `json:"kid"`
			Use string `json:"use"`
			Crv string `json:"crv"`
			N   string `json:"n"`
			E   string `json:"e"`
			X   string `json:"x"`
			Y   string `json:"y"`
		} `json:"keys"`
	}
	if err := json.NewDecoder(io.LimitReader(resp.Body, 1<<20)).Decode(&doc); err != nil {
		return nil, err
	}
	keys := make(map[string]any, len(doc.Keys))
	for _, k := range doc.Keys {
		if k.Use != "" && k.Use != "sig" {
			continue
		}
		switch k.Kty {
		case "RSA":
			n, e := b64Int(k.N), b64Int(k.E)
			if n == nil || e == nil || !e.IsInt64() || n.BitLen() < 2048 {
				continue
			}
			keys[k.Kid] = &rsa.PublicKey{N: n, E: int(e.Int64())}
		case "EC":
			if k.Crv != "P-256" {
				continue
			}
			x, y := b64Int(k.X), b64Int(k.Y)
			if x == nil || y == nil || !elliptic.P256().IsOnCurve(x, y) {
				continue
			}
			keys[k.Kid] = &ecdsa.PublicKey{Curve: elliptic.P256(), X: x, Y: y}
		}
	}
	if len(keys) == 0 {
		return nil, errors.New("jwks: no usable keys")
	}
	return keys, nil
}

func b64Int(s string) *big.Int {
	b, err := base64.RawURLEncoding.DecodeString(s)
	if err != nil || len(b) == 0 {
		return nil
	}
	return new(big.Int).SetBytes(b)
}
