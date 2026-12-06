package healthcheck

import (
	"context"
	"net"
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestRequested(t *testing.T) {
	for _, tc := range []struct {
		args []string
		want bool
	}{{nil, false}, {[]string{"-healthcheck"}, true}, {[]string{"-healthcheck", "x"}, false}, {[]string{"serve"}, false}} {
		if got := Requested(tc.args); got != tc.want {
			t.Errorf("Requested(%v) = %v, want %v", tc.args, got, tc.want)
		}
	}
}

func TestURL(t *testing.T) {
	for _, tc := range []struct {
		in, want string
		bad      bool
	}{{":8080", "http://127.0.0.1:8080/readyz", false}, {"0.0.0.0:9", "http://127.0.0.1:9/readyz", false},
		{"8080", "", true}, {"", "", true}} {
		got, err := URL(tc.in)
		if (err != nil) != tc.bad || got != tc.want {
			t.Errorf("URL(%q) = %q, %v", tc.in, got, err)
		}
	}
}

func TestProbe(t *testing.T) {
	status := http.StatusOK
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/readyz" {
			w.WriteHeader(http.StatusNotFound)
			return
		}
		w.WriteHeader(status)
	}))
	defer srv.Close()
	_, port, _ := net.SplitHostPort(srv.Listener.Addr().String())
	if err := Probe(context.Background(), ":"+port); err != nil {
		t.Fatalf("ready: %v", err)
	}
	status = http.StatusServiceUnavailable
	if err := Probe(context.Background(), ":"+port); err == nil {
		t.Fatal("503 must fail the probe")
	}
}
