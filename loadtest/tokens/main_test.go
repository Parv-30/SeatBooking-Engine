package main

import (
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"crypto/rsa"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"seatflow/libs/platform/admission"
	"seatflow/libs/platform/authn"
)

func TestGenerateTokensAcceptedByServiceVerifiers(t *testing.T) {
	pub, priv, _ := ed25519.GenerateKey(rand.Reader)
	now := time.Now()
	cfg := config{Issuer: "http://localhost:8081/realms/seatflow", Audience: "seatflow-api", Show: "6c0a7f10-0000-4000-8000-000000000500",
		Users: 25, TTL: 2 * time.Hour, AdmissionKey: priv, Now: now}
	out, err := generate(cfg)
	if err != nil {
		t.Fatal(err)
	}
	if len(out.Doc.Users) != 25 || out.Doc.Users[0].ID != "user-1" || out.Doc.Users[24].ID != "user-25" {
		t.Fatalf("unexpected users: %d", len(out.Doc.Users))
	}
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write(out.JWKS)
	}))
	defer srv.Close()
	v, err := authn.New(authn.Config{Issuer: cfg.Issuer, JWKSURL: srv.URL, Audience: cfg.Audience})
	if err != nil {
		t.Fatal(err)
	}
	ctx := context.Background()
	u, err := v.Verify(ctx, out.Doc.Users[6].Token)
	if err != nil || u.ID != "user-7" || !u.HasRole("customer") || u.HasRole("service") {
		t.Fatalf("customer token: %+v %v", u, err)
	}
	s, err := v.Verify(ctx, out.Doc.Service)
	if err != nil || !s.HasRole("service") || s.HasRole("customer") || s.Client != "seatflow-booking" {
		t.Fatalf("service token: %+v %v", s, err)
	}
	c, err := admission.Verify(pub, out.Doc.Users[6].Admission, now)
	if err != nil || c.UserID != "user-7" || c.ShowID != cfg.Show {
		t.Fatalf("admission token: %+v %v", c, err)
	}
	if _, err := admission.Verify(pub, out.Doc.Users[6].Admission, now.Add(3*time.Hour)); err == nil {
		t.Fatal("admission token must expire")
	}
}

// The wrong-issuer token must be rejected for the issuer, not because it was
// signed by an unknown key: it reuses the same RSA key and kid, and the
// control token (right issuer, same key) is accepted.
func TestWrongIssuerRejectedForTheIssuer(t *testing.T) {
	_, priv, _ := ed25519.GenerateKey(rand.Reader)
	key, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		t.Fatal(err)
	}
	cfg := config{Issuer: "http://localhost:8081/realms/seatflow", Audience: "seatflow-api", Show: "6c0a7f10-0000-4000-8000-000000000500",
		Users: 1, TTL: time.Hour, AdmissionKey: priv, Now: time.Now(), Key: key, Kid: "k1"}
	good, err := generate(cfg)
	if err != nil {
		t.Fatal(err)
	}
	cfg.Issuer = "http://other"
	bad, err := generate(cfg)
	if err != nil {
		t.Fatal(err)
	}
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { _, _ = w.Write(good.JWKS) }))
	defer srv.Close()
	v, err := authn.New(authn.Config{Issuer: "http://localhost:8081/realms/seatflow", JWKSURL: srv.URL, Audience: "seatflow-api"})
	if err != nil {
		t.Fatal(err)
	}
	if _, err := v.Verify(context.Background(), good.Doc.Users[0].Token); err != nil {
		t.Fatalf("control token with the same key must verify: %v", err)
	}
	_, err = v.Verify(context.Background(), bad.Doc.Users[0].Token)
	if err == nil || !strings.Contains(err.Error(), "issuer") {
		t.Fatalf("want an issuer rejection, got %v", err)
	}
}

func TestEachRunUsesAFreshKid(t *testing.T) {
	_, priv, _ := ed25519.GenerateKey(rand.Reader)
	cfg := config{Issuer: "i", Audience: "a", Show: "s", Users: 1, TTL: time.Hour, AdmissionKey: priv}
	a, _ := generate(cfg)
	b, _ := generate(cfg)
	if string(a.JWKS) == string(b.JWKS) || !strings.Contains(string(a.JWKS), `"kid":"loadtest-`) {
		t.Fatal("kid must differ between runs")
	}
}

