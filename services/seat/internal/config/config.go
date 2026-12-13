// Package config loads Seat Service settings from the environment.
package config

import (
	"errors"
	"fmt"
	"os"
	"strconv"
	"strings"
	"time"

	"seatflow/libs/platform/authn"
)

// Config is the full runtime configuration of the Seat Service.
type Config struct {
	DBURL        string // app role (seat_app)
	MigrateDBURL string // owner role (seat_owner); empty disables migration at start-up

	RedisAddr     string
	RedisPassword string
	KafkaBrokers  []string

	KeycloakIssuer        string
	KeycloakJWKSURL       string
	KeycloakAudience      string
	AdmissionPublicKeyB64 string

	ListenAddr string

	// ReservationCallers: SEAT_RESERVATION_CALLERS, comma-separated client ids (azp) allowed on
	// /internal/v1/reservations (default seatflow-booking).
	ReservationCallers []string

	HoldTTL        time.Duration
	ReserveBase    time.Duration
	ReserveHardCap time.Duration
	ReservingTTL   time.Duration
	SweepInterval  time.Duration // SWEEP_INTERVAL: expiry sweeper / Redis repair period
	MaxSeats       int

	// HoldConcurrencyPerShow bounds in-flight hold/renew/release calls per show
	// per replica; over the bound requests get 503 immediately (never queued).
	HoldConcurrencyPerShow int
	RunMigrations          bool // SEAT_RUN_MIGRATIONS=1: migrate as owner at start-up

	// Connection pools. DBMaxConns sizes the main Postgres pool (reserve, confirm,
	// sweeper, relay, consumers, generation manager; needs >= 2). DBHoldMaxConns
	// sizes a SEPARATE small pool used only by the hold path's show_state read, so
	// hold latency never queues behind reserve/confirm/relay work. Per replica:
	// Postgres max_connections must cover (DBMaxConns + DBHoldMaxConns) x replicas.
	DBMaxConns     int // SEAT_DB_MAX_CONNS (default 40)
	DBHoldMaxConns int // SEAT_DB_HOLD_MAX_CONNS (default 20)
	RedisPoolSize  int // REDIS_POOL_SIZE (default 200)

	// Live seat feed (WebSocket). Limits are per replica.
	FeedMaxSockets        int      // FEED_MAX_SOCKETS (default 20000)
	FeedMaxSocketsPerUser int      // FEED_MAX_SOCKETS_PER_USER (default 5)
	FeedAllowedOrigins    []string // FEED_ALLOWED_ORIGINS: comma-separated Origin host patterns; empty = same host only
}

// Load reads configuration from the process environment.
func Load() (Config, error) {
	return LoadFrom(os.Getenv)
}

