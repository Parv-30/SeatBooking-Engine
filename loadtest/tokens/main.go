// Command tokens mints the load-test identities.
//
//	cd loadtest && go run ./tokens [-users 10000] [-show UUID] [-out .generated]
//
// It writes, under loadtest/.generated/ (gitignored):
//
//	jwks.json   public half of a throwaway RSA key (random kid per run); served over HTTP by the nginx
//	            `jwks` service of docker-compose.loadtest.yml
//	users.json  {show, service, users:[{id, token, admission}]}
//
// Customer tokens: RS256, sub=user-N, realm_access.roles=[customer], the Keycloak
// realm issuer and audience seatflow-api, 2 h expiry. One `service` token
// (role service) is for the internal Reserve/Confirm calls. Each user also gets
// an admission token for the hot show, signed with the admission PRIVATE key read
// at run time from ADMISSION_PRIVATE_KEY_B64 or deploy/compose/.env; the key is
// never printed or written anywhere. All outputs are throwaway dev material.
package main

import (
	"bufio"
	"crypto"
	"crypto/ed25519"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"math/big"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"time"

	"seatflow/libs/platform/admission"
)

type config struct {
	Issuer, Audience, Show string
	Users                  int
	TTL                    time.Duration
	AdmissionKey           ed25519.PrivateKey
	Now                    time.Time
	// Key and Kid are optional (tests): by default a fresh RSA key and a random
	// kid are generated per run, so a cached JWKS from an earlier run never
	// matches the new tokens by kid and services re-fetch it.
	Key *rsa.PrivateKey
	Kid string
}

// User is one load-test identity.
type User struct {
	ID        string `json:"id"`
	Token     string `json:"token"`
	Admission string `json:"admission"`
}

// Doc is the content of users.json.
type Doc struct {
	Show    string `json:"show"`
	Service string `json:"service"`
	Users   []User `json:"users"`
}

type result struct {
	JWKS []byte
	Doc  Doc
}

func b64(b []byte) string { return base64.RawURLEncoding.EncodeToString(b) }

func signJWT(kid string, key *rsa.PrivateKey, claims map[string]any) (string, error) {
	hdr, _ := json.Marshal(map[string]string{"alg": "RS256", "typ": "JWT", "kid": kid})
	body, err := json.Marshal(claims)
	if err != nil {
		return "", err
	}
	signing := b64(hdr) + "." + b64(body)
	sum := sha256.Sum256([]byte(signing))
	sig, err := rsa.SignPKCS1v15(nil, key, crypto.SHA256, sum[:])
	if err != nil {
		return "", err
	}
	return signing + "." + b64(sig), nil
}

func generate(c config) (result, error) {
	switch {
	case c.Issuer == "" || c.Audience == "" || c.Show == "":
		return result{}, errors.New("issuer, audience and show are required")
	case c.Users < 1:
		return result{}, errors.New("users must be >= 1")
	case len(c.AdmissionKey) != ed25519.PrivateKeySize:
		return result{}, errors.New("a valid admission private key is required")
	case c.TTL <= 0:
		return result{}, errors.New("ttl must be positive")
	}
	if c.Now.IsZero() {
		c.Now = time.Now()
	}
	key, kid := c.Key, c.Kid
	if key == nil {
		var err error
		if key, err = rsa.GenerateKey(rand.Reader, 2048); err != nil {
			return result{}, err
		}
	}
	if kid == "" {
		var r [6]byte
		if _, err := rand.Read(r[:]); err != nil {
			return result{}, err
		}
		kid = "loadtest-" + hex.EncodeToString(r[:])
	}
	jwks, _ := json.Marshal(map[string]any{"keys": []map[string]string{{
		"kty": "RSA", "use": "sig", "alg": "RS256", "kid": kid,
		"n": b64(key.N.Bytes()), "e": b64(big.NewInt(int64(key.E)).Bytes()),
	}}})

	claims := func(sub, role string) map[string]any {
		return map[string]any{"iss": c.Issuer, "aud": c.Audience, "sub": sub,
			"iat": c.Now.Unix(), "exp": c.Now.Add(c.TTL).Unix(),
			"realm_access": map[string]any{"roles": []string{role}}}
	}
	svcClaims := claims("svc-loadtest", "service")
	svcClaims["azp"] = "seatflow-booking" // Seat admits only this client on the reservation API
	svc, err := signJWT(kid, key, svcClaims)
	if err != nil {
		return result{}, err
	}
	users := make([]User, c.Users)
	errs := make([]error, c.Users)
	var wg sync.WaitGroup
	next := make(chan int)
	for w := 0; w < runtime.NumCPU(); w++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for i := range next {
				id := fmt.Sprintf("user-%d", i+1)
				tok, err := signJWT(kid, key, claims(id, "customer"))
				if err != nil {
					errs[i] = err
					continue
				}
				adm, err := admission.Sign(c.AdmissionKey, admission.Claims{UserID: id, ShowID: c.Show, JTI: "lt-" + id,
					IssuedAt: c.Now, ExpiresAt: c.Now.Add(c.TTL)})
				if err != nil {
					errs[i] = err
					continue
				}
				users[i] = User{ID: id, Token: tok, Admission: adm}
			}
		}()
	}
	for i := 0; i < c.Users; i++ {
		next <- i
	}
	close(next)
	wg.Wait()
	if err := errors.Join(errs...); err != nil {
		return result{}, err
	}
	return result{JWKS: jwks, Doc: Doc{Show: c.Show, Service: svc, Users: users}}, nil
}