func TestGenerateRejectsBadConfig(t *testing.T) {
	_, priv, _ := ed25519.GenerateKey(rand.Reader)
	for _, c := range []config{
		{Issuer: "", Audience: "a", Show: "s", Users: 1, TTL: time.Hour, AdmissionKey: priv},
		{Issuer: "i", Audience: "a", Show: "s", Users: 0, TTL: time.Hour, AdmissionKey: priv},
		{Issuer: "i", Audience: "a", Show: "s", Users: 1, TTL: time.Hour},
	} {
		if _, err := generate(c); err == nil {
			t.Errorf("config %+v must be rejected", c)
		}
	}
}

// Booking takes the ticket's contact from the name and email claims of the customer token.
func TestCustomerTokensCarryNameAndEmail(t *testing.T) {
	_, priv, _ := ed25519.GenerateKey(rand.Reader)
	out, err := generate(config{Issuer: "i", Audience: "a", Show: "s", Users: 2, TTL: time.Hour, AdmissionKey: priv})
	if err != nil {
		t.Fatal(err)
	}
	payload := func(token string) map[string]any {
		t.Helper()
		raw, err := base64.RawURLEncoding.DecodeString(strings.Split(token, ".")[1])
		if err != nil {
			t.Fatal(err)
		}
		var claims map[string]any
		if err := json.Unmarshal(raw, &claims); err != nil {
			t.Fatal(err)
		}
		return claims
	}
	c := payload(out.Doc.Users[1].Token)
	if c["name"] != "Load Test user-2" || c["email"] != "user-2@loadtest.invalid" {
		t.Fatalf("name=%v email=%v", c["name"], c["email"])
	}
	if s := payload(out.Doc.Service); s["name"] != nil || s["email"] != nil {
		t.Fatalf("the service token has no contact: %v", s)
	}
}

func TestMergedKeysArePublishedBesideTheMintedOne(t *testing.T) {
	_, priv, _ := ed25519.GenerateKey(rand.Reader)
	realm := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write([]byte(`{"keys":[{"kty":"RSA","use":"sig","alg":"RS256","kid":"realm","n":"AQAB","e":"AQAB"}]}`))
	}))
	defer realm.Close()
	extra, err := fetchKeys(realm.URL)
	if err != nil {
		t.Fatal(err)
	}
	out, err := generate(config{Issuer: "i", Audience: "a", Show: "s", Users: 1, TTL: time.Hour, AdmissionKey: priv, MergeKeys: extra})
	if err != nil {
		t.Fatal(err)
	}
	var doc struct {
		Keys []struct{ Kid string } `json:"keys"`
	}
	if err := json.Unmarshal(out.JWKS, &doc); err != nil {
		t.Fatal(err)
	}
	if len(doc.Keys) != 2 || !strings.HasPrefix(doc.Keys[0].Kid, "loadtest-") || doc.Keys[1].Kid != "realm" {
		t.Fatalf("keys: %+v", doc.Keys)
	}
	empty := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { _, _ = w.Write([]byte(`{}`)) }))
	defer empty.Close()
	if _, err := fetchKeys(empty.URL); err == nil {
		t.Fatal("a document without keys must be an error")
	}
}

func TestDotEnvReadsTheSelectedEnvFile(t *testing.T) {
	file := filepath.Join(t.TempDir(), "load.env")
	if err := os.WriteFile(file, []byte("# c\nKEYCLOAK_HOST_PORT=18080\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	if got := dotEnv(file)["KEYCLOAK_HOST_PORT"]; got != "18080" {
		t.Fatalf("got %q", got)
	}
}

// The checkout run prices every seat seat-cli seeds for the hot show (A1..Y20).
func TestLoadTestPricingCoversTheHotShow(t *testing.T) {
	raw, err := os.ReadFile(filepath.Join("..", "pricing-loadtest.json"))
	if err != nil {
		t.Fatal(err)
	}
	var doc struct {
		Shows map[string]struct {
			Tiers     map[string]int64  `json:"tiers"`
			SeatTiers map[string]string `json:"seatTiers"`
		} `json:"shows"`
	}
	if err := json.Unmarshal(raw, &doc); err != nil {
		t.Fatal(err)
	}
	show := doc.Shows["6c0a7f10-0000-4000-8000-000000000500"]
	if len(show.SeatTiers) != 500 {
		t.Fatalf("%d seats", len(show.SeatTiers))
	}
	for i := 0; i < 500; i++ {
		seat := fmt.Sprintf("%c%d", 'A'+i/20, i%20+1)
		if show.Tiers[show.SeatTiers[seat]] <= 0 {
			t.Fatalf("seat %s has no price", seat)
		}
	}
}