// LoadFrom is Load with an injectable lookup function (for tests).
func LoadFrom(get func(string) string) (Config, error) {
	var errs []error
	req := func(k string) string {
		v := strings.TrimSpace(get(k))
		if v == "" {
			errs = append(errs, fmt.Errorf("%s is required", k))
		}
		return v
	}
	opt := func(k, def string) string {
		if v := strings.TrimSpace(get(k)); v != "" {
			return v
		}
		return def
	}
	dur := func(k string, def time.Duration) time.Duration {
		v := strings.TrimSpace(get(k))
		if v == "" {
			return def
		}
		d, err := time.ParseDuration(v)
		if err != nil || d <= 0 {
			errs = append(errs, fmt.Errorf("%s: invalid positive duration %q", k, v))
			return def
		}
		return d
	}

	c := Config{
		DBURL:                 req("SEAT_DB_URL"),
		MigrateDBURL:          strings.TrimSpace(get("SEAT_MIGRATE_DB_URL")),
		RedisAddr:             req("REDIS_ADDR"),
		RedisPassword:         get("REDIS_PASSWORD"),
		KeycloakIssuer:        req("KEYCLOAK_ISSUER"),
		KeycloakJWKSURL:       req("KEYCLOAK_JWKS_URL"),
		KeycloakAudience:      opt("KEYCLOAK_AUDIENCE", "seatflow-api"),
		AdmissionPublicKeyB64: req("ADMISSION_PUBLIC_KEY_B64"),
		ListenAddr:            opt("LISTEN_ADDR", ":8080"),
		HoldTTL:               dur("HOLD_TTL", 5*time.Minute),
		ReserveBase:           dur("RESERVE_BASE", 10*time.Minute),
		ReserveHardCap:        dur("RESERVE_HARD_CAP", 15*time.Minute),
		ReservingTTL:          dur("RESERVING_TTL", 10*time.Second),
		SweepInterval:         dur("SWEEP_INTERVAL", 5*time.Second),
		MaxSeats:              6,

		HoldConcurrencyPerShow: 512,
		FeedMaxSockets:         20000,
		FeedMaxSocketsPerUser:  5,
		DBMaxConns:             40,
		DBHoldMaxConns:         20,
		RedisPoolSize:          200,
		RunMigrations:          strings.TrimSpace(get("SEAT_RUN_MIGRATIONS")) == "1",
	}
	for _, b := range strings.Split(req("KAFKA_BROKERS"), ",") {
		if b = strings.TrimSpace(b); b != "" {
			c.KafkaBrokers = append(c.KafkaBrokers, b)
		}
	}
	if v := strings.TrimSpace(get("MAX_SEATS")); v != "" {
		n, err := strconv.Atoi(v)
		// The Lua script and the product rule cap a hold at 6 seats (invariant 3).
		if err != nil || n < 1 || n > 6 {
			errs = append(errs, fmt.Errorf("MAX_SEATS: must be an integer in 1..6, got %q", v))
		} else {
			c.MaxSeats = n
		}
	}
	if v := strings.TrimSpace(get("HOLD_CONCURRENCY_PER_SHOW")); v != "" {
		n, err := strconv.Atoi(v)
		if err != nil || n < 1 {
			errs = append(errs, fmt.Errorf("HOLD_CONCURRENCY_PER_SHOW: invalid positive integer %q", v))
		} else {
			c.HoldConcurrencyPerShow = n
		}
	}
	for _, f := range []struct {
		key string
		dst *int
	}{{"FEED_MAX_SOCKETS", &c.FeedMaxSockets}, {"FEED_MAX_SOCKETS_PER_USER", &c.FeedMaxSocketsPerUser},
		{"SEAT_DB_HOLD_MAX_CONNS", &c.DBHoldMaxConns}, {"REDIS_POOL_SIZE", &c.RedisPoolSize}} {
		if v := strings.TrimSpace(get(f.key)); v != "" {
			n, err := strconv.Atoi(v)
			if err != nil || n < 1 {
				errs = append(errs, fmt.Errorf("%s: invalid positive integer %q", f.key, v))
			} else {
				*f.dst = n
			}
		}
	}
	if v := strings.TrimSpace(get("SEAT_DB_MAX_CONNS")); v != "" {
		n, err := strconv.Atoi(v)
		// The generation manager holds one connection for its advisory lock while it
		// runs queries on another (see generation.lock).
		if err != nil || n < 2 {
			errs = append(errs, fmt.Errorf("SEAT_DB_MAX_CONNS: must be an integer >= 2, got %q", v))
		} else {
			c.DBMaxConns = n
		}
	}
	for _, o := range strings.Split(get("FEED_ALLOWED_ORIGINS"), ",") {
		if o = strings.TrimSpace(o); o != "" {
			c.FeedAllowedOrigins = append(c.FeedAllowedOrigins, o)
		}
	}
	callers, err := authn.ParseClients(get("SEAT_RESERVATION_CALLERS"), "seatflow-booking")
	if err != nil {
		errs = append(errs, fmt.Errorf("SEAT_RESERVATION_CALLERS: %w", err))
	}
	c.ReservationCallers = callers
	if c.ReserveHardCap < c.ReserveBase {
		errs = append(errs, errors.New("RESERVE_HARD_CAP must be >= RESERVE_BASE"))
	}
	if len(errs) > 0 {
		return Config{}, errors.Join(errs...)
	}
	return c, nil
}
