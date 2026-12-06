//go:build integration

package api_test

import (
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"github.com/google/uuid"

	"seatflow/libs/platform/admission"
	"seatflow/libs/platform/authn"
	"seatflow/services/waiting-room/internal/admit"
	"seatflow/services/waiting-room/internal/api"
	"seatflow/services/waiting-room/internal/queue"
	"seatflow/services/waiting-room/internal/redistest"
)

type env struct {
	t    *testing.T
	h    *api.Handlers
	q    *queue.Queue
	pub  ed25519.PublicKey
	show string
}

func newEnv(t *testing.T) *env {
	rdb := redistest.Client(t)
	show := redistest.ShowID(t, rdb)
	pub, priv, _ := ed25519.GenerateKey(rand.Reader)
	q := queue.New(rdb, queue.Config{HeartbeatTTL: time.Minute, RejoinCooldown: 10 * time.Second, QueueMaxAge: 2 * time.Hour,
		AdmissionTTL: 10 * time.Minute, JoinRatePerSec: 2, QueueMaxLen: 1000, OpTimeout: 5 * time.Second})
	return &env{t: t, q: q, pub: pub, show: show, h: &api.Handlers{Store: q, Key: priv, AdmitPerSec: 10}}
}

func (e *env) do(fn http.HandlerFunc, method, user string, roles ...string) (int, map[string]any) {
	r := httptest.NewRequest(method, "/x", nil)
	r.SetPathValue("showId", e.show)
	r.SetPathValue("userId", user)
	r = r.WithContext(authn.WithUser(r.Context(), authn.User{ID: user, Roles: roles}))
	w := httptest.NewRecorder()
	fn(w, r)
	var b map[string]any
	_ = json.Unmarshal(w.Body.Bytes(), &b)
	return w.Code, b
}

func TestFullFlowTokenBoundAndRevocable(t *testing.T) {
	e := newEnv(t)
	ctx := context.Background()
	code, b := e.do(e.h.Join, "POST", "alice", "customer")
	if code != 200 || b["position"].(float64) != 1 || b["estimatedWaitSeconds"].(float64) != 1 {
		t.Fatalf("%d %v", code, b)
	}
	if code, _ := e.do(e.h.Join, "POST", "bob", "customer"); code != 200 {
		t.Fatal(code)
	}
	// ownership: bob only ever sees his own entry
	code, b = e.do(e.h.Me, "GET", "bob", "customer")
	if code != 200 || b["position"].(float64) != 2 {
		t.Fatalf("%d %v", code, b)
	}
	if code, _ := e.do(e.h.Me, "GET", "mallory", "customer"); code != 404 {
		t.Fatalf("stranger: %d", code)
	}
	// admit alice only
	res, err := e.q.Admit(ctx, e.show, "o", 1, 5*time.Second, []string{uuid.NewString()})
	if err != nil || len(res.Admitted) != 1 || res.Admitted[0].UserID != "alice" {
		t.Fatalf("%+v %v", res, err)
	}
	code, b = e.do(e.h.Me, "GET", "alice", "customer")
	if code != 200 || b["admitted"] != true {
		t.Fatalf("%d %v", code, b)
	}
	claims, err := admission.Verify(e.pub, b["admissionToken"].(string), time.Now())
	if err != nil || claims.UserID != "alice" || claims.ShowID != e.show || claims.JTI != res.Admitted[0].Lease.JTI {
		t.Fatalf("%+v %v", claims, err)
	}
	if d := time.Until(claims.ExpiresAt); d < 9*time.Minute || d > 10*time.Minute+5*time.Second {
		t.Fatalf("token ttl %v", d)
	}
	// bob's view of "me" never contains alice's token
	if _, b2 := e.do(e.h.Me, "GET", "bob", "customer"); b2["admissionToken"] != nil {
		t.Fatal("token leaked to another user")
	}
	// service revokes; Seat's check (EXISTS wr:{S}:revoked:<jti>) now fires
	if code, _ := e.do(e.h.Revoke, "DELETE", "alice", "customer"); code != 403 {
		t.Fatalf("customer revoke: %d", code)
	}
	code, b = e.do(e.h.Revoke, "DELETE", "alice", "service")
	if code != 200 || b["revoked"] != true {
		t.Fatalf("%d %v", code, b)
	}
	if rev, _ := e.q.IsRevoked(ctx, e.show, claims.JTI); !rev {
		t.Fatal("revocation key missing")
	}
	if code, _ := e.do(e.h.Me, "GET", "alice", "customer"); code != 404 {
		t.Fatalf("revoked lease still served: %d", code)
	}
}

func TestLeaveThenCooldown(t *testing.T) {
	e := newEnv(t)
	e.do(e.h.Join, "POST", "carol", "customer")
	if code, _ := e.do(e.h.Leave, "DELETE", "carol", "customer"); code != 204 {
		t.Fatal(code)
	}
	if code, _ := e.do(e.h.Me, "GET", "carol", "customer"); code != 404 {
		t.Fatal(code)
	}
	if code, b := e.do(e.h.Join, "POST", "carol", "customer"); code != 409 || b["code"] != "REJOIN_COOLDOWN" {
		t.Fatalf("%d %v", code, b)
	}
}

func TestSchedulerEndToEnd(t *testing.T) {
	e := newEnv(t)
	for i := 0; i < 5; i++ {
		if code, _ := e.do(e.h.Join, "POST", fmt.Sprintf("u%d", i), "customer"); code != 200 {
			t.Fatal(code)
		}
	}
	ctx, cancel := context.WithCancel(context.Background())
	s := admit.New(only{e.q, e.show}, admit.Config{RatePerSec: 100, Tick: 20 * time.Millisecond, LeaderTTL: time.Second})
	done := make(chan struct{})
	go func() { s.Run(ctx); close(done) }()
	deadline := time.Now().Add(5 * time.Second)
	for {
		code, b := e.do(e.h.Me, "GET", "u4", "customer")
		if code == 200 && b["admitted"] == true {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("never admitted")
		}
		time.Sleep(20 * time.Millisecond)
	}
	cancel()
	<-done
}

type only struct {
	*queue.Queue
	show string
}

func (o only) ActiveShows(context.Context) ([]string, error) { return []string{o.show}, nil }
