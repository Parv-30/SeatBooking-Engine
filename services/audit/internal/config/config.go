// Package config loads Audit Service settings from the environment.
package config

import (
	"crypto/ed25519"
	"encoding/base64"
	"errors"
	"fmt"
	"os"
	"strings"
	"time"
)

// Config is the full runtime configuration of the Audit Service. The Keycloak settings are for the admin
// API; the service does not start without them, -verify and -checkpoint do not need them.
type Config struct {
	ListenAddr    string
	DBURL         string // app role (audit_app)
	MigrateDBURL  string // owner role (audit_owner)
	RunMigrations bool   // AUDIT_RUN_MIGRATIONS=1: migrate as owner at start-up
	KafkaBrokers  []string

	GapTimeout         time.Duration // AUDIT_GAP_TIMEOUT: how long a missing sequence number is waited for
	SweepInterval      time.Duration // AUDIT_GAP_SWEEP_INTERVAL
	VerifyInterval     time.Duration // AUDIT_VERIFY_INTERVAL
	CheckpointInterval time.Duration // AUDIT_CHECKPOINT_INTERVAL
	CheckpointFile     string        // AUDIT_CHECKPOINT_FILE
	CheckpointKeyB64   string        // AUDIT_CHECKPOINT_KEY_B64, see SigningKey

	KeycloakIssuer   string
	KeycloakJWKSURL  string
	KeycloakAudience string

	GrafanaBaseURL string // GRAFANA_BASE_URL: empty (no profile obs) means no links in API answers
}

// SigningKey decodes the Ed25519 private key that signs checkpoints (tools/devkeys -audit). Its public
// half verifies them. The value is never part of an error.
func (c Config) SigningKey() (ed25519.PrivateKey, error) {
	raw, err := base64.StdEncoding.DecodeString(c.CheckpointKeyB64)
	if err != nil || len(raw) != ed25519.PrivateKeySize {
		return nil, fmt.Errorf("AUDIT_CHECKPOINT_KEY_B64 must be a base64 Ed25519 private key of %d bytes (make env generates one)",
			ed25519.PrivateKeySize)
	}
	return ed25519.PrivateKey(raw), nil
}

// Load reads configuration from the process environment.
func Load() (Config, error) {
	return LoadFrom(os.Getenv)
}

// LoadFrom is Load with an injectable lookup function (for tests).
func LoadFrom(get func(string) string) (Config, error) {
	var errs []error
	opt := func(k, def string) string {
		if v := strings.TrimSpace(get(k)); v != "" {
			return v
		}
		return def
	}
	req := func(k string) string {
		v := opt(k, "")
		if v == "" {
			errs = append(errs, fmt.Errorf("%s is required", k))
		}
		return v
	}
	dur := func(k string, def time.Duration) time.Duration {
		v := opt(k, "")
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
		ListenAddr:         opt("LISTEN_ADDR", ":8080"),
		DBURL:              req("AUDIT_DB_URL"),
		MigrateDBURL:       opt("AUDIT_MIGRATE_DB_URL", ""),
		RunMigrations:      opt("AUDIT_RUN_MIGRATIONS", "") == "1",
		GapTimeout:         dur("AUDIT_GAP_TIMEOUT", 60*time.Second),
		SweepInterval:      dur("AUDIT_GAP_SWEEP_INTERVAL", 10*time.Second),
		VerifyInterval:     dur("AUDIT_VERIFY_INTERVAL", 60*time.Second),
		CheckpointInterval: dur("AUDIT_CHECKPOINT_INTERVAL", 5*time.Minute),
		CheckpointFile:     opt("AUDIT_CHECKPOINT_FILE", "/var/lib/audit/checkpoints.jsonl"),
		CheckpointKeyB64:   opt("AUDIT_CHECKPOINT_KEY_B64", ""),
		KeycloakIssuer:     opt("KEYCLOAK_ISSUER", ""),
		KeycloakJWKSURL:    opt("KEYCLOAK_JWKS_URL", ""),
		KeycloakAudience:   opt("KEYCLOAK_AUDIENCE", "seatflow-api"),
		GrafanaBaseURL:     opt("GRAFANA_BASE_URL", ""),
	}
	for _, b := range strings.Split(req("KAFKA_BROKERS"), ",") {
		if b = strings.TrimSpace(b); b != "" {
			c.KafkaBrokers = append(c.KafkaBrokers, b)
		}
	}
	if len(errs) > 0 {
		return Config{}, errors.Join(errs...)
	}
	return c, nil
}
