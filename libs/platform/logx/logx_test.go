package logx

import (
	"bytes"
	"context"
	"encoding/json"
	"log/slog"
	"testing"
)

func TestFromContextCarriesIDs(t *testing.T) {
	tests := []struct {
		name          string
		ctx           func() context.Context
		trace, corr   string
		wantTraceSet  bool
		wantCorrelSet bool
	}{
		{"with ids", func() context.Context { return With(context.Background(), "t-1", "c-1") }, "t-1", "c-1", true, true},
		{"no ids still has keys", func() context.Context { return context.Background() }, "", "", true, true},
	}
	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			var buf bytes.Buffer
			base := newWithWriter("seat", &buf)
			ctx := Bind(tc.ctx(), base)
			FromContext(ctx).Info("hello")
			var m map[string]any
			if err := json.Unmarshal(buf.Bytes(), &m); err != nil {
				t.Fatalf("not valid JSON: %v: %q", err, buf.String())
			}
			for _, k := range []string{"traceId", "correlationId", "service"} {
				if _, ok := m[k]; !ok {
					t.Fatalf("missing key %s in %v", k, m)
				}
			}
			if m["traceId"] != tc.trace || m["correlationId"] != tc.corr || m["service"] != "seat" {
				t.Fatalf("unexpected values: %v", m)
			}
		})
	}
}

func TestFromContextWithoutLoggerUsesDefault(t *testing.T) {
	var buf bytes.Buffer
	old := slog.Default()
	slog.SetDefault(newWithWriter("x", &buf))
	defer slog.SetDefault(old)
	FromContext(With(context.Background(), "t", "c")).Info("hi")
	var m map[string]any
	if err := json.Unmarshal(buf.Bytes(), &m); err != nil {
		t.Fatal(err)
	}
	if m["traceId"] != "t" {
		t.Fatalf("got %v", m)
	}
}

func TestIDsFrom(t *testing.T) {
	tr, co := IDs(With(context.Background(), "a", "b"))
	if tr != "a" || co != "b" {
		t.Fatal(tr, co)
	}
}
