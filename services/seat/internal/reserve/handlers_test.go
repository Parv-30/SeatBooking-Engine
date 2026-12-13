//go:build integration

package reserve_test

import (
	"bytes"
	"context"
	"crypto/rand"
	"crypto/rsa"
	"encoding/base64"
	"encoding/json"
	"math/big"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"github.com/golang-jwt/jwt/v5"

	"github.com/prometheus/client_golang/prometheus/testutil"

	"seatflow/libs/platform/authn"
	"seatflow/services/seat/internal/api"
	"seatflow/services/seat/internal/hold"
	"seatflow/services/seat/internal/metrics"
	"seatflow/services/seat/internal/reserve"
)

const (
	issuer   = "http://kc.test/realms/seatflow"
	audience = "seatflow-api"
)

type jwtEnv struct {
	v   *authn.Verifier
	key *rsa.PrivateKey
}

func newJWTEnv(t *testing.T) *jwtEnv {
	t.Helper()
	key, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		t.Fatal(err)
	}
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_ = json.NewEncoder(w).Encode(map[string]any{"keys": []map[string]string{{"kty": "RSA", "kid": "k1", "alg": "RS256", "use": "sig",
			"n": base64.RawURLEncoding.EncodeToString(key.PublicKey.N.Bytes()),
			"e": base64.RawURLEncoding.EncodeToString(big.NewInt(int64(key.PublicKey.E)).Bytes())}}})
	}))
	t.Cleanup(srv.Close)
	v, err := authn.New(authn.Config{Issuer: issuer, JWKSURL: srv.URL, Audience: audience, JWKSRefresh: time.Hour})
	if err != nil {
		t.Fatal(err)
	}
	return &jwtEnv{v: v, key: key}
}

func (e *jwtEnv) token(t *testing.T, role string) string {
	t.Helper()
	tok := jwt.NewWithClaims(jwt.SigningMethodRS256, jwt.MapClaims{"iss": issuer, "aud": []string{audience}, "sub": "svc-booking", "azp": "seatflow-booking",
		"exp": time.Now().Add(time.Hour).Unix(), "realm_access": map[string]any{"roles": []string{role}}})
	tok.Header["kid"] = "k1"
	s, err := tok.SignedString(e.key)
	if err != nil {
		t.Fatal(err)
	}
	return s
}

func post(h http.Handler, bearer string, body any) *httptest.ResponseRecorder {
	var raw []byte
	switch b := body.(type) {
	case string:
		raw = []byte(b)
	default:
		raw, _ = json.Marshal(b)
	}
	r := httptest.NewRequest("POST", "/internal/v1/reservations", bytes.NewReader(raw))
	if bearer != "" {
		r.Header.Set("Authorization", "Bearer "+bearer)
	}
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, r)
	return rec
}

func (f *fx) router(env *jwtEnv, svc *reserve.Service) http.Handler {
	return api.New(api.Deps{Log: quiet(), Auth: env.v, Hold: hold.NewHandlers(nil, nil), Reserve: reserve.NewHandlers(svc),
		ReservationCallers: []string{"seatflow-booking"}})
}

func body(f *fx, h held, booking string) map[string]any {
	return map[string]any{"bookingId": booking, "showId": f.show, "holdId": h.id, "userId": h.user, "showVersion": showVersion,
		"fencing": map[string]any{"generation": h.gen, "counter": h.ctr}, "deadline": time.Now().Add(10 * time.Minute).UTC().Format(time.RFC3339)}
}

func decodeBody(t *testing.T, rec *httptest.ResponseRecorder) map[string]any {
	t.Helper()
	var m map[string]any
	if err := json.Unmarshal(rec.Body.Bytes(), &m); err != nil {
		t.Fatalf("not JSON (%d): %s", rec.Code, rec.Body)
	}
	return m
}

