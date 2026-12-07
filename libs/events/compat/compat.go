// Package compat decides whether a JSON Schema change is backward compatible
// for the subset of keywords SeatFlow event schemas use. It is deliberately
// conservative: anything that could make a previously valid document invalid
// is reported as a violation.
//
// One change is only half covered by that rule: a new typed property on a
// schema that was open. Some producer could already have sent the name with
// another shape, but treating it as a violation would forbid adding any field.
// It is reported as an Addition, which the caller must back with a valid fixture.
package compat

import (
	"encoding/json"
	"fmt"
	"path"
	"reflect"
	"sort"
	"strings"
)

// Report is the result of comparing two versions of a schema.
type Report struct {
	Violations []string   // backward-incompatible changes
	Additions  []Addition // new typed properties on a schema that was open
}

// Addition locates a new property; "[]" stands for the items of an array.
type Addition []string

func (a Addition) String() string { return jsonPath(a) }

func jsonPath(segments []string) string {
	out := "$"
	for _, s := range segments {
		if s != "[]" {
			out += "."
		}
		out += s
	}
	return out
}

// Check compares an old schema with a new one and returns the list of
// backward-incompatible changes. An empty slice means compatible.
func Check(oldRaw, newRaw []byte) ([]string, error) {
	report, err := Compare(oldRaw, newRaw)
	return report.Violations, err
}

// Compare is Check that also returns the additions needing a fixture.
func Compare(oldRaw, newRaw []byte) (Report, error) {
	var oldDoc, newDoc map[string]any
	if err := json.Unmarshal(oldRaw, &oldDoc); err != nil {
		return Report{}, fmt.Errorf("old schema: %w", err)
	}
	if err := json.Unmarshal(newRaw, &newDoc); err != nil {
		return Report{}, fmt.Errorf("new schema: %w", err)
	}
	var report Report
	walk(nil, oldDoc, newDoc, &report)
	return report, nil
}

// EventType returns the event type of a payload schema file named
// <topic>.<kebab-type>.v<n>.json, or "" for any other name.
func EventType(schemaFile string) string {
	parts := strings.Split(path.Base(schemaFile), ".")
	if len(parts) != 4 {
		return ""
	}
	var b strings.Builder
	for _, word := range strings.Split(parts[1], "-") {
		if word != "" {
			b.WriteString(strings.ToUpper(word[:1]) + word[1:])
		}
	}
	return b.String()
}

// Unbacked returns the additions that none of the fixtures carries.
func Unbacked(additions []Addition, fixtures [][]byte) ([]Addition, error) {
	docs := make([]any, len(fixtures))
	for i, raw := range fixtures {
		if err := json.Unmarshal(raw, &docs[i]); err != nil {
			return nil, fmt.Errorf("fixture: %w", err)
		}
	}
	var out []Addition
	for _, a := range additions {
		backed := false
		for _, doc := range docs {
			backed = backed || carries(doc, a)
		}
		if !backed {
			out = append(out, a)
		}
	}
	return out, nil
}

func carries(doc any, segments []string) bool {
	if len(segments) == 0 {
		return true
	}
	if segments[0] == "[]" {
		list, _ := doc.([]any)
		for _, item := range list {
			if carries(item, segments[1:]) {
				return true
			}
		}
		return false
	}
	object, _ := doc.(map[string]any)
	value, ok := object[segments[0]]
	return ok && carries(value, segments[1:])
}

