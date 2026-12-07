package compat

import (
	"reflect"
	"strings"
	"testing"
)

const base = `{
  "type": "object",
  "required": ["a"],
  "properties": {
    "a": {"type": "string", "minLength": 1},
    "b": {"enum": ["x", "y"]},
    "n": {"type": "object", "properties": {"inner": {"type": "integer", "minimum": 0}}}
  }
}`

func TestCheck(t *testing.T) {
	tests := []struct {
		name       string
		newSchema  string
		wantSubstr string // empty means compatible
	}{
		{"identical", base, ""},
		{"add optional property", `{"type":"object","required":["a"],"properties":{"a":{"type":"string","minLength":1},"b":{"enum":["x","y"]},"n":{"type":"object","properties":{"inner":{"type":"integer","minimum":0}}},"c":{"type":"string"}}}`, ""},
		{"widen enum", `{"type":"object","required":["a"],"properties":{"a":{"type":"string","minLength":1},"b":{"enum":["x","y","z"]},"n":{"type":"object","properties":{"inner":{"type":"integer","minimum":0}}}}}`, ""},
		{"remove property", `{"type":"object","required":["a"],"properties":{"a":{"type":"string","minLength":1},"n":{"type":"object","properties":{"inner":{"type":"integer","minimum":0}}}}}`, "property removed"},
		{"add required property", `{"type":"object","required":["a","b"],"properties":{"a":{"type":"string","minLength":1},"b":{"enum":["x","y"]},"n":{"type":"object","properties":{"inner":{"type":"integer","minimum":0}}}}}`, "required"},
		{"change type", `{"type":"object","required":["a"],"properties":{"a":{"type":"integer","minLength":1},"b":{"enum":["x","y"]},"n":{"type":"object","properties":{"inner":{"type":"integer","minimum":0}}}}}`, "type changed"},
		{"narrow enum", `{"type":"object","required":["a"],"properties":{"a":{"type":"string","minLength":1},"b":{"enum":["x"]},"n":{"type":"object","properties":{"inner":{"type":"integer","minimum":0}}}}}`, "enum"},
		{"add enum where none existed", `{"type":"object","required":["a"],"properties":{"a":{"type":"string","minLength":1,"enum":["q"]},"b":{"enum":["x","y"]},"n":{"type":"object","properties":{"inner":{"type":"integer","minimum":0}}}}}`, "enum"},
		{"close additionalProperties", `{"type":"object","additionalProperties":false,"required":["a"],"properties":{"a":{"type":"string","minLength":1},"b":{"enum":["x","y"]},"n":{"type":"object","properties":{"inner":{"type":"integer","minimum":0}}}}}`, "additionalProperties"},
		{"raise minimum", `{"type":"object","required":["a"],"properties":{"a":{"type":"string","minLength":1},"b":{"enum":["x","y"]},"n":{"type":"object","properties":{"inner":{"type":"integer","minimum":5}}}}}`, "minimum"},
		{"add maxLength", `{"type":"object","required":["a"],"properties":{"a":{"type":"string","minLength":1,"maxLength":10},"b":{"enum":["x","y"]},"n":{"type":"object","properties":{"inner":{"type":"integer","minimum":0}}}}}`, "maxLength"},
		{"add pattern", `{"type":"object","required":["a"],"properties":{"a":{"type":"string","minLength":1,"pattern":"^x"},"b":{"enum":["x","y"]},"n":{"type":"object","properties":{"inner":{"type":"integer","minimum":0}}}}}`, "pattern"},
		{"nested property removed", `{"type":"object","required":["a"],"properties":{"a":{"type":"string","minLength":1},"b":{"enum":["x","y"]},"n":{"type":"object","properties":{}}}}`, "n.inner: property removed"},
	}
	for _, tc := range tests {
		tc := tc
		t.Run(tc.name, func(t *testing.T) {
			violations, err := Check([]byte(base), []byte(tc.newSchema))
			if err != nil {
				t.Fatalf("Check error: %v", err)
			}
			if tc.wantSubstr == "" {
				if len(violations) != 0 {
					t.Fatalf("expected compatible, got violations: %v", violations)
				}
				return
			}
			joined := strings.Join(violations, "\n")
			if !strings.Contains(joined, tc.wantSubstr) {
				t.Fatalf("expected a violation containing %q, got: %v", tc.wantSubstr, violations)
			}
		})
	}
}

