package api

import (
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/prometheus/client_golang/prometheus/testutil"

	"seatflow/libs/platform/admission"
	"seatflow/libs/platform/authn"
	"seatflow/services/waiting-room/internal/metrics"
	"seatflow/services/waiting-room/internal/queue"
)

const show = "6f1c2a52-0d0e-4a64-9a39-5b0b3b6f2c11"

type fakeStore struct {
	status  queue.Status
	err     error
	gotShow string
	gotUser string
	revoked bool
}

func (f *fakeStore) Join(_ context.Context, s, u string) (queue.Status, error) {
	f.gotShow, f.gotUser = s, u
	return f.status, f.err
}
func (f *fakeStore) Status(_ context.Context, s, u string) (queue.Status, error) {
	f.gotShow, f.gotUser = s, u
	return f.status, f.err
}
func (f *fakeStore) Leave(_ context.Context, s, u string) (bool, error) {
	f.gotShow, f.gotUser = s, u
	return true, f.err
}
func (f *fakeStore) Revoke(_ context.Context, s, u string) (bool, error) {
	f.gotShow, f.gotUser = s, u
	return f.revoked, f.err
}

func setup(t *testing.T) (*Handlers, *fakeStore, ed25519.PublicKey) {
	t.Helper()
	pub, priv, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	fs := &fakeStore{}
	return &Handlers{Store: fs, Key: priv, AdmitPerSec: 10}, fs, pub
}

func call(h http.HandlerFunc, method, path, showID, userParam string, u *authn.User, body string) *httptest.ResponseRecorder {
	r := httptest.NewRequest(method, path, strings.NewReader(body))
	r.SetPathValue("showId", showID)
	if userParam != "" {
		r.SetPathValue("userId", userParam)
	}
	if u != nil {
		r = r.WithContext(authn.WithUser(r.Context(), *u))
	}
	w := httptest.NewRecorder()
	h(w, r)
	return w
}

var cust = &authn.User{ID: "user-1", Roles: []string{"customer"}}

func TestJoinQueuedBody(t *testing.T) {
	h, fs, _ := setup(t)
	fs.status = queue.Status{State: queue.StateQueued, Position: 25, Size: 90}
	w := call(h.Join, "POST", "/x", show, "", cust, `{"priority":9,"joinedAt":1,"userId":"evil"}`)
	if w.Code != 200 {
		t.Fatalf("code %d %s", w.Code, w.Body)
	}
	var b map[string]any
	_ = json.Unmarshal(w.Body.Bytes(), &b)
	if b["position"].(float64) != 25 || b["estimatedWaitSeconds"].(float64) != 3 || b["admitted"] != false {
		t.Fatalf("body %v", b)
	}
	// Identity comes only from the verified JWT; the body is never read.
	if fs.gotUser != "user-1" || fs.gotShow != show {
		t.Fatalf("store called with %q %q", fs.gotShow, fs.gotUser)
	}
}

func TestAdmittedTokenBoundToUserAndShow(t *testing.T) {
	h, fs, pub := setup(t)
	now := time.Now().Unix()
	fs.status = queue.Status{State: queue.StateAdmitted, Lease: queue.Lease{JTI: "jti-1", Iat: now, Exp: now + 600}}
	w := call(h.Me, "GET", "/x", show, "", cust, "")
	if w.Code != 200 {
		t.Fatalf("code %d %s", w.Code, w.Body)
	}
	var b struct {
		Admitted bool
		Token    string `json:"admissionToken"`
		Expires  string `json:"expiresAt"`
	}
	_ = json.Unmarshal(w.Body.Bytes(), &b)
	c, err := admission.Verify(pub, b.Token, time.Now())
	if err != nil || !b.Admitted {
		t.Fatalf("verify: %v", err)
	}
	if c.UserID != "user-1" || c.ShowID != show || c.JTI != "jti-1" || c.ExpiresAt.Unix() != now+600 {
		t.Fatalf("claims %+v", c)
	}
	if _, err := time.Parse(time.RFC3339, b.Expires); err != nil {
		t.Fatal(err)
	}
	// Re-signing is deterministic: polling returns the same token.
	w2 := call(h.Me, "GET", "/x", show, "", cust, "")
	if w2.Body.String() != w.Body.String() {
		t.Fatal("token differs between polls")
	}
}

func TestValidation(t *testing.T) {
	h, _, _ := setup(t)
	for _, id := range []string{"", "abc", strings.ToUpper(show), "6f1c2a520d0e4a649a395b0b3b6f2c11", show + "x", "../etc"} {
		if w := call(h.Join, "POST", "/x", id, "", cust, ""); w.Code != 400 {
			t.Errorf("show %q: want 400 got %d", id, w.Code)
		}
	}
}

