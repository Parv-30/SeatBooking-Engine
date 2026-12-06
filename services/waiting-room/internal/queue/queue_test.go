package queue

import (
	"context"
	"errors"
	"testing"
	"time"

	"github.com/redis/go-redis/v9"
)

// Redis unreachable: every operation fails closed with ErrUnavailable, quickly.
func TestRedisDownFailsClosed(t *testing.T) {
	rdb := redis.NewClient(&redis.Options{Addr: "127.0.0.1:1", DialTimeout: 200 * time.Millisecond, MaxRetries: -1})
	defer rdb.Close()
	q := New(rdb, Config{OpTimeout: time.Second, JoinRatePerSec: 2, QueueMaxLen: 10, HeartbeatTTL: time.Second,
		RejoinCooldown: time.Second, QueueMaxAge: time.Hour, AdmissionTTL: time.Minute})
	ctx := context.Background()
	show := "6f1c2a52-0d0e-4a64-9a39-5b0b3b6f2c11"
	start := time.Now()
	if _, err := q.Join(ctx, show, "u"); !errors.Is(err, ErrUnavailable) {
		t.Fatalf("join: %v", err)
	}
	if _, err := q.Status(ctx, show, "u"); !errors.Is(err, ErrUnavailable) {
		t.Fatalf("status: %v", err)
	}
	if _, err := q.Leave(ctx, show, "u"); !errors.Is(err, ErrUnavailable) {
		t.Fatalf("leave: %v", err)
	}
	if _, err := q.Revoke(ctx, show, "u"); !errors.Is(err, ErrUnavailable) {
		t.Fatalf("revoke: %v", err)
	}
	if _, err := q.Admit(ctx, show, "o", 0, time.Second, nil); !errors.Is(err, ErrUnavailable) {
		t.Fatalf("admit: %v", err)
	}
	if time.Since(start) > 5*time.Second {
		t.Fatal("failures were not fast")
	}
}

func TestAdmitNeedsOneJTIPerSlot(t *testing.T) {
	q := New(redis.NewClient(&redis.Options{Addr: "127.0.0.1:1"}), Config{OpTimeout: time.Second})
	if _, err := q.Admit(context.Background(), "s", "o", 2, time.Second, []string{"a"}); err == nil || errors.Is(err, ErrUnavailable) {
		t.Fatalf("want argument error, got %v", err)
	}
}

func TestRevokedKeyFormatMatchesSeat(t *testing.T) {
	// Seat reads "wr:{" + showID + "}:revoked:" + jti (seat hold/idem.go).
	if got := RevokedKey("S1", "J1"); got != "wr:{S1}:revoked:J1" {
		t.Fatal(got)
	}
}
