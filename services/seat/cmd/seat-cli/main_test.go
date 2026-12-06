package main

import (
	"strings"
	"testing"
)

func TestSeedShowRefusedWithoutDevFlag(t *testing.T) {
	for _, v := range []string{"", "0", "true"} {
		t.Setenv("SEAT_DEV_SEED", v)
		err := run([]string{"seed-show", "--show", "s1", "--seats", "10"})
		if err == nil || !strings.Contains(err.Error(), "SEAT_DEV_SEED=1") {
			t.Fatalf("SEAT_DEV_SEED=%q: want refusal, got %v", v, err)
		}
	}
}

func TestSeedShowArgValidation(t *testing.T) {
	t.Setenv("SEAT_DEV_SEED", "1")
	t.Setenv("SEAT_DB_URL", "")
	for _, args := range [][]string{
		{"seed-show"},
		{"seed-show", "--show", "s1", "--seats", "0"},
		{"seed-show", "--show", "s1"},
		{"bogus"},
	} {
		if err := run(args); err == nil {
			t.Fatalf("%v: expected error", args)
		}
	}
}
