package config

import (
	"crypto/ed25519"
	"crypto/rand"
	"encoding/base64"
	"strings"
	"testing"
	"time"
)

func env(m map[string]string) func(string) string { return func(k string) string { return m[k] } }

func TestMissingDBURL(t *testing.T) {
	_, err := LoadFrom(env(map[string]string{"KAFKA_BROKERS": "k:9092"}))
	if err == nil || !strings.Contains(err.Error(), "AUDIT_DB_URL") {
		t.Fatalf("got %v", err)
	}
}

func TestDefaults(t *testing.T) {
	c, err := LoadFrom(env(map[string]string{"AUDIT_DB_URL": "postgres://x", "KAFKA_BROKERS": "a:9092, b:9092"}))
	if err != nil {
		t.Fatal(err)
	}
	if c.ListenAddr != ":8080" || c.RunMigrations || len(c.KafkaBrokers) != 2 || c.KafkaBrokers[1] != "b:9092" ||
		c.GapTimeout != time.Minute || c.SweepInterval != 10*time.Second || c.VerifyInterval != time.Minute ||
		c.CheckpointInterval != 5*time.Minute || c.CheckpointFile != "/var/lib/audit/checkpoints.jsonl" ||
		c.KeycloakAudience != "seatflow-api" {
		t.Fatalf("%+v", c)
	}
}

func TestInvalidDuration(t *testing.T) {
	_, err := LoadFrom(env(map[string]string{"AUDIT_DB_URL": "postgres://x", "KAFKA_BROKERS": "k:9092",
		"AUDIT_GAP_TIMEOUT": "-1s"}))
	if err == nil || !strings.Contains(err.Error(), "AUDIT_GAP_TIMEOUT") {
		t.Fatalf("got %v", err)
	}
}

func TestSigningKey(t *testing.T) {
	_, priv, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	got, err := Config{CheckpointKeyB64: base64.StdEncoding.EncodeToString(priv)}.SigningKey()
	if err != nil || !got.Equal(priv) {
		t.Fatalf("got %v", err)
	}
	for _, bad := range []string{"", "not base64!", base64.StdEncoding.EncodeToString(priv[:32])} {
		if _, err := (Config{CheckpointKeyB64: bad}).SigningKey(); err == nil || !strings.Contains(err.Error(), "AUDIT_CHECKPOINT_KEY_B64") {
			t.Fatalf("%d byte value accepted: %v", len(bad), err)
		}
	}
}
