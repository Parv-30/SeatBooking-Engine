package verify

import (
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"os"
	"path/filepath"
	"slices"
	"testing"
	"time"
)

func key(t *testing.T) (ed25519.PublicKey, ed25519.PrivateKey) {
	t.Helper()
	pub, priv, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	return pub, priv
}

func head(agg string, index int64, hash string) Head {
	return Head{Producer: "booking", AggregateID: agg, ChainIndex: index, Hash: hash}
}

func write(t *testing.T, path string, priv ed25519.PrivateKey, heads ...Head) int {
	t.Helper()
	n, err := writeHeads(context.Background(), path, priv, func(context.Context) ([]Head, error) { return heads, nil })
	if err != nil {
		t.Fatal(err)
	}
	return n
}

func load(t *testing.T, path string, pub ed25519.PublicKey) ([]Checkpoint, []Break) {
	t.Helper()
	cps, breaks, err := LoadCheckpoints(path, pub)
	if err != nil {
		t.Fatal(err)
	}
	return cps, breaks
}

func TestSignLoadAndOnlyMovedChains(t *testing.T) {
	pub, priv := key(t)
	path := filepath.Join(t.TempDir(), "c.jsonl")
	if cps, breaks := load(t, path, pub); len(cps)+len(breaks) != 0 {
		t.Fatal("a missing file is not empty")
	}
	if n := write(t, path, priv, head("b1", 1, "a"), head("b2", 1, "b")); n != 2 {
		t.Fatalf("first: %d", n)
	}
	if n := write(t, path, priv, head("b1", 2, "c"), head("b2", 1, "b")); n != 1 {
		t.Fatalf("second: %d", n)
	}
	cps, breaks := load(t, path, pub)
	if len(breaks) != 0 || len(cps) != 2 {
		t.Fatalf("got %+v %+v", cps, breaks)
	}
	if cps[0].N != 1 || cps[1].N != 2 || cps[0].Prev != "" || cps[1].Prev != cps[0].Signature ||
		!slices.Equal(cps[1].Heads, []Head{head("b1", 2, "c")}) {
		t.Fatalf("got %+v", cps)
	}
	otherPub, _ := key(t)
	if _, breaks := load(t, path, otherPub); len(breaks) != 2 || breaks[0].Reason != "SIGNATURE" {
		t.Fatalf("another key: %+v", breaks)
	}
}

// A crash mid-append leaves half a line: it is not a break, and the next write replaces it.
func TestHalfWrittenLine(t *testing.T) {
	pub, priv := key(t)
	path := filepath.Join(t.TempDir(), "c.jsonl")
	write(t, path, priv, head("b1", 1, "a"))
	f, err := os.OpenFile(path, os.O_APPEND|os.O_WRONLY, 0o600)
	if err != nil {
		t.Fatal(err)
	}
	_, _ = f.WriteString(`{"n":2,"at":`)
	_ = f.Close()
	if cps, breaks := load(t, path, pub); len(cps) != 1 || len(breaks) != 0 {
		t.Fatalf("got %+v %+v", cps, breaks)
	}
	write(t, path, priv, head("b1", 2, "b"))
	if cps, breaks := load(t, path, pub); len(cps) != 2 || len(breaks) != 0 {
		t.Fatalf("got %+v %+v", cps, breaks)
	}
}

func TestLock(t *testing.T) {
	_, priv := key(t)
	path := filepath.Join(t.TempDir(), "c.jsonl")
	lock := path + ".lock"
	if err := os.WriteFile(lock, nil, 0o600); err != nil {
		t.Fatal(err)
	}
	heads := func(context.Context) ([]Head, error) { return []Head{head("b1", 1, "a")}, nil }
	ctx, cancel := context.WithTimeout(context.Background(), 200*time.Millisecond)
	defer cancel()
	if _, err := writeHeads(ctx, path, priv, heads); err == nil {
		t.Fatal("wrote while another writer held the lock")
	}
	old := time.Now().Add(-2 * time.Minute)
	if err := os.Chtimes(lock, old, old); err != nil {
		t.Fatal(err)
	}
	write(t, path, priv, head("b1", 1, "a")) // a stale lock is ignored
	if _, err := os.Stat(lock); !os.IsNotExist(err) {
		t.Fatal("lock was left behind")
	}
}
