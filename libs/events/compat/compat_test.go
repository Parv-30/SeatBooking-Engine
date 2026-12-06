package compat

import (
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
