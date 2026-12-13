package main

import "testing"

func TestRedisAddr(t *testing.T) {
	t.Setenv("REDIS_ADDR", "")
	t.Setenv("REDIS_HOST_PORT", "")
	for _, c := range []struct {
		name string
		env  map[string]string
		want string
	}{
		{"default", nil, "127.0.0.1:6379"},
		{"published port of a second stack", map[string]string{"REDIS_HOST_PORT": "16379"}, "127.0.0.1:16379"},
		{"explicit address wins", map[string]string{"REDIS_HOST_PORT": "16379", "REDIS_ADDR": "redis:6379"}, "redis:6379"},
	} {
		if got := redisAddr(c.env); got != c.want {
			t.Errorf("%s: got %q, want %q", c.name, got, c.want)
		}
	}
}
