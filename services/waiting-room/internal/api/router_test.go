package api

import (
	"io"
	"log/slog"
	"net/http/httptest"
	"testing"

	"seatflow/libs/platform/authn/authntest"
)

// F42: lease revocation admits only the allow-listed clients.
func TestRevokeRouteAllowsOnlyListedCallers(t *testing.T) {
	v, token := authntest.New(t)
	h, fs, _ := setup(t)
	router := New(Deps{Log: slog.New(slog.NewTextHandler(io.Discard, nil)), Auth: v, Handlers: h, RevokeCallers: []string{"seatflow-booking"}})
	for _, tc := range []struct {
		name, bearer string
		want         int
	}{
		{"no token", "", 401},
		{"customer token of the allowed client", token("seatflow-booking", "customer"), 403},
		{"notification service token", token("seatflow-notification", "service"), 403},
		{"payment service token", token("seatflow-payment", "service"), 403},
		{"generic service token", token("seatflow-svc", "service"), 403},
		{"service token without azp", token("", "service"), 403},
	} {
		r := httptest.NewRequest("DELETE", "/internal/v1/shows/"+show+"/leases/user-1", nil)
		if tc.bearer != "" {
			r.Header.Set("Authorization", "Bearer "+tc.bearer)
		}
		w := httptest.NewRecorder()
		router.ServeHTTP(w, r)
		if w.Code != tc.want {
			t.Errorf("%s: %d, want %d", tc.name, w.Code, tc.want)
		}
		if fs.gotUser != "" {
			t.Fatalf("%s: the lease was revoked", tc.name)
		}
	}
	r := httptest.NewRequest("DELETE", "/internal/v1/shows/"+show+"/leases/user-1", nil)
	r.Header.Set("Authorization", "Bearer "+token("seatflow-booking", "service"))
	w := httptest.NewRecorder()
	router.ServeHTTP(w, r)
	if w.Code != 200 || fs.gotUser != "user-1" {
		t.Fatalf("booking service token: %d, revoked %q", w.Code, fs.gotUser)
	}
}
