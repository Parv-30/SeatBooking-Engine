package tracing_test

import (
	"context"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"

	"go.opentelemetry.io/otel"
	sdktrace "go.opentelemetry.io/otel/sdk/trace"
	"go.opentelemetry.io/otel/sdk/trace/tracetest"
	"go.opentelemetry.io/otel/trace"
	"go.opentelemetry.io/otel/trace/noop"

	"seatflow/libs/platform/httpx"
	"seatflow/libs/platform/tracing"
)

const (
	parentTrace = "4bf92f3577b34da6a3ce929d0e0e4736"
	parent      = "00-" + parentTrace + "-00f067aa0ba902b7-01"
)

func initFor(t *testing.T, endpoint string) func(context.Context) error {
	t.Helper()
	t.Setenv("OTEL_EXPORTER_OTLP_ENDPOINT", endpoint)
	shutdown, err := tracing.Init(context.Background(), "test-svc")
	if err != nil {
		t.Fatal(err)
	}
	return shutdown
}

// recorder installs an in-memory provider for one test.
func recorder(t *testing.T) *tracetest.SpanRecorder {
	t.Helper()
	rec := tracetest.NewSpanRecorder()
	otel.SetTracerProvider(sdktrace.NewTracerProvider(sdktrace.WithSpanProcessor(rec)))
	t.Cleanup(func() { otel.SetTracerProvider(noop.NewTracerProvider()) })
	return rec
}

func TestTraceparentNeedsAValidSpan(t *testing.T) {
	_ = initFor(t, "")
	if got := tracing.Traceparent(context.Background()); got != "" {
		t.Fatalf("%q", got)
	}
	if got := tracing.Traceparent(tracing.Extract(context.Background(), parent)); got != parent {
		t.Fatalf("round trip: %q", got)
	}
	for _, bad := range []string{"", "garbage"} {
		if got := tracing.Traceparent(tracing.Extract(context.Background(), bad)); got != "" {
			t.Fatalf("Extract(%q) gave %q", bad, got)
		}
	}
}

// Without an endpoint the propagator still works and requests carry the caller's trace.
func TestHandlerWithoutExporterKeepsTheCallersTrace(t *testing.T) {
	shutdown := initFor(t, "")
	var got string
	h := tracing.Handler(http.HandlerFunc(func(_ http.ResponseWriter, r *http.Request) {
		got = tracing.Traceparent(r.Context())
	}))
	req := httptest.NewRequest("GET", "/x", nil)
	req.Header.Set("traceparent", parent)
	h.ServeHTTP(httptest.NewRecorder(), req)
	if got != parent {
		t.Fatalf("%q", got)
	}
	if err := shutdown(context.Background()); err != nil {
		t.Fatal(err)
	}
}

func TestHandlerSpanIsNamedAfterTheRoutePattern(t *testing.T) {
	_ = initFor(t, "")
	rec := recorder(t)
	mux := http.NewServeMux()
	var inHandler trace.SpanContext
	mux.HandleFunc("GET /shows/{id}", func(_ http.ResponseWriter, r *http.Request) {
		inHandler = trace.SpanContextFromContext(r.Context())
	})
	mux.HandleFunc("GET /healthz", func(http.ResponseWriter, *http.Request) {})
	mux.HandleFunc("GET /metrics", func(http.ResponseWriter, *http.Request) {})
	h := tracing.Handler(httpx.Middleware(slog.New(slog.NewTextHandler(io.Discard, nil)))(mux))

	req := httptest.NewRequest("GET", "/shows/42", nil)
	req.Header.Set("traceparent", parent)
	h.ServeHTTP(httptest.NewRecorder(), req)
	h.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest("GET", "/healthz", nil))
	h.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest("GET", "/metrics", nil))

	spans := rec.Ended()
	if len(spans) != 1 {
		t.Fatalf("want one span (probes and scrapes are not traced), got %d", len(spans))
	}
	s := spans[0]
	if s.Name() != "GET /shows/{id}" || s.SpanKind() != trace.SpanKindServer {
		t.Fatalf("name %q kind %v", s.Name(), s.SpanKind())
	}
	if s.SpanContext().TraceID().String() != parentTrace || !s.SpanContext().Equal(inHandler) {
		t.Fatalf("span %v handler %v", s.SpanContext(), inHandler)
	}
}

func TestInitExportsToTheEndpoint(t *testing.T) {
	var posts atomic.Int32
	col := httptest.NewServer(http.HandlerFunc(func(_ http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/v1/traces" {
			posts.Add(1)
		}
	}))
	defer col.Close()
	shutdown := initFor(t, col.URL)
	t.Cleanup(func() { otel.SetTracerProvider(noop.NewTracerProvider()) })
	_, span := otel.Tracer("t").Start(context.Background(), "work")
	span.End()
	if err := shutdown(context.Background()); err != nil {
		t.Fatal(err)
	}
	if posts.Load() == 0 {
		t.Fatal("nothing exported")
	}
}

func TestSampleRatioZeroRecordsNothing(t *testing.T) {
	col := httptest.NewServer(http.NotFoundHandler())
	defer col.Close()
	t.Setenv("OTEL_TRACES_SAMPLER_ARG", "0")
	shutdown := initFor(t, col.URL)
	t.Cleanup(func() { otel.SetTracerProvider(noop.NewTracerProvider()) })
	defer shutdown(context.Background())
	_, span := otel.Tracer("t").Start(context.Background(), "work")
	defer span.End()
	if span.IsRecording() || !span.SpanContext().IsValid() {
		t.Fatal("ratio 0 must keep ids but not record")
	}
}

func TestBadSampleRatioIsRefused(t *testing.T) {
	t.Setenv("OTEL_EXPORTER_OTLP_ENDPOINT", "http://127.0.0.1:1")
	t.Setenv("OTEL_TRACES_SAMPLER_ARG", "lots")
	if _, err := tracing.Init(context.Background(), "s"); err == nil {
		t.Fatal("accepted")
	}
}
