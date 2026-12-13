package api_test

import (
	"io"
	"log/slog"
	"net/http/httptest"
	"strings"
	"testing"

	"seatflow/libs/platform/authn/authntest"
	"seatflow/services/seat/internal/api"
	"seatflow/services/seat/internal/hold"
	"seatflow/services/seat/internal/reserve"
)

// F42: the internal reservation API admits only the allow-listed clients. Every request carries a body the
// handler refuses with 400 before it touches the service, so 400 means "passed the gate".
func TestReservationRoutesAllowOnlyListedCallers(t *testing.T) {
	v, token := authntest.New(t)
	h := api.New(api.Deps{Log: slog.New(slog.NewTextHandler(io.Discard, nil)), Auth: v,
		Hold: hold.NewHandlers(nil, nil), Reserve: reserve.NewHandlers(nil), ReservationCallers: []string{"seatflow-booking"}})
	routes := []struct{ method, path string }{
		{"POST", "/internal/v1/reservations"},
		{"POST", "/internal/v1/reservations/bk-1/confirm"},
		{"DELETE", "/internal/v1/reservations/bk-1"},
	}
	for _, tc := range []struct {
		name, bearer string
		want         int
	}{
		{"booking service token", token("seatflow-booking", "service"), 400},
		{"no token", "", 401},
		{"customer token of the allowed client", token("seatflow-booking", "customer"), 403},
		{"notification service token", token("seatflow-notification", "service"), 403},
		{"payment service token", token("seatflow-payment", "service"), 403},
		{"generic service token", token("seatflow-svc", "service"), 403},
		{"service token without azp", token("", "service"), 403},
	} {
		for _, route := range routes {
			r := httptest.NewRequest(route.method, route.path, strings.NewReader("{"))
			if tc.bearer != "" {
				r.Header.Set("Authorization", "Bearer "+tc.bearer)
			}
			w := httptest.NewRecorder()
			h.ServeHTTP(w, r)
			if w.Code != tc.want {
				t.Errorf("%s: %s %s = %d, want %d", tc.name, route.method, route.path, w.Code, tc.want)
			}
		}
	}
}

func TestMetricsAreExposed(t *testing.T) {
	v, _ := authntest.New(t)
	h := api.New(api.Deps{Log: slog.New(slog.NewTextHandler(io.Discard, nil)), Auth: v, Hold: hold.NewHandlers(nil, nil)})
	w := httptest.NewRecorder()
	h.ServeHTTP(w, httptest.NewRequest("GET", "/metrics", nil))
	body := w.Body.String()
	if w.Code != 200 {
		t.Fatalf("code %d", w.Code)
	}
	for _, name := range []string{"seat_hold_requests_total", "seat_hold_duration_seconds_bucket", "seat_reserve_requests_total",
		"seat_double_booking_prevented_total", "seat_hold_events_lost_total", "seat_feed_dropped_total"} {
		if !strings.Contains(body, name) {
			t.Errorf("no %s", name)
		}
	}
}
