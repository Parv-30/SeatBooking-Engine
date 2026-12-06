// Package logx provides structured JSON logging that always carries traceId,
// correlationId and service.
package logx

import (
	"context"
	"io"
	"log/slog"
	"os"
)

type ctxKey int

const (
	idsKey ctxKey = iota
	loggerKey
)

type ids struct{ trace, corr string }

// New returns a JSON logger writing to stdout, tagged with the service name.
func New(service string) *slog.Logger {
	return newWithWriter(service, os.Stdout)
}

func newWithWriter(service string, w io.Writer) *slog.Logger {
	return slog.New(slog.NewJSONHandler(w, nil)).With("service", service)
}

// With returns a context carrying the trace and correlation IDs.
func With(ctx context.Context, traceID, correlationID string) context.Context {
	return context.WithValue(ctx, idsKey, ids{trace: traceID, corr: correlationID})
}

// Bind returns a context carrying base as the logger FromContext decorates.
func Bind(ctx context.Context, base *slog.Logger) context.Context {
	return context.WithValue(ctx, loggerKey, base)
}

// IDs returns the trace and correlation IDs stored in ctx (empty when absent).
func IDs(ctx context.Context) (traceID, correlationID string) {
	v, _ := ctx.Value(idsKey).(ids)
	return v.trace, v.corr
}

// FromContext returns the bound logger (or slog.Default) with traceId and
// correlationId attached. The keys are always present.
func FromContext(ctx context.Context) *slog.Logger {
	base, _ := ctx.Value(loggerKey).(*slog.Logger)
	if base == nil {
		base = slog.Default()
	}
	t, c := IDs(ctx)
	return base.With("traceId", t, "correlationId", c)
}
