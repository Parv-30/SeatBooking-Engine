package events

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func fixtureFiles(t *testing.T, dir string) []string {
	t.Helper()
	files, err := filepath.Glob(filepath.Join("fixtures", dir, "*.json"))
	if err != nil {
		t.Fatalf("glob fixtures/%s: %v", dir, err)
	}
	if len(files) == 0 {
		t.Fatalf("no fixtures found in fixtures/%s (a vacuous pass is not allowed)", dir)
	}
	return files
}

func TestValidFixturesPass(t *testing.T) {
	for _, f := range fixtureFiles(t, "valid") {
		f := f
		t.Run(filepath.Base(f), func(t *testing.T) {
			raw, err := os.ReadFile(f)
			if err != nil {
				t.Fatal(err)
			}
			if err := Validate(raw); err != nil {
				t.Fatalf("expected valid, got: %v", err)
			}
		})
	}
}

func TestInvalidFixturesRejected(t *testing.T) {
	for _, f := range fixtureFiles(t, "invalid") {
		f := f
		t.Run(filepath.Base(f), func(t *testing.T) {
			raw, err := os.ReadFile(f)
			if err != nil {
				t.Fatal(err)
			}
			if err := Validate(raw); err == nil {
				t.Fatal("expected a validation error, got nil")
			}
		})
	}
}

func TestValidateRejectsMalformedJSON(t *testing.T) {
	if err := Validate([]byte(`{not json`)); err == nil {
		t.Fatal("expected an error for malformed JSON")
	}
}

func TestParseExposesFields(t *testing.T) {
	raw, err := os.ReadFile(filepath.Join("fixtures", "valid", "seat-held.json"))
	if err != nil {
		t.Fatal(err)
	}
	env, err := Parse(raw)
	if err != nil {
		t.Fatalf("Parse: %v", err)
	}
	if env.Type != "SeatHeld" || env.Version != 1 || env.Producer != "seat-service" {
		t.Errorf("unexpected header fields: %+v", env)
	}
	if env.AggregateID != "show-1001" || env.AggregateSeq != 41 {
		t.Errorf("unexpected aggregate fields: %+v", env)
	}
	if env.Actor.ID != "user-77" || env.Actor.Role != "customer" {
		t.Errorf("unexpected actor: %+v", env.Actor)
	}
	if env.CausationID != "req-9a2b" || env.CorrelationID != "c-5f1e" {
		t.Errorf("unexpected tracing ids: %+v", env)
	}
	want := time.Date(2026, 12, 6, 10, 15, 30, 123000000, time.UTC)
	if !env.OccurredAt.Equal(want) {
		t.Errorf("OccurredAt = %v, want %v", env.OccurredAt, want)
	}
	if string(env.Payload) == "" {
		t.Error("payload should be preserved as raw JSON")
	}
}

func TestParseRejectsInvalid(t *testing.T) {
	raw, err := os.ReadFile(filepath.Join("fixtures", "invalid", "bad-actor-role.json"))
	if err != nil {
		t.Fatal(err)
	}
	if _, err := Parse(raw); err == nil {
		t.Fatal("Parse must reject an invalid envelope")
	}
}

func payloadFixtures(t *testing.T, dir string) []string {
	t.Helper()
	files, err := filepath.Glob(filepath.Join("fixtures", "payloads", dir, "*.json"))
	if err != nil || len(files) == 0 {
		t.Fatalf("no payload fixtures in fixtures/payloads/%s (a vacuous pass is not allowed): %v", dir, err)
	}
	return files
}

// Payload fixtures are named <EventType>.<case>.json.
func payloadType(f string) string {
	b := filepath.Base(f)
	return b[:strings.Index(b, ".")]
}

func TestPayloadFixtures(t *testing.T) {
	for _, tc := range []struct {
		dir     string
		wantErr bool
	}{{"valid", false}, {"invalid", true}} {
		for _, f := range payloadFixtures(t, tc.dir) {
			f, tc := f, tc
			t.Run(tc.dir+"/"+filepath.Base(f), func(t *testing.T) {
				raw, err := os.ReadFile(f)
				if err != nil {
					t.Fatal(err)
				}
				err = ValidatePayload(payloadType(f), raw)
				if (err != nil) != tc.wantErr {
					t.Fatalf("wantErr=%v got %v", tc.wantErr, err)
				}
			})
		}
	}
}

func TestValidatePayloadUnknownType(t *testing.T) {
	if err := ValidatePayload("Nope", []byte(`{}`)); err == nil {
		t.Fatal("expected error for unregistered type")
	}
}

// The booking schemas accept fields added by a newer producer, but card data
// stays forbidden by name (invariant 11).
func TestBookingPayloadsAreOpenExceptCardFields(t *testing.T) {
	for _, typ := range []string{"BookingConfirmed", "BookingFailed", "PaymentResolved", "PaymentUnknown"} {
		if err := ValidatePayload(typ, []byte(`{"bookingId":"bk-1","note":"x"}`)); err != nil {
			t.Errorf("%s: extra field rejected: %v", typ, err)
		}
		for _, field := range []string{"cardNumber", "pan", "cvv", "cvc"} {
			if err := ValidatePayload(typ, []byte(`{"bookingId":"bk-1","`+field+`":"1"}`)); err == nil {
				t.Errorf("%s: %s accepted", typ, field)
			}
		}
	}
}
