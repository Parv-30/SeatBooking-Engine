package main

import (
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"crypto/rsa"
	"net/http"
	"net/http/httptest"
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
