// Package config loads Waiting Room settings from the environment.
package config

import (
	"crypto/ed25519"
	"encoding/base64"
	"errors"
	"fmt"
	"os"
	"strconv"
	"strings"
	"time"

	"seatflow/libs/platform/authn"
)

// Config is the full runtime configuration of the Waiting Room.
type Config struct {
	ListenAddr string

	RedisAddr     string
	RedisPoolSize int // REDIS_POOL_SIZE (default 100)
	RedisPassword string

	KeycloakIssuer   string
	KeycloakJWKSURL  string
	KeycloakAudience string

	// RevokeCallers: WAITING_ROOM_REVOKE_CALLERS, comma-separated client ids (azp) allowed to
	// revoke a lease (default seatflow-booking).
	RevokeCallers []string

	AdmissionPrivateKey ed25519.PrivateKey // from ADMISSION_PRIVATE_KEY_B64; never logged

	AdmitPerSec    int           // ADMIT_PER_SEC users admitted per second per show
	HeartbeatTTL   time.Duration // HEARTBEAT_TTL
	RejoinCooldown time.Duration // REJOIN_COOLDOWN
	QueueMaxAge    time.Duration // QUEUE_MAX_AGE
	AdmissionTTL   time.Duration // ADMISSION_TTL
	JoinRatePerSec int           // JOIN_RATE_PER_SEC per user
	QueueMaxLen    int           // QUEUE_MAX_LEN per show
	TickInterval   time.Duration // SCHEDULER_TICK
	LeaderTTL      time.Duration // LEADER_TTL
	RedisOpTimeout time.Duration // REDIS_OP_TIMEOUT
}

// Load reads configuration from the process environment.
func Load() (Config, error) { return LoadFrom(os.Getenv) }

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
	num := func(k string, def, max int) int {
		v := strings.TrimSpace(get(k))
		if v == "" {
			return def
		}
		n, err := strconv.Atoi(v)
		if err != nil || n < 1 || n > max {
			errs = append(errs, fmt.Errorf("%s: must be an integer in 1..%d, got %q", k, max, v))
			return def
		}
		return n
	}

	c := Config{
		ListenAddr:       opt("LISTEN_ADDR", ":8080"),
		RedisAddr:        req("REDIS_ADDR"),
		RedisPoolSize:    num("REDIS_POOL_SIZE", 100, 10000),
		RedisPassword:    get("REDIS_PASSWORD"),
		KeycloakIssuer:   req("KEYCLOAK_ISSUER"),
		KeycloakJWKSURL:  req("KEYCLOAK_JWKS_URL"),
		KeycloakAudience: opt("KEYCLOAK_AUDIENCE", "seatflow-api"),
		AdmitPerSec:      num("ADMIT_PER_SEC", 50, 10000),
		HeartbeatTTL:     dur("HEARTBEAT_TTL", 15*time.Second),
		RejoinCooldown:   dur("REJOIN_COOLDOWN", 10*time.Second),
		QueueMaxAge:      dur("QUEUE_MAX_AGE", 2*time.Hour),
		AdmissionTTL:     dur("ADMISSION_TTL", 10*time.Minute),
		JoinRatePerSec:   num("JOIN_RATE_PER_SEC", 2, 1000),
		QueueMaxLen:      num("QUEUE_MAX_LEN", 500000, 100000000),
		TickInterval:     dur("SCHEDULER_TICK", 100*time.Millisecond),
		LeaderTTL:        dur("LEADER_TTL", 5*time.Second),
		RedisOpTimeout:   dur("REDIS_OP_TIMEOUT", 2*time.Second),
	}
	if k := req("ADMISSION_PRIVATE_KEY_B64"); k != "" {
		raw, err := base64.StdEncoding.DecodeString(k)
		if err != nil || len(raw) != ed25519.PrivateKeySize {
			errs = append(errs, errors.New("ADMISSION_PRIVATE_KEY_B64 must be a base64 Ed25519 private key (64 bytes)"))
		} else {
			c.AdmissionPrivateKey = ed25519.PrivateKey(raw)
		}
	}
	callers, err := authn.ParseClients(get("WAITING_ROOM_REVOKE_CALLERS"), "seatflow-booking")
	if err != nil {
		errs = append(errs, fmt.Errorf("WAITING_ROOM_REVOKE_CALLERS: %w", err))
	}
	c.RevokeCallers = callers
	if c.AdmissionTTL < time.Second {
		errs = append(errs, errors.New("ADMISSION_TTL must be at least 1s"))
	}
	if c.LeaderTTL < 3*c.TickInterval {
		errs = append(errs, errors.New("LEADER_TTL must be at least 3x SCHEDULER_TICK"))
	}
	if len(errs) > 0 {
		return Config{}, errors.Join(errs...)
	}
	return c, nil
}
