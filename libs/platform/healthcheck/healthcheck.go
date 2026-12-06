// Package healthcheck lets a distroless service binary probe itself: the
// container image has no shell or curl, so the Compose healthcheck runs
// `<binary> -healthcheck`, which GETs /readyz on the local listener and exits
// 0 (ready) or 1 (not ready).
package healthcheck

import (
	"context"
	"fmt"
	"net"
	"net/http"
	"strings"
	"time"
)

// Flag is the single argument that selects the probe mode.
const Flag = "-healthcheck"

// Requested reports whether the program was invoked as `<binary> -healthcheck`.
func Requested(args []string) bool { return len(args) == 1 && args[0] == Flag }

// URL turns a listen address such as ":8080" or "0.0.0.0:8080" into the local
// /readyz URL.
func URL(listenAddr string) (string, error) {
	_, port, err := net.SplitHostPort(strings.TrimSpace(listenAddr))
	if err != nil || port == "" {
		return "", fmt.Errorf("healthcheck: bad listen address %q", listenAddr)
	}
	return "http://" + net.JoinHostPort("127.0.0.1", port) + "/readyz", nil
}

// Probe performs the readiness request; a non-200 answer is an error.
func Probe(ctx context.Context, listenAddr string) error {
	u, err := URL(listenAddr)
	if err != nil {
		return err
	}
	ctx, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, u, nil)
	if err != nil {
		return err
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("healthcheck: %s returned %d", u, resp.StatusCode)
	}
	return nil
}
