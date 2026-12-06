// Package compat decides whether a JSON Schema change is backward compatible
// for the subset of keywords SeatFlow event schemas use. It is deliberately
// conservative: anything that could make a previously valid document invalid
// is reported as a violation.
package compat

import (
	"encoding/json"
	"fmt"
	"reflect"
	"sort"
)

// Check compares an old schema with a new one and returns the list of
// backward-incompatible changes. An empty slice means compatible.
func Check(oldRaw, newRaw []byte) ([]string, error) {
	var oldDoc, newDoc map[string]any
	if err := json.Unmarshal(oldRaw, &oldDoc); err != nil {
		return nil, fmt.Errorf("old schema: %w", err)
	}
	if err := json.Unmarshal(newRaw, &newDoc); err != nil {
		return nil, fmt.Errorf("new schema: %w", err)
	}
	var out []string
	walk("$", oldDoc, newDoc, &out)
	return out, nil
}

func walk(path string, o, n map[string]any, out *[]string) {
	add := func(format string, args ...any) {
		*out = append(*out, path+": "+fmt.Sprintf(format, args...))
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
			*out = append(*out, fmt.Sprintf("%s.%s: property removed", path, name))
			continue
		}
		walkAny(path+"."+name, oldProps[name], newProp, out)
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
			walk(path+"[]", oi, ni, out)
		}
	}
}

func walkAny(path string, o, n any, out *[]string) {
	om, oOK := o.(map[string]any)
	nm, nOK := n.(map[string]any)
	if oOK && nOK {
		walk(path, om, nm, out)
		return
	}
	if !reflect.DeepEqual(o, n) {
		*out = append(*out, path+": schema changed shape")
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