func walk(segments []string, o, n map[string]any, report *Report) {
	at := jsonPath(segments)
	add := func(format string, args ...any) {
		report.Violations = append(report.Violations, at+": "+fmt.Sprintf(format, args...))
	}
	child := func(name string) []string {
		return append(append([]string{}, segments...), name)
	}

	if !reflect.DeepEqual(o["type"], n["type"]) {
		add("type changed from %v to %v", o["type"], n["type"])
	}
	if !reflect.DeepEqual(o["pattern"], n["pattern"]) {
		add("pattern changed from %v to %v", o["pattern"], n["pattern"])
	}
	if !reflect.DeepEqual(o["format"], n["format"]) {
		add("format changed from %v to %v", o["format"], n["format"])
	}
	if !reflect.DeepEqual(o["const"], n["const"]) {
		add("const changed from %v to %v", o["const"], n["const"])
	}

	// properties: nothing may disappear; recurse into the ones that remain.
	oldProps, _ := o["properties"].(map[string]any)
	newProps, _ := n["properties"].(map[string]any)
	for _, name := range sortedKeys(oldProps) {
		newProp, ok := newProps[name]
		if !ok {
			report.Violations = append(report.Violations, jsonPath(child(name))+": property removed")
			continue
		}
		walkAny(child(name), oldProps[name], newProp, report)
	}

	// New properties on a schema that was open: `false` rejects documents that
	// used to pass; a typed one needs a fixture. A closed schema never let the
	// name through, so neither matters there.
	if !isFalse(o["additionalProperties"]) {
		for _, name := range sortedKeys(newProps) {
			if _, existed := oldProps[name]; existed {
				continue
			}
			switch p := newProps[name].(type) {
			case bool:
				if !p {
					report.Violations = append(report.Violations, jsonPath(child(name))+": false property added to an open schema")
				}
			default:
				report.Additions = append(report.Additions, Addition(child(name)))
			}
		}
	}

	// required: no name may be newly required.
	oldReq := stringSet(o["required"])
	for _, name := range sortedSet(stringSet(n["required"])) {
		if !oldReq[name] {
			add("%q became required", name)
		}
	}

	// enum: values may only be added, and an enum may not appear where none existed.
	oldEnum, oldHasEnum := o["enum"].([]any)
	newEnum, newHasEnum := n["enum"].([]any)
	switch {
	case newHasEnum && !oldHasEnum:
		add("enum added where none existed")
	case oldHasEnum && newHasEnum:
		for _, v := range oldEnum {
			if !containsValue(newEnum, v) {
				add("enum value %v removed", v)
			}
		}
	}

	// additionalProperties: may not be closed.
	if isFalse(n["additionalProperties"]) && !isFalse(o["additionalProperties"]) {
		add("additionalProperties closed")
	}

	// bounds: minimums may not rise, maximums may not fall; neither may be introduced.
	for _, k := range []string{"minimum", "minLength", "minItems"} {
		nv, nHas := num(n, k)
		ov, oHas := num(o, k)
		if nHas && (!oHas || nv > ov) {
			add("%s tightened (old %v, new %v)", k, ov, nv)
		}
	}
	for _, k := range []string{"maximum", "maxLength", "maxItems"} {
		nv, nHas := num(n, k)
		ov, oHas := num(o, k)
		if nHas && (!oHas || nv < ov) {
			add("%s tightened (old %v, new %v)", k, ov, nv)
		}
	}

	// array items
	if oi, ok := o["items"].(map[string]any); ok {
		if ni, ok := n["items"].(map[string]any); ok {
			walk(child("[]"), oi, ni, report)
		}
	}
}

func walkAny(segments []string, o, n any, report *Report) {
	om, oOK := o.(map[string]any)
	nm, nOK := n.(map[string]any)
	if oOK && nOK {
		walk(segments, om, nm, report)
		return
	}
	if !reflect.DeepEqual(o, n) {
		report.Violations = append(report.Violations, jsonPath(segments)+": schema changed shape")
	}
}

func num(m map[string]any, k string) (float64, bool) {
	v, ok := m[k].(float64)
	return v, ok
}

func isFalse(v any) bool {
	b, ok := v.(bool)
	return ok && !b
}

func containsValue(list []any, v any) bool {
	for _, x := range list {
		if reflect.DeepEqual(x, v) {
			return true
		}
	}
	return false
}

func stringSet(v any) map[string]bool {
	set := map[string]bool{}
	list, _ := v.([]any)
	for _, x := range list {
		if s, ok := x.(string); ok {
			set[s] = true
		}
	}
	return set
}

func sortedSet(set map[string]bool) []string {
	keys := make([]string, 0, len(set))
	for k := range set {
		keys = append(keys, k)
	}
	sort.Strings(keys)
	return keys
}

func sortedKeys(m map[string]any) []string {
	keys := make([]string, 0, len(m))
	for k := range m {
		keys = append(keys, k)
	}
	sort.Strings(keys)
	return keys
}
