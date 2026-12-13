// Package chain is the pure part of the audit trail: canonical form, hashing and
// the search columns of an event. It touches no database and no network.
package chain

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"strings"
)

// Kind says why a row is in a chain.
type Kind string

const (
	EVENT    Kind = "EVENT"    // the event that was next in aggregateSeq order
	GAP      Kind = "GAP"      // sequence numbers that never arrived in time
	LATE     Kind = "LATE"     // arrived after a GAP had covered its sequence
	CONFLICT Kind = "CONFLICT" // a second event for a sequence that already has one
)

// Genesis is previous_hash of the first row of a chain.
var Genesis = strings.Repeat("0", 64)

// forbidden keys hold card data or contact data.
var forbidden = map[string]bool{"cardNumber": true, "pan": true, "cvv": true, "cvc": true, "cardToken": true,
	"email": true, "name": true, "contactEmail": true, "contactName": true, "token": true}

// Canonical re-encodes raw with sorted keys, no HTML escaping and numbers kept as written; values of
// forbidden keys are replaced, so card data and contact data never reach a row.
func Canonical(raw []byte) ([]byte, error) {
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.UseNumber()
	var doc any
	if err := dec.Decode(&doc); err != nil {
		return nil, fmt.Errorf("canonical: %w", err)
	}
	scrub(doc)
	var buf bytes.Buffer
	enc := json.NewEncoder(&buf)
	enc.SetEscapeHTML(false)
	if err := enc.Encode(doc); err != nil {
		return nil, fmt.Errorf("canonical: %w", err)
	}
	return bytes.TrimSuffix(buf.Bytes(), []byte("\n")), nil
}

func scrub(v any) {
	switch t := v.(type) {
	case map[string]any:
		for k, c := range t {
			if forbidden[k] {
				t[k] = "***"
				continue
			}
			scrub(c)
		}
	case []any:
		for _, c := range t {
			scrub(c)
		}
	}
}

// Hash is SHA-256(previous_hash + canonical_event), hex.
func Hash(prev string, canonical []byte) string {
	h := sha256.New()
	h.Write([]byte(prev))
	h.Write(canonical)
	return hex.EncodeToString(h.Sum(nil))
}

// Gap is the canonical content of a GAP row.
func Gap(producer, aggregateID string, from, to int64) []byte {
	raw, _ := json.Marshal(map[string]any{"type": "GAP", "producer": producer, "aggregateId": aggregateID,
		"fromSeq": from, "toSeq": to}) // strings and integers only: cannot fail
	b, _ := Canonical(raw)
	return b
}