// dotEnv reads KEY=value pairs from the nearest deploy/compose/.env above the
// working directory (values are never printed).
func dotEnv() map[string]string {
	out := map[string]string{}
	dir, err := os.Getwd()
	if err != nil {
		return out
	}
	for {
		if f, err := os.Open(filepath.Join(dir, "deploy", "compose", ".env")); err == nil {
			defer f.Close()
			sc := bufio.NewScanner(f)
			sc.Buffer(make([]byte, 1<<16), 1<<20)
			for sc.Scan() {
				if k, v, ok := strings.Cut(strings.TrimSpace(sc.Text()), "="); ok && !strings.HasPrefix(k, "#") {
					out[strings.TrimSpace(k)] = strings.Trim(strings.TrimSpace(v), `"'`)
				}
			}
			return out
		}
		parent := filepath.Dir(dir)
		if parent == dir {
			return out
		}
		dir = parent
	}
}

func first(vs ...string) string {
	for _, v := range vs {
		if v != "" {
			return v
		}
	}
	return ""
}

func main() {
	if err := run(os.Args[1:]); err != nil {
		fmt.Fprintln(os.Stderr, "tokens:", err)
		os.Exit(1)
	}
}

func run(args []string) error {
	env := dotEnv()
	fs := flag.NewFlagSet("tokens", flag.ContinueOnError)
	users := fs.Int("users", 10000, "number of customer users")
	show := fs.String("show", first(os.Getenv("LOADTEST_SHOW"), "6c0a7f10-0000-4000-8000-000000000500"), "hot show id (a lower-case UUID; the Waiting Room requires that)")
	out := fs.String("out", ".generated", "output directory (relative to the working directory; run from loadtest/)")
	issuer := fs.String("issuer", os.Getenv("KEYCLOAK_ISSUER"), "token issuer (default: the Keycloak realm issuer of the Compose stack)")
	audience := fs.String("audience", first(os.Getenv("KEYCLOAK_AUDIENCE"), "seatflow-api"), "token audience")
	ttl := fs.Duration("ttl", 2*time.Hour, "token lifetime")
	if err := fs.Parse(args); err != nil {
		return err
	}
	if *issuer == "" {
		*issuer = "http://localhost:" + first(os.Getenv("KEYCLOAK_HOST_PORT"), env["KEYCLOAK_HOST_PORT"], "8080") + "/realms/seatflow"
	}
	raw, err := base64.StdEncoding.DecodeString(first(os.Getenv("ADMISSION_PRIVATE_KEY_B64"), env["ADMISSION_PRIVATE_KEY_B64"]))
	if err != nil || len(raw) != ed25519.PrivateKeySize {
		return errors.New("ADMISSION_PRIVATE_KEY_B64 missing or invalid (run make env, or set it in the environment)")
	}
	res, err := generate(config{Issuer: *issuer, Audience: *audience, Show: *show, Users: *users, TTL: *ttl, AdmissionKey: ed25519.PrivateKey(raw)})
	if err != nil {
		return err
	}
	if err := os.MkdirAll(*out, 0o755); err != nil {
		return err
	}
	doc, _ := json.Marshal(res.Doc)
	// users.json holds bearer tokens: owner-only, even though they are throwaway.
	if err := os.WriteFile(filepath.Join(*out, "users.json"), doc, 0o600); err != nil {
		return err
	}
	// jwks.json must be world-readable for the nginx container.
	if err := os.WriteFile(filepath.Join(*out, "jwks.json"), res.JWKS, 0o644); err != nil {
		return err
	}
	fmt.Printf("wrote %d users for show %s (issuer %s) to %s\n", *users, *show, *issuer, *out)
	return nil
}
