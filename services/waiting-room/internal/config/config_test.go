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

func validEnv(t *testing.T) map[string]string {
	t.Helper()
	_, priv, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	return map[string]string{
		"REDIS_ADDR": "r:6379", "KEYCLOAK_ISSUER": "i", "KEYCLOAK_JWKS_URL": "j",
		"ADMISSION_PRIVATE_KEY_B64": base64.StdEncoding.EncodeToString(priv),
	}
}

func TestDefaults(t *testing.T) {
	c, err := LoadFrom(env(validEnv(t)))
	if err != nil {
		t.Fatal(err)
	}
	if c.HeartbeatTTL != 15*time.Second || c.RejoinCooldown != 10*time.Second || c.QueueMaxAge != 2*time.Hour ||
		c.AdmissionTTL != 10*time.Minute || c.JoinRatePerSec != 2 || c.AdmitPerSec < 1 || c.TickInterval != 100*time.Millisecond {
		t.Fatalf("unexpected defaults: %+v", c)
	}
	if len(c.AdmissionPrivateKey) != ed25519.PrivateKeySize {
		t.Fatal("private key not parsed")
	}
}

func TestInvalid(t *testing.T) {
	for _, tc := range []struct {
		name, key, val, want string
	}{
		{"bad rate", "ADMIT_PER_SEC", "0", "ADMIT_PER_SEC"},
		{"rate text", "ADMIT_PER_SEC", "x", "ADMIT_PER_SEC"},
		{"bad ttl", "HEARTBEAT_TTL", "-1s", "HEARTBEAT_TTL"},
		{"short admission", "ADMISSION_TTL", "100ms", "ADMISSION_TTL"},
		{"bad key", "ADMISSION_PRIVATE_KEY_B64", "AAAA", "ADMISSION_PRIVATE_KEY_B64"},
		{"leader too short", "LEADER_TTL", "200ms", "LEADER_TTL"},
		{"missing redis", "REDIS_ADDR", "", "REDIS_ADDR"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			m := validEnv(t)
			m[tc.key] = tc.val
			_, err := LoadFrom(env(m))
			if err == nil || !strings.Contains(err.Error(), tc.want) {
				t.Fatalf("want error mentioning %s, got %v", tc.want, err)
			}
		})
	}
}

func TestErrorNeverEchoesKey(t *testing.T) {
	m := validEnv(t)
	m["ADMISSION_PRIVATE_KEY_B64"] = "c2VjcmV0LXZhbHVl"
	_, err := LoadFrom(env(m))
	if err == nil || strings.Contains(err.Error(), "c2VjcmV0LXZhbHVl") {
		t.Fatalf("error must exist and not echo the key: %v", err)
	}
}

func TestRevokeCallers(t *testing.T) {
	for val, want := range map[string]string{"": "seatflow-booking", "seatflow-booking, other": "seatflow-booking|other"} {
		m := validEnv(t)
		m["WAITING_ROOM_REVOKE_CALLERS"] = val
		c, err := LoadFrom(env(m))
		if err != nil || strings.Join(c.RevokeCallers, "|") != want {
			t.Fatalf("%q: %v %v", val, c.RevokeCallers, err)
		}
	}
	m := validEnv(t)
	m["WAITING_ROOM_REVOKE_CALLERS"] = ","
	if _, err := LoadFrom(env(m)); err == nil || !strings.Contains(err.Error(), "WAITING_ROOM_REVOKE_CALLERS") {
		t.Fatalf("a list naming no client: %v", err)
	}
}
