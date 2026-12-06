// Command devkeys prints a fresh Ed25519 key pair for admission tokens as
// KEY=value lines suitable for deploy/compose/.env. Dev only.
package main

import (
	"crypto/ed25519"
	"crypto/rand"
	"encoding/base64"
	"fmt"
	"os"
)

func main() {
	pub, priv, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
	fmt.Printf("ADMISSION_PRIVATE_KEY_B64=%s\n", base64.StdEncoding.EncodeToString(priv))
	fmt.Printf("ADMISSION_PUBLIC_KEY_B64=%s\n", base64.StdEncoding.EncodeToString(pub))
}
