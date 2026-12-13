// Command devkeys prints fresh Ed25519 keys as KEY=value lines suitable for deploy/compose/.env. Dev only.
//
// Without flags it prints the admission-token key pair. With -ticket it prints the ticket signing key ring
// (TICKET_KEYS_JSON_B64) instead, with -audit the audit checkpoint key (AUDIT_CHECKPOINT_KEY_B64).
package main

import (
	"crypto/ed25519"
	"crypto/rand"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"os"
)

type ticketKey struct {
	Private string `json:"private"`
	Public  string `json:"public"`
}

type ticketRing struct {
	Active string               `json:"active"`
	Keys   map[string]ticketKey `json:"keys"`
}

func main() {
	ticket := flag.Bool("ticket", false, "print the ticket signing key ring (TICKET_KEYS_JSON_B64) instead of the admission keys")
	audit := flag.Bool("audit", false, "print the audit checkpoint signing key (AUDIT_CHECKPOINT_KEY_B64) instead of the admission keys")
	flag.Parse()
	var err error
	switch {
	case *ticket:
		err = printTicketRing(os.Stdout)
	case *audit:
		err = printAuditKey(os.Stdout)
	default:
		err = printAdmission(os.Stdout)
	}
	if err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}

func printAdmission(w io.Writer) error {
	pub, priv, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		return err
	}
	fmt.Fprintf(w, "ADMISSION_PRIVATE_KEY_B64=%s\n", base64.StdEncoding.EncodeToString(priv))
	fmt.Fprintf(w, "ADMISSION_PUBLIC_KEY_B64=%s\n", base64.StdEncoding.EncodeToString(pub))
	return nil
}

// printAuditKey writes the private key only: the Audit Service derives the public half to verify.
func printAuditKey(w io.Writer) error {
	_, priv, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		return err
	}
	fmt.Fprintf(w, "AUDIT_CHECKPOINT_KEY_B64=%s\n", base64.StdEncoding.EncodeToString(priv))
	return nil
}

// printTicketRing writes a one-key ring: {"active":"k1","keys":{"k1":{"private":<PKCS8>,"public":<X.509>}}},
// base64 of the JSON, which is what Booking's TicketKeyRing reads.
func printTicketRing(w io.Writer) error {
	pub, priv, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		return err
	}
	der8, err := x509.MarshalPKCS8PrivateKey(priv)
	if err != nil {
		return err
	}
	derPub, err := x509.MarshalPKIXPublicKey(pub)
	if err != nil {
		return err
	}
	ring := ticketRing{Active: "k1", Keys: map[string]ticketKey{"k1": {
		Private: base64.StdEncoding.EncodeToString(der8),
		Public:  base64.StdEncoding.EncodeToString(derPub),
	}}}
	raw, err := json.Marshal(ring)
	if err != nil {
		return err
	}
	fmt.Fprintf(w, "TICKET_KEYS_JSON_B64=%s\n", base64.StdEncoding.EncodeToString(raw))
	return nil
}
