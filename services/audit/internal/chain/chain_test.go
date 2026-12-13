package chain_test

import (
	"strings"
	"testing"

	"seatflow/services/audit/internal/chain"
)

func TestCanonicalIgnoresKeyOrderAndSpacing(t *testing.T) {
	a, _ := chain.Canonical([]byte(`{"b":2, "a":{"y":1,"x":"<&>"}}`))
	b, _ := chain.Canonical([]byte(`{"a":{"x":"<&>","y":1},"b":2}`))
	if string(a) != string(b) || string(a) != `{"a":{"x":"<&>","y":1},"b":2}` {
		t.Fatalf("got %s / %s", a, b)
	}
}

func TestCanonicalKeepsLargeIntegers(t *testing.T) {
	got, _ := chain.Canonical([]byte(`{"n":9007199254740993}`))
	if string(got) != `{"n":9007199254740993}` {
		t.Fatalf("got %s", got)
	}
}

func TestCanonicalScrubsForbiddenKeys(t *testing.T) {
	got, _ := chain.Canonical([]byte(`{"payload":{"cardToken":"tok_1","nested":[{"email":"a@b.c"}]}}`))
	if strings.Contains(string(got), "tok_1") || strings.Contains(string(got), "a@b.c") {
		t.Fatalf("sensitive value kept: %s", got)
	}
}

func TestCanonicalRejectsInvalidJSON(t *testing.T) {
	if _, err := chain.Canonical([]byte(`not json`)); err == nil {
		t.Fatal("want error")
	}
}

func TestHashChangesWithPreviousHashAndContent(t *testing.T) {
	h1 := chain.Hash(chain.Genesis, []byte(`{"a":1}`))
	if len(h1) != 64 || h1 == chain.Hash(h1, []byte(`{"a":1}`)) || h1 == chain.Hash(chain.Genesis, []byte(`{"a":2}`)) {
		t.Fatal("hash does not depend on both inputs")
	}
}

// Pins the formula SHA-256(previous_hash + canonical_event): stored chains must stay verifiable.
// The expected value was computed with sha256sum over 64 zeros followed by {"a":1}.
func TestHashKnownValue(t *testing.T) {
	if got := chain.Hash(chain.Genesis, []byte(`{"a":1}`)); got != "fc6cee09194dd2578bd7664604fcb72a539066fd34544cea0009c43eb6cdc289" {
		t.Fatalf("got %s", got)
	}
}

func TestGapIsCanonical(t *testing.T) {
	got := string(chain.Gap("seat", "s1", 2, 3))
	want := `{"aggregateId":"s1","fromSeq":2,"producer":"seat","toSeq":3,"type":"GAP"}`
	if got != want {
		t.Fatalf("got %s", got)
	}
}
