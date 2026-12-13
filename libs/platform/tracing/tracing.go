// Package tracing wires OpenTelemetry into the Go services. The parent of a span travels in the W3C
// traceparent HTTP header, the outbox.traceparent column and the Kafka record header, never in the event
// envelope. Without OTEL_EXPORTER_OTLP_ENDPOINT no provider is installed: spans are no-ops that only carry
// the caller's trace on.
package tracing

import (
	"context"
	"fmt"
	"net/http"
	"os"
	"strconv"

	"go.opentelemetry.io/otel"
	"go.opentelemetry.io/otel/attribute"
	"go.opentelemetry.io/otel/exporters/otlp/otlptrace/otlptracehttp"
	"go.opentelemetry.io/otel/propagation"
	"go.opentelemetry.io/otel/sdk/resource"
	sdktrace "go.opentelemetry.io/otel/sdk/trace"
	"go.opentelemetry.io/otel/trace"

	"seatflow/libs/platform/logx"
)

const header = "traceparent"

var w3c = propagation.TraceContext{}

// Init sets the W3C propagator and, when OTEL_EXPORTER_OTLP_ENDPOINT is set, an OTLP/HTTP batch exporter.
// OTEL_TRACES_SAMPLER_ARG is the share of new traces that are recorded (default 1); a sampled or unsampled
// parent decides for its children. The exporter never blocks a caller: a full queue drops spans. Call
// shutdown to flush.
func Init(ctx context.Context, service string) (shutdown func(context.Context) error, err error) {
	otel.SetTextMapPropagator(w3c)
	if os.Getenv("OTEL_EXPORTER_OTLP_ENDPOINT") == "" {
		return func(context.Context) error { return nil }, nil
	}
	ratio := 1.0
	if v := os.Getenv("OTEL_TRACES_SAMPLER_ARG"); v != "" {
		if ratio, err = strconv.ParseFloat(v, 64); err != nil || ratio < 0 || ratio > 1 {
			return nil, fmt.Errorf("tracing: OTEL_TRACES_SAMPLER_ARG must be a number from 0 to 1, got %q", v)
		}
	}
	exp, err := otlptracehttp.New(ctx) // reads the endpoint from the environment; does not dial here
	if err != nil {
		return nil, fmt.Errorf("tracing: exporter: %w", err)
	}
	log := logx.New(service)
	otel.SetErrorHandler(otel.ErrorHandlerFunc(func(err error) {
		log.Warn("tracing export failed", "error", err.Error())
	}))
	tp := sdktrace.NewTracerProvider(
		sdktrace.WithBatcher(exp),
		sdktrace.WithSampler(sdktrace.ParentBased(sdktrace.TraceIDRatioBased(ratio))),
		sdktrace.WithResource(resource.NewSchemaless(attribute.String("service.name", service))),
	)
	otel.SetTracerProvider(tp)
	return tp.Shutdown, nil
}

// Start begins a span of the given kind as a child of the span in ctx.
func Start(ctx context.Context, name string, kind trace.SpanKind) (context.Context, trace.Span) {
	return otel.Tracer("seatflow").Start(ctx, name, trace.WithSpanKind(kind))
}

// Handler continues the caller's trace in a server span named after the matched mux pattern. Wrap it around
// the whole router; httpx.Middleware copies the pattern back onto the request. Probes and scrapes are not
// traced.
func Handler(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/healthz", "/readyz", "/metrics":
			next.ServeHTTP(w, r)
			return
		}
		ctx, span := Start(w3c.Extract(r.Context(), propagation.HeaderCarrier(r.Header)), r.Method, trace.SpanKindServer)
		defer span.End()
		r = r.WithContext(ctx)
		next.ServeHTTP(w, r)
		if r.Pattern != "" {
			span.SetName(r.Pattern)
		}
	})
}

// Traceparent is the W3C header value of the span in ctx, or "" without a valid one.
func Traceparent(ctx context.Context) string {
	if !trace.SpanContextFromContext(ctx).IsValid() {
		return ""
	}
	c := propagation.MapCarrier{}
	w3c.Inject(ctx, c)
	return c[header]
}

// Extract returns ctx with the remote parent in traceparent; an empty or malformed value leaves ctx as it is.
func Extract(ctx context.Context, traceparent string) context.Context {
	if traceparent == "" {
		return ctx
	}
	return w3c.Extract(ctx, propagation.MapCarrier{header: traceparent})
}
