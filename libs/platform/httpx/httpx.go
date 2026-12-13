// Package httpx holds HTTP middleware and helpers shared by SeatFlow Go services.
package httpx

import (
	"bufio"
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"net"
	"net/http"
	"runtime/debug"
	"strings"
	"time"

	"go.opentelemetry.io/otel/trace"

	"seatflow/libs/platform/logx"
)

const correlationHeader = "X-Correlation-Id"

// CorrelationFrom returns the trace and correlation IDs stored in ctx.
func CorrelationFrom(ctx context.Context) (trace, corr string) {
	return logx.IDs(ctx)
}

// WriteError writes a JSON error body {"code","message",...extra}.
func WriteError(w http.ResponseWriter, status int, code, message string, extra map[string]any) {
	body := make(map[string]any, len(extra)+2)
	for k, v := range extra {
		body[k] = v
	}
	body["code"] = code
	body["message"] = message
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(body)
}

type statusWriter struct {
	http.ResponseWriter
	status int
	wrote  bool
}

func (s *statusWriter) WriteHeader(code int) {
	// 1xx responses (100 Continue, 103 Early Hints) are informational: the final
	// status is still to come. 101 Switching Protocols is final.
	if code >= 100 && code < 200 && code != http.StatusSwitchingProtocols {
		s.ResponseWriter.WriteHeader(code)
		return
	}
	if !s.wrote {
		s.status, s.wrote = code, true
	}
	s.ResponseWriter.WriteHeader(code)
}

func (s *statusWriter) Write(b []byte) (int, error) {
	if !s.wrote {
		s.status, s.wrote = http.StatusOK, true
	}
	return s.ResponseWriter.Write(b)
}

func (s *statusWriter) Flush() {
	if f, ok := s.ResponseWriter.(http.Flusher); ok {
		f.Flush()
	}
}

func (s *statusWriter) Hijack() (net.Conn, *bufio.ReadWriter, error) {
	h, ok := s.ResponseWriter.(http.Hijacker)
	if !ok {
		return nil, nil, errors.New("httpx: hijack unsupported")
	}
	if !s.wrote {
		s.status, s.wrote = http.StatusSwitchingProtocols, true
	}
	return h.Hijack()
}

func (s *statusWriter) Unwrap() http.ResponseWriter { return s.ResponseWriter }

// Middleware propagates correlation/trace IDs, recovers panics into a JSON 500
// and writes exactly one log line per request (never headers or bodies).
func Middleware(log *slog.Logger) func(http.Handler) http.Handler {
	return func(next http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			start := time.Now()
			corr := r.Header.Get(correlationHeader)
			if !validID(corr) {
				corr = newUUID()
			}
			traceID := requestTraceID(r)
			w.Header().Set(correlationHeader, corr)

			ctx := logx.Bind(logx.With(r.Context(), traceID, corr), log)
			r2 := r.WithContext(ctx) // mux sets Pattern on this request
			sw := &statusWriter{ResponseWriter: w, status: http.StatusOK}

			defer func() {
				r.Pattern = r2.Pattern // tracing.Handler names its span after the matched route
				if rec := recover(); rec != nil {
					if rec == http.ErrAbortHandler {
						panic(rec)
					}
					// The panic value is logged by type only: it may be an error or
					// string built from request data (tokens, PII).
					logx.FromContext(ctx).Error("panic in handler",
						"panicType", fmt.Sprintf("%T", rec), "stack", string(debug.Stack()))
					if !sw.wrote {
						WriteError(sw, http.StatusInternalServerError, "INTERNAL", "internal error", nil)
					}
				}
				logx.FromContext(ctx).Info("request",
					"method", r.Method,
					"path", pathTemplate(r2),
					"status", sw.status,
					"durationMs", float64(time.Since(start).Microseconds())/1000.0)
			}()
			next.ServeHTTP(sw, r2)
		})
	}
}

// requestTraceID is the trace id of the active span, else of the traceparent header, else a new one.
func requestTraceID(r *http.Request) string {
	if sc := trace.SpanContextFromContext(r.Context()); sc.HasTraceID() {
		return sc.TraceID().String()
	}
	if id, ok := parseTraceparent(r.Header.Get("traceparent")); ok {
		return id
	}
	return randHex(16)
}

// pathTemplate returns the matched mux pattern without its method, so raw IDs
// never reach the logs; "unmatched" when no pattern was matched.
func pathTemplate(r *http.Request) string {
	p := r.Pattern
	if p == "" {
		return "unmatched"
	}
	if i := strings.IndexByte(p, ' '); i >= 0 {
		p = p[i+1:]
	}
	return p
}

func validID(s string) bool {
	if s == "" || len(s) > 128 {
		return false
	}
	for _, c := range s {
		switch {
		case c >= 'a' && c <= 'z', c >= 'A' && c <= 'Z', c >= '0' && c <= '9', c == '-', c == '_', c == '.':
		default:
			return false
		}
	}
	return true
}

// parseTraceparent extracts the 16-byte trace id from a W3C traceparent header.
func parseTraceparent(h string) (string, bool) {
	parts := strings.Split(h, "-")
	if len(parts) < 4 || len(parts[0]) != 2 || len(parts[1]) != 32 || len(parts[2]) != 16 || len(parts[3]) != 2 {
		return "", false
	}
	if parts[0] == "ff" {
		return "", false
	}
	for _, p := range parts[:4] {
		if _, err := hex.DecodeString(p); err != nil {
			return "", false
		}
	}
	if strings.Trim(parts[1], "0") == "" || strings.Trim(parts[2], "0") == "" {
		return "", false
	}
	return strings.ToLower(parts[1]), true
}

func randHex(n int) string {
	b := make([]byte, n)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

func newUUID() string {
	var b [16]byte
	_, _ = rand.Read(b[:])
	b[6] = (b[6] & 0x0f) | 0x40
	b[8] = (b[8] & 0x3f) | 0x80
	h := hex.EncodeToString(b[:])
	return h[0:8] + "-" + h[8:12] + "-" + h[12:16] + "-" + h[16:20] + "-" + h[20:]
}
