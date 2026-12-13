package httpx

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"regexp"
	"strings"
	"testing"

	"go.opentelemetry.io/otel/trace"
)

var hex32 = regexp.MustCompile(`^[0-9a-f]{32}$`)

func newLog(buf *bytes.Buffer) *slog.Logger {
	return slog.New(slog.NewJSONHandler(buf, nil))
}

func TestMiddlewareGeneratesAndPreservesIDs(t *testing.T) {
	const tp = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"
	tests := []struct {
		name      string
		headers   map[string]string
		wantCorr  string // "" = generated uuid
		wantTrace string // "" = generated hex32
	}{
		{"generated", nil, "", ""},
		{"supplied correlation", map[string]string{"X-Correlation-Id": "abc-123"}, "abc-123", ""},
		{"supplied traceparent", map[string]string{"traceparent": tp}, "", "4bf92f3577b34da6a3ce929d0e0e4736"},
		{"malformed traceparent regenerates", map[string]string{"traceparent": "garbage"}, "", ""},
	}
	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			var buf bytes.Buffer
			var gotTrace, gotCorr string
			h := Middleware(newLog(&buf))(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				gotTrace, gotCorr = CorrelationFrom(r.Context())
				w.WriteHeader(http.StatusNoContent)
			}))
			req := httptest.NewRequest("GET", "/x", nil)
			for k, v := range tc.headers {
				req.Header.Set(k, v)
			}
			rec := httptest.NewRecorder()
			h.ServeHTTP(rec, req)
			if got := rec.Header().Get("X-Correlation-Id"); got != gotCorr || got == "" {
				t.Fatalf("echo=%q ctx=%q", got, gotCorr)
			}
			if tc.wantCorr != "" && gotCorr != tc.wantCorr {
				t.Fatalf("corr=%q", gotCorr)
			}
			if tc.wantTrace != "" && gotTrace != tc.wantTrace {
				t.Fatalf("trace=%q", gotTrace)
			}
			if !hex32.MatchString(gotTrace) {
				t.Fatalf("trace not 16-byte hex: %q", gotTrace)
			}
		})
	}
}

func TestPanicBecomes500JSON(t *testing.T) {
	var buf bytes.Buffer
	h := Middleware(newLog(&buf))(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		panic("boom")
	}))
	for i := 0; i < 2; i++ { // process survives a panic and serves again
		rec := httptest.NewRecorder()
		h.ServeHTTP(rec, httptest.NewRequest("GET", "/p", nil))
		if rec.Code != 500 {
			t.Fatalf("code=%d", rec.Code)
		}
		var m map[string]any
		if err := json.Unmarshal(rec.Body.Bytes(), &m); err != nil || m["code"] != "INTERNAL" {
			t.Fatalf("body=%q err=%v", rec.Body.String(), err)
		}
		if ct := rec.Header().Get("Content-Type"); !strings.HasPrefix(ct, "application/json") {
			t.Fatalf("content-type=%q", ct)
		}
	}
}

func TestPanicLogHasTypeAndStackButNotTheValue(t *testing.T) {
	var buf bytes.Buffer
	h := Middleware(newLog(&buf))(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		panic(errors.New("token=s3cr3t-value"))
	}))
	h.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest("GET", "/p", nil))
	var found bool
	for _, line := range strings.Split(strings.TrimSpace(buf.String()), "\n") {
		var m map[string]any
		if err := json.Unmarshal([]byte(line), &m); err != nil {
			t.Fatalf("log line is not JSON: %q", line)
		}
		if m["msg"] == "panic in handler" {
			found = true
			if m["panicType"] != "*errors.errorString" || m["stack"] == "" || m["stack"] == nil {
				t.Fatalf("panic log fields: %v", m)
			}
		}
	}
	if !found {
		t.Fatalf("no panic log in %s", buf.String())
	}
	if strings.Contains(buf.String(), "s3cr3t-value") {
		t.Fatal("the panic value leaked into the log")
	}
}

