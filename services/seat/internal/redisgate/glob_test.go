package redisgate

import (
	"errors"
	"testing"
)

func TestGlobEscape(t *testing.T) {
	for in, want := range map[string]string{
		`plain-1`:  `plain-1`,
		`a*b`:      `a\*b`,
		`a?b`:      `a\?b`,
		`a[b]`:     `a\[b\]`,
		`a\b`:      `a\\b`,
		`\*`:       `\\\*`,
		`x\[y\]*?`: `x\\\[y\\\]\*\?`,
	} {
		if got := globEscape(in); got != want {
			t.Errorf("globEscape(%q)=%q want %q", in, got, want)
		}
	}
}

func TestCheckIDRejectsBackslash(t *testing.T) {
	if err := checkID("showID", `a\b`); !errors.Is(err, ErrBadIdentifier) {
		t.Fatalf("got %v", err)
	}
}