func TestCheckRejectsBadJSON(t *testing.T) {
	if _, err := Check([]byte(`{`), []byte(`{}`)); err == nil {
		t.Fatal("expected error for malformed old schema")
	}
	if _, err := Check([]byte(`{}`), []byte(`{`)); err == nil {
		t.Fatal("expected error for malformed new schema")
	}
}

func TestCheckPairs(t *testing.T) {
	tests := []struct {
		name       string
		old, new   string
		wantSubstr string // empty means compatible
	}{
		{"lower maxLength", `{"maxLength":10}`, `{"maxLength":5}`, "maxLength tightened"},
		{"raise maxLength", `{"maxLength":10}`, `{"maxLength":20}`, ""},
		{"remove maxLength", `{"maxLength":10}`, `{}`, ""},
		{"raise minimum", `{"minimum":1}`, `{"minimum":2}`, "minimum tightened"},
		{"lower minimum", `{"minimum":5}`, `{"minimum":1}`, ""},
		{"add minItems", `{"type":"array"}`, `{"type":"array","minItems":1}`, "minItems tightened"},
		{"raise minItems", `{"type":"array","minItems":1}`, `{"type":"array","minItems":3}`, "minItems tightened"},
		{"lower maxItems", `{"type":"array","maxItems":6}`, `{"type":"array","maxItems":3}`, "maxItems tightened"},
		{"items type change", `{"type":"array","items":{"type":"string"}}`, `{"type":"array","items":{"type":"integer"}}`, "[]: type changed"},
		{"items nested bound", `{"type":"array","items":{"type":"string","minLength":1}}`, `{"type":"array","items":{"type":"string","minLength":4}}`, "[]: minLength tightened"},
		{"items unchanged", `{"type":"array","items":{"type":"string"}}`, `{"type":"array","items":{"type":"string"}}`, ""},
		{"enum value removed", `{"enum":["a","b","c"]}`, `{"enum":["a","c"]}`, "enum value b removed"},
		{"required removed", `{"required":["a","b"]}`, `{"required":["a"]}`, ""},
		{"additionalProperties false to absent", `{"additionalProperties":false}`, `{}`, ""},
		{"additionalProperties absent to false", `{}`, `{"additionalProperties":false}`, "additionalProperties closed"},
		{"format added", `{"type":"string"}`, `{"type":"string","format":"uuid"}`, "format changed"},
		{"format changed", `{"type":"string","format":"uuid"}`, `{"type":"string","format":"date-time"}`, "format changed"},
		{"const changed", `{"const":1}`, `{"const":2}`, "const changed"},
		{"const unchanged", `{"const":1}`, `{"const":1}`, ""},
	}
	for _, tc := range tests {
		tc := tc
		t.Run(tc.name, func(t *testing.T) {
			violations, err := Check([]byte(tc.old), []byte(tc.new))
			if err != nil {
				t.Fatalf("Check error: %v", err)
			}
			if tc.wantSubstr == "" {
				if len(violations) != 0 {
					t.Fatalf("expected compatible, got violations: %v", violations)
				}
				return
			}
			if !strings.Contains(strings.Join(violations, "\n"), tc.wantSubstr) {
				t.Fatalf("expected a violation containing %q, got: %v", tc.wantSubstr, violations)
			}
		})
	}
}

