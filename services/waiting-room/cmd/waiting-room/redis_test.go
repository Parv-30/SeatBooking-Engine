package main

import (
	"context"
	"net"
	"testing"
	"time"

	"github.com/redis/go-redis/v9"

	"seatflow/services/waiting-room/internal/config"
)

// A per-call context deadline (the services' OpTimeouts) must apply to the Redis
// round trip. Against a server that accepts and never replies, a call with a
// 200ms deadline returns in about 200ms, not after the client-wide 2s read
// timeout (multiplied by retries).
func TestRedisCallHonoursContextDeadlineOnBlackhole(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			defer c.Close()
		}
	}()
	rdb := redis.NewClient(redisOptions(config.Config{RedisAddr: ln.Addr().String(), RedisPoolSize: 5, RedisOpTimeout: 2 * time.Second}))
	defer rdb.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 200*time.Millisecond)
	defer cancel()
	start := time.Now()
	err = rdb.Ping(ctx).Err()
	if err == nil {
		t.Fatal("ping against a blackhole succeeded")
	}
	if d := time.Since(start); d > 900*time.Millisecond {
		t.Fatalf("call took %v with a 200ms context deadline (client read timeout 2s): %v", d, err)
	}
	if o := redisOptions(config.Config{RedisPoolSize: 7}); o.MaxRetries != 1 || o.PoolSize != 7 || o.PoolTimeout != time.Second || !o.ContextTimeoutEnabled {
		t.Fatalf("unexpected redis options %+v", o)
	}
}