func TestRoles(t *testing.T) {
	h, _, _ := setup(t)
	svc := &authn.User{ID: "booking", Roles: []string{"service"}}
	if w := call(h.Join, "POST", "/x", show, "", svc, ""); w.Code != 403 {
		t.Fatalf("service on queue: %d", w.Code)
	}
	if w := call(h.Join, "POST", "/x", show, "", nil, ""); w.Code != 403 {
		t.Fatalf("anonymous: %d", w.Code)
	}
	if w := call(h.Revoke, "DELETE", "/x", show, "user-1", cust, ""); w.Code != 403 {
		t.Fatalf("customer on internal: %d", w.Code)
	}
	if w := call(h.Revoke, "DELETE", "/x", show, "user-1", svc, ""); w.Code != 200 {
		t.Fatalf("service revoke: %d", w.Code)
	}
	if w := call(h.Revoke, "DELETE", "/x", show, strings.Repeat("a", 200), svc, ""); w.Code != 400 {
		t.Fatalf("long user id: %d", w.Code)
	}
}

func TestErrorMapping(t *testing.T) {
	h, fs, _ := setup(t)
	for _, tc := range []struct {
		err    error
		code   int
		retry  string
		bodyHa string
	}{
		{queue.ErrRateLimited, 429, "1", "RATE_LIMITED"},
		{&queue.CooldownError{RetryAfter: 2500 * time.Millisecond}, 409, "3", "REJOIN_COOLDOWN"},
		{queue.ErrQueueFull, 503, "5", "QUEUE_FULL"},
		{fmt.Errorf("%w: boom", queue.ErrUnavailable), 503, "2", "QUEUE_UNAVAILABLE"},
		{errors.New("anything else"), 503, "2", "QUEUE_UNAVAILABLE"},
	} {
		fs.err = tc.err
		w := call(h.Join, "POST", "/x", show, "", cust, "")
		if w.Code != tc.code || w.Header().Get("Retry-After") != tc.retry || !strings.Contains(w.Body.String(), tc.bodyHa) {
			t.Errorf("%v: %d %q %s", tc.err, w.Code, w.Header().Get("Retry-After"), w.Body)
		}
		if strings.Contains(w.Body.String(), "boom") {
			t.Error("backend error text leaked to the client")
		}
	}
}

func TestMeNotInQueueAndLeave(t *testing.T) {
	h, fs, _ := setup(t)
	fs.status = queue.Status{State: queue.StateNone}
	if w := call(h.Me, "GET", "/x", show, "", cust, ""); w.Code != 404 {
		t.Fatalf("%d", w.Code)
	}
	if w := call(h.Leave, "DELETE", "/x", show, "", cust, ""); w.Code != 204 || fs.gotUser != "user-1" {
		t.Fatalf("%d", w.Code)
	}
	fs.err = queue.ErrUnavailable
	if w := call(h.Leave, "DELETE", "/x", show, "", cust, ""); w.Code != 503 {
		t.Fatalf("%d", w.Code)
	}
}

func TestEstimatedWait(t *testing.T) {
	for _, tc := range []struct {
		pos  int64
		rate int
		want int64
	}{{1, 10, 1}, {10, 10, 1}, {11, 10, 2}, {0, 10, 0}, {5, 0, 0}, {1000, 50, 20}} {
		if got := EstimatedWaitSeconds(tc.pos, tc.rate); got != tc.want {
			t.Errorf("%d/%d: got %d want %d", tc.pos, tc.rate, got, tc.want)
		}
	}
}

func TestValidUserID(t *testing.T) {
	for id, want := range map[string]bool{"a": true, "3f2b-uuid": true, "": false, "a b": false, "a\nb": false, "é": false, strings.Repeat("x", 129): false} {
		if ValidUserID(id) != want {
			t.Errorf("%q", id)
		}
	}
}

func TestJoinsAreCounted(t *testing.T) {
	h, fs, _ := setup(t)
	fs.status = queue.Status{State: queue.StateQueued, Position: 1}
	before := testutil.ToFloat64(metrics.Joins)
	u := &authn.User{ID: "user-1", Roles: []string{"customer"}}
	if w := call(h.Join, "POST", "/", show, "", u, ""); w.Code != 200 {
		t.Fatalf("join %d %s", w.Code, w.Body)
	}
	call(h.Join, "POST", "/", "not-a-uuid", "", u, "") // refused: not a join
	if got := testutil.ToFloat64(metrics.Joins) - before; got != 1 {
		t.Fatalf("joins %v", got)
	}
}