// On a schema that was open, any document could carry any extra name, so a new
// `false` property rejects documents that used to pass.
func TestCheckNewPropertyOnExistingSchema(t *testing.T) {
	tests := []struct {
		name          string
		old, new      string
		wantViolation string   // empty means compatible
		wantAdded     []string // additions that need a fixture
	}{
		{"false on open", `{"additionalProperties":true,"properties":{}}`, `{"additionalProperties":true,"properties":{"note":false}}`,
			"$.note: false property added", nil},
		{"false where additionalProperties is absent", `{"type":"object"}`, `{"type":"object","properties":{"note":false}}`,
			"$.note: false property added", nil},
		{"false inside array items", `{"items":{"properties":{}}}`, `{"items":{"properties":{"note":false}}}`,
			"$[].note: false property added", nil},
		{"false on closed", `{"additionalProperties":false,"properties":{}}`, `{"additionalProperties":true,"properties":{"note":false}}`,
			"", nil},
		{"typed on open", `{"additionalProperties":true,"properties":{}}`, `{"additionalProperties":true,"properties":{"amount":{"type":"integer"}}}`,
			"", []string{"$.amount"}},
		{"typed inside nested object", `{"properties":{"n":{"type":"object"}}}`, `{"properties":{"n":{"type":"object","properties":{"x":{"type":"string"}}}}}`,
			"", []string{"$.n.x"}},
		{"typed on closed", `{"additionalProperties":false,"properties":{}}`, `{"additionalProperties":false,"properties":{"amount":{"type":"integer"}}}`,
			"", nil},
		{"true on open", `{"properties":{}}`, `{"properties":{"x":true}}`, "", nil},
	}
	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			report, err := Compare([]byte(tc.old), []byte(tc.new))
			if err != nil {
				t.Fatal(err)
			}
			joined := strings.Join(report.Violations, "\n")
			if tc.wantViolation == "" && joined != "" {
				t.Fatalf("expected compatible, got %v", report.Violations)
			}
			if !strings.Contains(joined, tc.wantViolation) {
				t.Fatalf("want violation %q, got %v", tc.wantViolation, report.Violations)
			}
			var added []string
			for _, a := range report.Additions {
				added = append(added, a.String())
			}
			if !reflect.DeepEqual(added, tc.wantAdded) {
				t.Fatalf("additions = %v, want %v", added, tc.wantAdded)
			}
		})
	}
}

func TestUnbackedAdditions(t *testing.T) {
	report, err := Compare(
		[]byte(`{"properties":{"seats":{"type":"array","items":{"type":"object"}}}}`),
		[]byte(`{"properties":{"seats":{"type":"array","items":{"type":"object","properties":{"row":{"type":"string"}}}},"amount":{"type":"integer"},"gone":{"type":"string"}}}`))
	if err != nil {
		t.Fatal(err)
	}
	unbacked, err := Unbacked(report.Additions, [][]byte{[]byte(`{"amount":1}`), []byte(`{"seats":[{},{"row":"A"}]}`)})
	if err != nil {
		t.Fatal(err)
	}
	if len(unbacked) != 1 || unbacked[0].String() != "$.gone" {
		t.Fatalf("unbacked = %v, want [$.gone]", unbacked)
	}
	if unbacked, err = Unbacked(report.Additions, nil); err != nil || len(unbacked) != 3 {
		t.Fatalf("without fixtures every addition is unbacked: %v %v", unbacked, err)
	}
	if _, err = Unbacked(report.Additions, [][]byte{[]byte(`{`)}); err == nil {
		t.Fatal("expected an error for a malformed fixture")
	}
}

func TestEventType(t *testing.T) {
	for file, want := range map[string]string{
		"booking.booking-confirmed.v1.json":       "BookingConfirmed",
		"payments/payment.refund-created.v1.json": "RefundCreated",
		"envelope.v1.json":                        "",
	} {
		if got := EventType(file); got != want {
			t.Errorf("EventType(%q) = %q, want %q", file, got, want)
		}
	}
}