func TestReservationsEndpoint(t *testing.T) {
	f := newFX(t, 30)
	env := newJWTEnv(t)
	h := f.router(env, f.svc)
	svcTok := env.token(t, "service")

	t.Run("auth", func(t *testing.T) {
		hd := f.mustHold("auth-u", "A1")
		b := body(f, hd, newBooking())
		if rec := post(h, "", b); rec.Code != 401 {
			t.Fatalf("no token: %d", rec.Code)
		}
		if rec := post(h, env.token(t, "customer"), b); rec.Code != 403 {
			t.Fatalf("customer token: %d", rec.Code)
		}
		if f.q1(`SELECT count(*) FROM seat_booking`) != 0 {
			t.Fatal("unauthenticated call reserved seats")
		}
	})

	t.Run("200 and idempotent 200", func(t *testing.T) {
		hd := f.mustHold("u1", "B1", "B2")
		b := body(f, hd, newBooking())
		rec := post(h, svcTok, b)
		if rec.Code != 200 {
			t.Fatalf("%d %s", rec.Code, rec.Body)
		}
		m := decodeBody(t, rec)
		seats, _ := m["seats"].([]any)
		if m["bookingId"] != b["bookingId"] || len(seats) != 2 || m["reservedUntil"] == "" {
			t.Fatalf("response %v", m)
		}
		first := seats[0].(map[string]any)
		if first["seatId"] != "B1" || first["ownershipVersion"].(float64) < 1 {
			t.Fatalf("seat %v", first)
		}
		again := post(h, svcTok, b)
		if again.Code != 200 || again.Body.String() != rec.Body.String() {
			t.Fatalf("retry: %d %s vs %s", again.Code, again.Body, rec.Body)
		}
	})

	t.Run("409 SEAT_CONFLICT with seatIds", func(t *testing.T) {
		f.insertOwned("A3", "someone-else", "PENDING_PAYMENT", 10)
		hd := f.mustHold("u2", "A3", "A4")
		rec := post(h, svcTok, body(f, hd, newBooking()))
		m := decodeBody(t, rec)
		ids, _ := m["seatIds"].([]any)
		if rec.Code != 409 || m["code"] != "SEAT_CONFLICT" || len(ids) != 1 || ids[0] != "A3" {
			t.Fatalf("%d %s", rec.Code, rec.Body)
		}
	})

	t.Run("409 HOLD_INVALID", func(t *testing.T) {
		hd := f.mustHold("u3", "A5")
		b := body(f, hd, newBooking())
		b["fencing"] = map[string]any{"generation": hd.gen, "counter": hd.ctr + 7}
		rec := post(h, svcTok, b)
		if rec.Code != 409 || decodeBody(t, rec)["code"] != "HOLD_INVALID" {
			t.Fatalf("%d %s", rec.Code, rec.Body)
		}
	})

	t.Run("409 SHOW_VERSION_MISMATCH", func(t *testing.T) {
		hd := f.mustHold("u4", "A6")
		b := body(f, hd, newBooking())
		b["showVersion"] = showVersion - 1
		rec := post(h, svcTok, b)
		if rec.Code != 409 || decodeBody(t, rec)["code"] != "SHOW_VERSION_MISMATCH" {
			t.Fatalf("%d %s", rec.Code, rec.Body)
		}
	})

	t.Run("400", func(t *testing.T) {
		hd := f.mustHold("u5", "A7")
		missing := body(f, hd, newBooking())
		delete(missing, "deadline")
		extra := body(f, hd, newBooking())
		extra["seatIds"] = []string{"A7"}
		for name, b := range map[string]any{"missing field": missing, "unknown field": extra, "not json": "{", "trailing": `{"a":1} {}`} {
			if rec := post(h, svcTok, b); rec.Code != 400 {
				t.Fatalf("%s: %d %s", name, rec.Code, rec.Body)
			}
		}
		bad := body(f, hd, "bad id")
		if rec := post(h, svcTok, bad); rec.Code != 400 || decodeBody(t, rec)["code"] != "VALIDATION_ERROR" {
			t.Fatalf("bad id: %d %s", rec.Code, rec.Body)
		}
	})

	t.Run("409 SHOW_NOT_BOOKABLE", func(t *testing.T) {
		hd := f.mustHold("u6", "A8")
		if _, err := f.pool.Exec(context.Background(), `UPDATE show_state SET status='CANCELLED' WHERE show_id=$1`, f.show); err != nil {
			t.Fatal(err)
		}
		defer f.pool.Exec(context.Background(), `UPDATE show_state SET status='OPEN' WHERE show_id=$1`, f.show) //nolint:errcheck
		rec := post(h, svcTok, body(f, hd, newBooking()))
		if rec.Code != 409 || decodeBody(t, rec)["code"] != "SHOW_NOT_BOOKABLE" {
			t.Fatalf("%d %s", rec.Code, rec.Body)
		}
	})

	t.Run("503 generation not ready and redis down", func(t *testing.T) {
		hd := f.mustHold("u7", "A9")
		b := body(f, hd, newBooking())
		rec := post(f.router(env, f.newSvc(f.gate, notOK{})), svcTok, b)
		if rec.Code != 503 || rec.Header().Get("Retry-After") == "" || decodeBody(t, rec)["code"] != "GENERATION_RECOVERING" {
			t.Fatalf("gen not ready: %d %s", rec.Code, rec.Body)
		}
		rec = post(f.router(env, f.newSvc(newDownGate(), f.gen)), svcTok, b)
		if rec.Code != 503 || decodeBody(t, rec)["code"] != "REDIS_UNAVAILABLE" {
			t.Fatalf("redis down: %d %s", rec.Code, rec.Body)
		}
		if f.rowsOf(b["bookingId"].(string)) != 0 {
			t.Fatal("rows written while failing closed")
		}
	})
}

func TestReserveOutcomesAreCounted(t *testing.T) {
	f := newFX(t, 4)
	env := newJWTEnv(t)
	h := f.router(env, f.svc)
	svcTok := env.token(t, "service")
	expect := func(outcome string, status int, b map[string]any) {
		t.Helper()
		c := metrics.ReserveRequests.WithLabelValues(outcome)
		before := testutil.ToFloat64(c)
		if rec := post(h, svcTok, b); rec.Code != status {
			t.Fatalf("%s: %d %s", outcome, rec.Code, rec.Body)
		}
		if testutil.ToFloat64(c) != before+1 {
			t.Errorf("%s not counted", outcome)
		}
	}
	expect("rejected", 400, map[string]any{})
	f.insertOwned("A3", "someone-else", "PENDING_PAYMENT", 10)
	expect("conflict", 409, body(f, f.mustHold("u1", "A3"), newBooking()))
	expect("reserved", 200, body(f, f.mustHold("u2", "A1"), newBooking()))
}
