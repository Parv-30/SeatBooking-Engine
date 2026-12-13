package main

import (
	"bytes"
	"crypto/ed25519"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"strings"
	"testing"
)

func TestAdmissionOutputUnchanged(t *testing.T) {
	var b bytes.Buffer
	if err := printAdmission(&b); err != nil {
		t.Fatal(err)
	}
	lines := strings.Split(strings.TrimSpace(b.String()), "\n")
	if len(lines) != 2 || !strings.HasPrefix(lines[0], "ADMISSION_PRIVATE_KEY_B64=") ||
		!strings.HasPrefix(lines[1], "ADMISSION_PUBLIC_KEY_B64=") {
		t.Fatalf("unexpected admission output: %d lines", len(lines))
	}
}

func TestTicketRingRoundTrip(t *testing.T) {
	var b bytes.Buffer
	if err := printTicketRing(&b); err != nil {
		t.Fatal(err)
	}
	out := strings.TrimSpace(b.String())
	if strings.Contains(out, "\n") || !strings.HasPrefix(out, "TICKET_KEYS_JSON_B64=") {
		t.Fatal("want exactly one TICKET_KEYS_JSON_B64= line")
	}
	raw, err := base64.StdEncoding.DecodeString(strings.TrimPrefix(out, "TICKET_KEYS_JSON_B64="))
	if err != nil {
		t.Fatal(err)
	}
	var ring ticketRing
	if err := json.Unmarshal(raw, &ring); err != nil {
		t.Fatal(err)
	}
	k, ok := ring.Keys[ring.Active]
	if !ok || ring.Active != "k1" {
		t.Fatalf("active key %q missing from ring", ring.Active)
	}
	der8, err := base64.StdEncoding.DecodeString(k.Private)
	if err != nil {
		t.Fatal(err)
	}
	derPub, err := base64.StdEncoding.DecodeString(k.Public)
	if err != nil {
		t.Fatal(err)
	}
	privAny, err := x509.ParsePKCS8PrivateKey(der8)
	if err != nil {
		t.Fatal(err)
	}
	pubAny, err := x509.ParsePKIXPublicKey(derPub)
	if err != nil {
		t.Fatal(err)
	}
	priv, pub := privAny.(ed25519.PrivateKey), pubAny.(ed25519.PublicKey)
	msg := []byte("seatflow-ticket-v1|x|k1")
	if !ed25519.Verify(pub, msg, ed25519.Sign(priv, msg)) {
		t.Fatal("signature made with the private key does not verify with the public key")
	}
}

func TestTicketRingsDiffer(t *testing.T) {
	var a, b bytes.Buffer
	if err := printTicketRing(&a); err != nil {
		t.Fatal(err)
	}
	if err := printTicketRing(&b); err != nil {
		t.Fatal(err)
	}
	if a.String() == b.String() {
		t.Fatal("two runs produced the same key")
	}
}

func TestAuditKey(t *testing.T) {
	var b bytes.Buffer
	if err := printAuditKey(&b); err != nil {
		t.Fatal(err)
	}
	out := strings.TrimSpace(b.String())
	if strings.Contains(out, "\n") || !strings.HasPrefix(out, "AUDIT_CHECKPOINT_KEY_B64=") {
		t.Fatal("want exactly one AUDIT_CHECKPOINT_KEY_B64= line")
	}
	raw, err := base64.StdEncoding.DecodeString(strings.TrimPrefix(out, "AUDIT_CHECKPOINT_KEY_B64="))
	if err != nil || len(raw) != ed25519.PrivateKeySize {
		t.Fatalf("want %d key bytes, got %d (%v)", ed25519.PrivateKeySize, len(raw), err)
	}
}
