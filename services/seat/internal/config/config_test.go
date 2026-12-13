package config

import (
	"strings"
	"testing"
	"time"
)

func env(m map[string]string) func(string) string { return func(k string) string { return m[k] } }

func base() map[string]string {
	return map[string]string{
		"SEAT_DB_URL": "postgres://x", "REDIS_ADDR": "r:6379", "KAFKA_BROKERS": "a:9092, b:9092",
		"KEYCLOAK_ISSUER": "http://k/realms/s", "KEYCLOAK_JWKS_URL": "http://k/jwks", "ADMISSION_PUBLIC_KEY_B64": "AAAA",
	}
}

func TestLoadFrom(t *testing.T) {
	tests := []struct {
		name    string
		mut     func(map[string]string)
		wantErr string
		check   func(*testing.T, Config)
	}{
		{"defaults", func(map[string]string) {}, "", func(t *testing.T, c Config) {
			if c.HoldTTL != 5*time.Minute || c.ReserveBase != 10*time.Minute || c.ReserveHardCap != 15*time.Minute ||
				c.ReservingTTL != 10*time.Second || c.MaxSeats != 6 || c.ListenAddr != ":8080" {
				t.Fatalf("bad defaults: %+v", c)
			}
			if len(c.KafkaBrokers) != 2 || c.KafkaBrokers[1] != "b:9092" {
				t.Fatalf("brokers: %v", c.KafkaBrokers)
			}
		}},
		{"pool defaults", func(map[string]string) {}, "", func(t *testing.T, c Config) {
			if c.DBMaxConns != 40 || c.DBHoldMaxConns != 20 || c.RedisPoolSize != 200 {
				t.Fatalf("%+v", c)
			}
		}},
		{"pool overrides", func(m map[string]string) {
			m["SEAT_DB_MAX_CONNS"], m["SEAT_DB_HOLD_MAX_CONNS"], m["REDIS_POOL_SIZE"] = "10", "5", "50"
		}, "", func(t *testing.T, c Config) {
			if c.DBMaxConns != 10 || c.DBHoldMaxConns != 5 || c.RedisPoolSize != 50 {
				t.Fatalf("%+v", c)
			}
		}},
		{"main pool needs 2 connections", func(m map[string]string) { m["SEAT_DB_MAX_CONNS"] = "1" }, "SEAT_DB_MAX_CONNS", nil},
		{"feed defaults", func(map[string]string) {}, "", func(t *testing.T, c Config) {
			if c.FeedMaxSockets != 20000 || c.FeedMaxSocketsPerUser != 5 || len(c.FeedAllowedOrigins) != 0 {
				t.Fatalf("%+v", c)
			}
		}},
		{"feed overrides", func(m map[string]string) {
			m["FEED_MAX_SOCKETS"] = "10"
			m["FEED_MAX_SOCKETS_PER_USER"] = "2"
			m["FEED_ALLOWED_ORIGINS"] = "app.example.com, *.example.org,"
		}, "", func(t *testing.T, c Config) {
			if c.FeedMaxSockets != 10 || c.FeedMaxSocketsPerUser != 2 || len(c.FeedAllowedOrigins) != 2 || c.FeedAllowedOrigins[1] != "*.example.org" {
				t.Fatalf("%+v", c)
			}
		}},
		{"bad feed limit", func(m map[string]string) { m["FEED_MAX_SOCKETS_PER_USER"] = "0" }, "FEED_MAX_SOCKETS_PER_USER", nil},
		{"sweep interval default", func(map[string]string) {}, "", func(t *testing.T, c Config) {
			if c.SweepInterval != 5*time.Second {
				t.Fatalf("%+v", c)
			}
		}},
		{"sweep interval override", func(m map[string]string) { m["SWEEP_INTERVAL"] = "250ms" }, "", func(t *testing.T, c Config) {
			if c.SweepInterval != 250*time.Millisecond {
				t.Fatalf("%+v", c)
			}
		}},
		{"bad sweep interval", func(m map[string]string) { m["SWEEP_INTERVAL"] = "0s" }, "SWEEP_INTERVAL", nil},
		{"overrides", func(m map[string]string) { m["HOLD_TTL"] = "30s"; m["MAX_SEATS"] = "4" }, "", func(t *testing.T, c Config) {
			if c.HoldTTL != 30*time.Second || c.MaxSeats != 4 {
				t.Fatalf("%+v", c)
			}
		}},
		{"missing required", func(m map[string]string) { delete(m, "SEAT_DB_URL") }, "SEAT_DB_URL is required", nil},
		{"bad duration", func(m map[string]string) { m["HOLD_TTL"] = "abc" }, "HOLD_TTL", nil},
		{"cap below base", func(m map[string]string) { m["RESERVE_HARD_CAP"] = "1m" }, "RESERVE_HARD_CAP", nil},
		{"bad max seats", func(m map[string]string) { m["MAX_SEATS"] = "0" }, "MAX_SEATS", nil},
		{"max seats above 6", func(m map[string]string) { m["MAX_SEATS"] = "7" }, "MAX_SEATS", nil},
		{"max seats 6 ok", func(m map[string]string) { m["MAX_SEATS"] = "6" }, "", func(t *testing.T, c Config) {
			if c.MaxSeats != 6 {
				t.Fatalf("%+v", c)
			}
		}},
		{"hold concurrency default", func(map[string]string) {}, "", func(t *testing.T, c Config) {
			if c.HoldConcurrencyPerShow != 512 || c.KeycloakAudience != "seatflow-api" || c.RunMigrations {
				t.Fatalf("%+v", c)
			}
		}},
		{"hold concurrency override", func(m map[string]string) {
			m["HOLD_CONCURRENCY_PER_SHOW"] = "64"
			m["SEAT_RUN_MIGRATIONS"] = "1"
		}, "", func(t *testing.T, c Config) {
			if c.HoldConcurrencyPerShow != 64 || !c.RunMigrations {
				t.Fatalf("%+v", c)
			}
		}},
		{"bad hold concurrency", func(m map[string]string) { m["HOLD_CONCURRENCY_PER_SHOW"] = "0" }, "HOLD_CONCURRENCY_PER_SHOW", nil},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			m := base()
			tt.mut(m)
			c, err := LoadFrom(env(m))
			if tt.wantErr != "" {
				if err == nil || !strings.Contains(err.Error(), tt.wantErr) {
					t.Fatalf("want error containing %q, got %v", tt.wantErr, err)
				}
				return
			}
			if err != nil {
				t.Fatal(err)
			}
			tt.check(t, c)
		})
	}
}

func TestReservationCallers(t *testing.T) {
	for val, want := range map[string]string{"": "seatflow-booking", "seatflow-booking, other": "seatflow-booking|other"} {
		m := base()
		m["SEAT_RESERVATION_CALLERS"] = val
		c, err := LoadFrom(env(m))
		if err != nil || strings.Join(c.ReservationCallers, "|") != want {
			t.Fatalf("%q: %v %v", val, c.ReservationCallers, err)
		}
	}
	m := base()
	m["SEAT_RESERVATION_CALLERS"] = ","
	if _, err := LoadFrom(env(m)); err == nil || !strings.Contains(err.Error(), "SEAT_RESERVATION_CALLERS") {
		t.Fatalf("a list naming no client: %v", err)
	}
}