// A 1xx informational response must not be taken for the final status.
func TestInformationalStatusIsNotFinal(t *testing.T) {
	var buf bytes.Buffer
	h := Middleware(newLog(&buf))(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusEarlyHints)
		w.WriteHeader(http.StatusNoContent)
	}))
	h.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest("GET", "/p", nil))
	if !strings.Contains(buf.String(), `"status":204`) {
		t.Fatalf("final status not logged: %s", buf.String())
	}
}

func TestRequestLogHasNoSecrets(t *testing.T) {
	var buf bytes.Buffer
	h := Middleware(newLog(&buf))(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusTeapot)
	}))
	req := httptest.NewRequest("POST", "/shows/1/hold", strings.NewReader(`{"card":"4111111111111111"}`))
	req.Header.Set("Authorization", "Bearer SECRET-TOKEN-VALUE")
	h.ServeHTTP(httptest.NewRecorder(), req)
	out := buf.String()
	if strings.Contains(out, "SECRET-TOKEN-VALUE") || strings.Contains(out, "4111") {
		t.Fatalf("log leaks: %s", out)
	}
	lines := strings.Split(strings.TrimSpace(out), "\n")
	if len(lines) != 1 {
		t.Fatalf("want one line, got %d", len(lines))
	}
	var m map[string]any
	if err := json.Unmarshal([]byte(lines[0]), &m); err != nil {
		t.Fatal(err)
	}
	if m["method"] != "POST" || m["status"] != float64(418) {
		t.Fatalf("log=%v", m)
	}
	if _, ok := m["durationMs"]; !ok {
		t.Fatalf("no durationMs: %v", m)
	}
	if _, ok := m["traceId"]; !ok {
		t.Fatalf("no traceId: %v", m)
	}
}

func TestPathTemplateUsesPattern(t *testing.T) {
	var buf bytes.Buffer
	mux := http.NewServeMux()
	mux.HandleFunc("GET /shows/{id}/seats", func(w http.ResponseWriter, r *http.Request) {})
	Middleware(newLog(&buf))(mux).ServeHTTP(httptest.NewRecorder(), httptest.NewRequest("GET", "/shows/abc-999/seats", nil))
	if strings.Contains(buf.String(), "abc-999") {
		t.Fatalf("raw id in log: %s", buf.String())
	}
	if !strings.Contains(buf.String(), "/shows/{id}/seats") {
		t.Fatalf("no template: %s", buf.String())
	}
}

func TestWriteError(t *testing.T) {
	rec := httptest.NewRecorder()
	WriteError(rec, 409, "SEAT_ALREADY_HELD", "taken", map[string]any{"seatIds": []string{"A1"}})
	if rec.Code != 409 {
		t.Fatal(rec.Code)
	}
	var m map[string]any
	if err := json.Unmarshal(rec.Body.Bytes(), &m); err != nil {
		t.Fatal(err)
	}
	if m["code"] != "SEAT_ALREADY_HELD" || m["message"] != "taken" || m["seatIds"] == nil {
		t.Fatalf("%v", m)
	}
}

func TestTraceIDComesFromTheActiveSpan(t *testing.T) {
	sc := trace.NewSpanContext(trace.SpanContextConfig{
		TraceID: trace.TraceID{1, 2, 3}, SpanID: trace.SpanID{4}, TraceFlags: trace.FlagsSampled})
	var got string
	var buf bytes.Buffer
	h := Middleware(newLog(&buf))(http.HandlerFunc(func(_ http.ResponseWriter, r *http.Request) {
		got, _ = CorrelationFrom(r.Context())
	}))
	req := httptest.NewRequest("GET", "/", nil).WithContext(trace.ContextWithSpanContext(context.Background(), sc))
	req.Header.Set("traceparent", "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01")
	h.ServeHTTP(httptest.NewRecorder(), req)
	if got != sc.TraceID().String() {
		t.Fatalf("traceId %q", got)
	}
}
