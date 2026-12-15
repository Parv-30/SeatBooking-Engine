//go:build integration

package reserve_test

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"sort"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/google/uuid"

	"github.com/prometheus/client_golang/prometheus/testutil"

	"seatflow/libs/events"
	"seatflow/libs/platform/logx"
	"seatflow/services/seat/internal/feed"
	"seatflow/services/seat/internal/metrics"
	"seatflow/services/seat/internal/outbox"
	"seatflow/services/seat/internal/redisgate"
	"seatflow/services/seat/internal/reserve"
)

func seatIDs(r reserve.Result) []string {
	var out []string
	for _, s := range r.Seats {
		out = append(out, s.SeatID)
	}
	sort.Strings(out)
	return out
}

func TestReserveHappyPath(t *testing.T) {
	f := newFX(t, 30)
	h := f.mustHold("u1", "A1", "A2", "A3")
	bk := newBooking()
	req := f.req(h, bk)
	res, err := f.svc.Reserve(context.Background(), req)
	if err != nil {
		t.Fatal(err)
	}
	if res.BookingID != bk || len(res.Seats) != 3 || res.Replayed {
		t.Fatalf("result %+v", res)
	}
	if got := strings.Join(seatIDs(res), ","); got != "A1,A2,A3" {
		t.Fatalf("seats %s", got)
	}

	// Postgres: PENDING_PAYMENT rows with unique ownership versions and reserved_until ~ deadline.
	rows, err := f.pool.Query(context.Background(),
		`SELECT seat_id, ownership_version, status, reserved_until FROM seat_booking WHERE booking_id=$1 ORDER BY seat_id`, bk)
	if err != nil {
		t.Fatal(err)
	}
	n := 0
	for rows.Next() {
		var seat, status string
		var ver int64
		var until time.Time
		if err := rows.Scan(&seat, &ver, &status, &until); err != nil {
			t.Fatal(err)
		}
		if status != "PENDING_PAYMENT" || !containsVersion(res, seat, ver) {
			t.Fatalf("row %s status=%s ver=%d result=%+v", seat, status, ver, res.Seats)
		}
		if d := until.Sub(req.Deadline); d < -3*time.Second || d > 3*time.Second {
			t.Fatalf("reserved_until %v not ~ deadline %v", until, req.Deadline)
		}
		if !until.Equal(res.ReservedUntil) {
			t.Fatalf("result reservedUntil %v != row %v", res.ReservedUntil, until)
		}
		n++
	}
	rows.Close()
	if n != 3 {
		t.Fatalf("rows=%d", n)
	}
	if got := f.q1(`SELECT count(*) FROM seat_hold_history WHERE booking_id=$1 AND transition='RESERVED'`, bk); got != 3 {
		t.Fatalf("history rows=%d", got)
	}

	// Outbox: one valid SeatsReserved, aggregate = show, seq 1.
	var body []byte
	var topic, key, agg string
	var seq int64
	if err := f.pool.QueryRow(context.Background(), `SELECT body, topic, key, aggregate_id, aggregate_seq FROM outbox WHERE aggregate_id=$1`, f.show).
		Scan(&body, &topic, &key, &agg, &seq); err != nil {
		t.Fatalf("outbox: %v", err)
	}
	env, err := events.Parse(body)
	if err != nil {
		t.Fatal(err)
	}
	if err := events.ValidatePayload("SeatsReserved", env.Payload); err != nil {
		t.Fatal(err)
	}
	if env.Type != "SeatsReserved" || env.Producer != "seat" || topic != "seat.events" || key != f.show || seq != 1 || env.AggregateSeq != 1 {
		t.Fatalf("env=%+v topic=%s key=%s seq=%d", env, topic, key, seq)
	}
	var p struct {
		BookingID string `json:"bookingId"`
		HoldID    string `json:"holdId"`
		UserID    string `json:"userId"`
		Seats     []struct {
			SeatID           string `json:"seatId"`
			OwnershipVersion int64  `json:"ownershipVersion"`
		} `json:"seats"`
	}
	if err := json.Unmarshal(env.Payload, &p); err != nil || p.BookingID != bk || p.HoldID != h.id || p.UserID != "u1" || len(p.Seats) != 3 {
		t.Fatalf("payload %s err=%v", env.Payload, err)
	}

	// Redis: RESERVED, keys expire ~ deadline.
	ctx := context.Background()
	if st := f.rdb.HGet(ctx, "holdrec:{"+f.show+"}:"+h.id, "state").Val(); st != "RESERVED" {
		t.Fatalf("holdrec state %q", st)
	}
	for _, s := range h.seats {
		ttl := f.rdb.PTTL(ctx, f.seatKey(s)).Val()
		if ttl < 9*time.Minute+50*time.Second-3*time.Second || ttl > 10*time.Minute+3*time.Second {
			t.Fatalf("seat %s ttl %v not ~ deadline", s, ttl)
		}
	}
}

func containsVersion(r reserve.Result, seat string, ver int64) bool {
	for _, s := range r.Seats {
		if s.SeatID == seat && s.OwnershipVersion == ver {
			return true
		}
	}
	return false
}

func TestReserveIdempotentRetry(t *testing.T) {
	f := newFX(t, 30)
	h := f.mustHold("u1", "B1", "B2")
	bk := newBooking()
	first, err := f.svc.Reserve(context.Background(), f.req(h, bk))
	if err != nil {
		t.Fatal(err)
	}
	prevented := testutil.ToFloat64(metrics.DoubleBookingPrevented)
	second, err := f.svc.Reserve(context.Background(), f.req(h, bk))
	if err != nil {
		t.Fatalf("retry: %v", err)
	}
	if !second.Replayed || len(second.Seats) != len(first.Seats) || !second.ReservedUntil.Equal(first.ReservedUntil) {
		t.Fatalf("first=%+v second=%+v", first, second)
	}
	for _, s := range first.Seats {
		if !containsVersion(second, s.SeatID, s.OwnershipVersion) {
			t.Fatalf("version changed on retry: %+v vs %+v", first, second)
		}
	}
	if f.rowsOf(bk) != 2 || f.q1(`SELECT count(*) FROM outbox`) != 1 || f.q1(`SELECT count(*) FROM seat_hold_history WHERE booking_id=$1`, bk) != 2 {
		t.Fatal("retry wrote extra rows")
	}

	if testutil.ToFloat64(metrics.DoubleBookingPrevented) != prevented {
		t.Fatal("a retry counted as a double booking")
	}

	// Even with the hold gone from Redis the retry succeeds and re-marks the seats.
	if _, err := f.gate.Release(context.Background(), f.show, "u1", h.id, h.gen); err != nil {
		t.Fatal(err)
	}
	f.rdb.Del(context.Background(), f.seatKey("B1"), f.seatKey("B2"))
	again, err := f.svc.Reserve(context.Background(), f.req(h, bk))
	if err != nil || !again.Replayed {
		t.Fatalf("retry after redis loss: %+v %v", again, err)
	}
	for s, st := range f.states("B1", "B2") {
		if st != "HELD" {
			t.Fatalf("seat %s not re-marked: %s", s, st)
		}
	}
	if f.q1(`SELECT count(*) FROM outbox`) != 1 {
		t.Fatal("extra outbox rows")
	}
}

func TestReserveBookingIDBoundToShow(t *testing.T) {
	f := newFX(t, 30)
	h := f.mustHold("u1", "A1")
	bk := newBooking()
	if _, err := f.svc.Reserve(context.Background(), f.req(h, bk)); err != nil {
		t.Fatal(err)
	}
	other := f.req(h, bk)
	other.ShowID = "some-other-show"
	_, err := f.svc.Reserve(context.Background(), other)
	f.wantCode(err, http.StatusConflict, "BOOKING_ID_CONFLICT")
}

func TestCrashAfterToReservingFreesKeysAfterTTL(t *testing.T) {
	f := newFX(t, 30, func(c *reserve.Config) { c.ReservingTTL = 300 * time.Millisecond })
	h := f.mustHold("u1", "A1", "A2")
	f.svc.Hooks.AfterToReserving = func(context.Context) error { return errCrash }
	bk := newBooking()
	if _, err := f.svc.Reserve(context.Background(), f.req(h, bk)); err == nil || !strings.Contains(err.Error(), errCrash.Error()) {
		t.Fatalf("want crash, got %v", err)
	}
	if f.rowsOf(bk) != 0 || f.q1(`SELECT count(*) FROM outbox`) != 0 {
		t.Fatal("rows written by a crashed reserve")
	}
	for s, st := range f.states("A1", "A2") {
		if st != "HELD" {
			t.Fatalf("seat %s should still be blocked while RESERVING: %s", s, st)
		}
	}
	time.Sleep(600 * time.Millisecond)
	for s, st := range f.states("A1", "A2") {
		if st != "FREE" {
			t.Fatalf("seat %s not freed by the RESERVING TTL: %s", s, st)
		}
	}
	// Hold works again for another user.
	if h2, res := f.hold("u2", "A1", "A2"); !res.OK {
		t.Fatalf("hold after TTL: %+v %+v", res, h2)
	}
}

func TestCrashAfterCommitBeforeToReservedThenRetryRepairs(t *testing.T) {
	for _, tc := range []struct {
		name  string
		ttl   time.Duration
		sleep time.Duration
	}{
		{"hold still RESERVING", 10 * time.Second, 0},
		{"reserving ttl lapsed before retry", 200 * time.Millisecond, 500 * time.Millisecond},
	} {
		t.Run(tc.name, func(t *testing.T) {
			f := newFX(t, 30, func(c *reserve.Config) { c.ReservingTTL = tc.ttl })
			h := f.mustHold("u1", "B1", "B2", "B3")
			f.svc.Hooks.AfterCommit = func(context.Context) error { return errCrash }
			bk := newBooking()
			if _, err := f.svc.Reserve(context.Background(), f.req(h, bk)); err == nil || !strings.Contains(err.Error(), errCrash.Error()) {
				t.Fatalf("want crash, got %v", err)
			}
			if f.rowsOf(bk) != 3 || f.q1(`SELECT count(*) FROM outbox`) != 1 {
				t.Fatal("commit did not persist rows + outbox")
			}
			time.Sleep(tc.sleep)
			f.svc.Hooks = reserve.Hooks{}
			res, err := f.svc.Reserve(context.Background(), f.req(h, bk))
			if err != nil || !res.Replayed || len(res.Seats) != 3 {
				t.Fatalf("retry: %+v %v", res, err)
			}
			if f.rowsOf(bk) != 3 || f.q1(`SELECT count(*) FROM outbox`) != 1 {
				t.Fatal("retry wrote extra rows")
			}
			for _, s := range h.seats {
				ttl := f.rdb.PTTL(context.Background(), f.seatKey(s)).Val()
				if ttl < 9*time.Minute {
					t.Fatalf("seat %s not repaired, ttl %v", s, ttl)
				}
			}
		})
	}
}

func TestBeforeCommitFailureRollsBackAndFreesKeys(t *testing.T) {
	f := newFX(t, 30)
	h := f.mustHold("u1", "B4", "B5")
	f.svc.Hooks.BeforeCommit = func(context.Context) error { return errCrash }
	bk := newBooking()
	if _, err := f.svc.Reserve(context.Background(), f.req(h, bk)); err == nil {
		t.Fatal("want failure")
	}
	if f.rowsOf(bk) != 0 || f.q1(`SELECT count(*) FROM outbox`) != 0 || f.q1(`SELECT count(*) FROM seat_hold_history`) != 0 ||
		f.q1(`SELECT count(*) FROM aggregate_seq`) != 0 {
		t.Fatal("rollback left rows behind (including aggregate_seq)")
	}
	for s, st := range f.states("B4", "B5") {
		if st != "FREE" {
			t.Fatalf("seat %s not freed by AbortReserving: %s", s, st)
		}
	}
	if n := f.rdb.Exists(context.Background(), "holdrec:{"+f.show+"}:"+h.id).Val(); n != 0 {
		t.Fatal("holdrec not removed")
	}
}

func TestConflictReportsAllConflictingSeatsAndLeavesNoPartialRows(t *testing.T) {
	f := newFX(t, 30)
	// Redis forgot (forced): another booking already owns A2 and A3 in Postgres.
	for _, s := range []string{"A2", "A3"} {
		if _, err := f.pool.Exec(context.Background(),
			`INSERT INTO seat_booking (show_id, seat_id, booking_id, ownership_version, status, reserved_until)
			 VALUES ($1,$2,'other-bk',nextval('ownership_seq'),'PENDING_PAYMENT', now() + interval '10 minutes')`, f.show, s); err != nil {
			t.Fatal(err)
		}
	}
	h := f.mustHold("u1", "A1", "A2", "A3", "A4")
	bk := newBooking()
	_, err := f.svc.Reserve(context.Background(), f.req(h, bk))
	e := f.wantCode(err, http.StatusConflict, "SEAT_CONFLICT")
	sort.Strings(e.SeatIDs)
	if strings.Join(e.SeatIDs, ",") != "A2,A3" {
		t.Fatalf("conflicting seats %v, want A2,A3", e.SeatIDs)
	}
	if f.rowsOf(bk) != 0 || f.q1(`SELECT count(*) FROM seat_booking`) != 2 || f.q1(`SELECT count(*) FROM outbox`) != 0 {
		t.Fatal("partial rows left behind")
	}
	for s, st := range f.states("A1", "A4") {
		if st != "FREE" {
			t.Fatalf("hold not released after conflict: %s %s", s, st)
		}
	}
}

func TestFencingGenerationBumpInvalidatesOldToken(t *testing.T) {
	f := newFX(t, 30)
	h := f.mustHold("u1", "A1")
	f.runID.Store("reserve-test-run-2") // Redis "restarted"
	if err := f.gen.Check(context.Background()); err != nil {
		t.Fatal(err)
	}
	_, err := f.svc.Reserve(context.Background(), f.req(h, newBooking()))
	f.wantCode(err, http.StatusConflict, "HOLD_INVALID")
	if f.q1(`SELECT count(*) FROM seat_booking`) != 0 {
		t.Fatal("rows written with a stale token")
	}
}

func TestFencingGenerationReCheckedUnderShareLock(t *testing.T) {
	f := newFX(t, 30)
	h := f.mustHold("u1", "A1")
	// The generation moves in Postgres between ToReserving and the transaction.
	f.svc.Hooks.AfterToReserving = func(ctx context.Context) error {
		_, err := f.pool.Exec(ctx, `UPDATE redis_generation SET generation = generation + 1`)
		return err
	}
	_, err := f.svc.Reserve(context.Background(), f.req(h, newBooking()))
	f.wantCode(err, http.StatusConflict, "HOLD_INVALID")
	if f.q1(`SELECT count(*) FROM seat_booking`) != 0 {
		t.Fatal("rows written under a stale generation")
	}
}

func TestForgedCounterOrHoldRejected(t *testing.T) {
	f := newFX(t, 30)
	h := f.mustHold("u1", "A1")
	for name, mut := range map[string]func(*reserve.Request){
		"counter":    func(r *reserve.Request) { r.Fencing.Counter++ },
		"holdId":     func(r *reserve.Request) { r.HoldID = "00000000-0000-4000-8000-000000000000" },
		"userId":     func(r *reserve.Request) { r.UserID = "u2" },
		"future gen": func(r *reserve.Request) { r.Fencing.Generation++ },
	} {
		req := f.req(h, newBooking())
		mut(&req)
		_, err := f.svc.Reserve(context.Background(), req)
		e := asErr(t, err)
		if e.Code != "HOLD_INVALID" {
			t.Fatalf("%s: %+v", name, e)
		}
	}
	// None of the rejected attempts may have disturbed the real hold.
	if st := f.rdb.HGet(context.Background(), "holdrec:{"+f.show+"}:"+h.id, "state").Val(); st != "HELD" {
		t.Fatalf("hold state %q after rejected attempts", st)
	}
	if _, err := f.svc.Reserve(context.Background(), f.req(h, newBooking())); err != nil {
		t.Fatalf("legit reserve after forged attempts: %v", err)
	}
}

func TestOutdatedShowVersionRejected(t *testing.T) {
	f := newFX(t, 30)
	h := f.mustHold("u1", "A1")
	// Lag window: Postgres moved on, Redis holds not yet invalidated.
	if _, err := f.pool.Exec(context.Background(), `UPDATE show_state SET show_version = 4 WHERE show_id=$1`, f.show); err != nil {
		t.Fatal(err)
	}
	_, err := f.svc.Reserve(context.Background(), f.req(h, newBooking()))
	f.wantCode(err, http.StatusConflict, "SHOW_VERSION_MISMATCH")
	if f.q1(`SELECT count(*) FROM seat_booking`) != 0 {
		t.Fatal("rows written for an outdated show version")
	}

	// A request whose version differs from the version the hold was made at.
	f2 := newFX(t, 30)
	h2 := f2.mustHold("u1", "A1")
	r := f2.req(h2, newBooking())
	r.ShowVersion = showVersion - 1
	_, err = f2.svc.Reserve(context.Background(), r)
	f2.wantCode(err, http.StatusConflict, "SHOW_VERSION_MISMATCH")
}

func TestClosedOrCancelledShowRejected(t *testing.T) {
	for _, status := range []string{"CANCELLED", "CLOSED"} {
		t.Run(status, func(t *testing.T) {
			f := newFX(t, 30)
			h := f.mustHold("u1", "A1")
			if _, err := f.pool.Exec(context.Background(), `UPDATE show_state SET status=$2 WHERE show_id=$1`, f.show, status); err != nil {
				t.Fatal(err)
			}
			_, err := f.svc.Reserve(context.Background(), f.req(h, newBooking()))
			f.wantCode(err, http.StatusConflict, "SHOW_NOT_BOOKABLE")
			if f.q1(`SELECT count(*) FROM seat_booking`) != 0 {
				t.Fatal("rows written for a non-open show")
			}
		})
	}
}

func TestUnknownShowRejected(t *testing.T) {
	f := newFX(t, 30)
	h := f.mustHold("u1", "A1")
	if _, err := f.pool.Exec(context.Background(), `DELETE FROM show_layout WHERE show_id=$1`, f.show); err != nil {
		t.Fatal(err)
	}
	if _, err := f.pool.Exec(context.Background(), `DELETE FROM show_state WHERE show_id=$1`, f.show); err != nil {
		t.Fatal(err)
	}
	_, err := f.svc.Reserve(context.Background(), f.req(h, newBooking()))
	f.wantCode(err, http.StatusNotFound, "SHOW_NOT_FOUND")
}

func TestStaleOrReleasedHoldRejected(t *testing.T) {
	f := newFX(t, 30)
	h := f.mustHold("u1", "A1", "A2")
	if res, err := f.gate.Release(context.Background(), f.show, "u1", h.id, h.gen); err != nil || !res.OK {
		t.Fatalf("release: %+v %v", res, err)
	}
	_, err := f.svc.Reserve(context.Background(), f.req(h, newBooking()))
	f.wantCode(err, http.StatusConflict, "HOLD_INVALID")

	// A hold that expired / was lost: seat keys gone but uhold + holdrec remain.
	h2 := f.mustHold("u2", "B1")
	f.rdb.Del(context.Background(), f.seatKey("B1"))
	_, err = f.svc.Reserve(context.Background(), f.req(h2, newBooking()))
	f.wantCode(err, http.StatusConflict, "HOLD_INVALID")
	if f.q1(`SELECT count(*) FROM seat_booking`) != 0 {
		t.Fatal("rows written for a lost hold")
	}
}

func TestDeadlineClampedToHardCap(t *testing.T) {
	f := newFX(t, 30)
	h := f.mustHold("u1", "A1")
	req := f.req(h, newBooking())
	req.Deadline = time.Now().Add(3 * time.Hour)
	res, err := f.svc.Reserve(context.Background(), req)
	if err != nil {
		t.Fatal(err)
	}
	var secs float64
	if err := f.pool.QueryRow(context.Background(), `SELECT extract(epoch FROM reserved_until - now()) FROM seat_booking WHERE booking_id=$1`, req.BookingID).Scan(&secs); err != nil {
		t.Fatal(err)
	}
	if secs > 15*60 || secs < 15*60-5 {
		t.Fatalf("reserved_until is %.1fs ahead, want ~900 (hard cap)", secs)
	}
	_ = res

	h2 := f.mustHold("u2", "A2")
	past := f.req(h2, newBooking())
	past.Deadline = time.Now().Add(-time.Minute)
	_, err = f.svc.Reserve(context.Background(), past)
	f.wantCode(err, http.StatusBadRequest, "VALIDATION_ERROR")
	zero := f.req(h2, newBooking())
	zero.Deadline = time.Time{}
	_, err = f.svc.Reserve(context.Background(), zero)
	f.wantCode(err, http.StatusBadRequest, "VALIDATION_ERROR")
}

func TestRequestValidation(t *testing.T) {
	f := newFX(t, 30)
	h := f.mustHold("u1", "A1")
	for name, mut := range map[string]func(*reserve.Request){
		"empty booking": func(r *reserve.Request) { r.BookingID = "" },
		"bad booking":   func(r *reserve.Request) { r.BookingID = "a b" },
		"brace show":    func(r *reserve.Request) { r.ShowID = "x{y}" },
		"empty hold":    func(r *reserve.Request) { r.HoldID = "" },
		"empty user":    func(r *reserve.Request) { r.UserID = "" },
		"comma user":    func(r *reserve.Request) { r.UserID = "a,b" },
		"neg version":   func(r *reserve.Request) { r.ShowVersion = -1 },
		"zero gen":      func(r *reserve.Request) { r.Fencing.Generation = 0 },
	} {
		req := f.req(h, newBooking())
		mut(&req)
		_, err := f.svc.Reserve(context.Background(), req)
		if e := asErr(t, err); e.Status != http.StatusBadRequest || e.Code != "VALIDATION_ERROR" {
			t.Fatalf("%s: %+v", name, e)
		}
	}
}

func TestFailsClosedWhenGenerationNotReadyOrRedisDown(t *testing.T) {
	f := newFX(t, 30)
	h := f.mustHold("u1", "A1")

	// Generation manager not ready: 503, nothing touched.
	notReady := f.newSvc(f.gate, notOK{})
	_, err := notReady.Reserve(context.Background(), f.req(h, newBooking()))
	f.wantCode(err, http.StatusServiceUnavailable, "GENERATION_RECOVERING")

	// Redis unreachable: 503 and, crucially, no Postgres-only fallback.
	down := newDownGate()
	svc := f.newSvc(down, f.gen)
	bk := newBooking()
	_, err = svc.Reserve(context.Background(), f.req(h, bk))
	f.wantCode(err, http.StatusServiceUnavailable, "REDIS_UNAVAILABLE")
	if f.q1(`SELECT count(*) FROM seat_booking`) != 0 || f.q1(`SELECT count(*) FROM outbox`) != 0 {
		t.Fatal("reserve wrote Postgres rows without the Redis ToReserving step")
	}
}

// A retry that arrives while an earlier attempt crashed after ToReserving (still
// RESERVING, no rows) must not be told the hold is dead: it is told to retry.
func TestRetryWhileReservingIsInFlight(t *testing.T) {
	f := newFX(t, 30)
	h := f.mustHold("u1", "A1", "A2")
	f.svc.Hooks.AfterToReserving = func(context.Context) error { return errCrash }
	bk := newBooking()
	_, _ = f.svc.Reserve(context.Background(), f.req(h, bk))
	f.svc.Hooks = reserve.Hooks{}
	_, err := f.svc.Reserve(context.Background(), f.req(h, bk))
	f.wantCode(err, http.StatusConflict, "RESERVE_IN_PROGRESS")
	if f.rowsOf(bk) != 0 {
		t.Fatal("rows written")
	}
}

// Concurrent duplicates of one booking: exactly one set of rows, one outbox
// event, and every caller gets either the identical rows or RESERVE_IN_PROGRESS.
func TestConcurrentDuplicateReserve(t *testing.T) {
	f := newFX(t, 30)
	h := f.mustHold("u1", "A1", "A2", "A3")
	bk := newBooking()
	const n = 12
	type out struct {
		res reserve.Result
		err error
	}
	outs := make(chan out, n)
	start := make(chan struct{})
	for i := 0; i < n; i++ {
		go func() {
			<-start
			r, err := f.svc.Reserve(context.Background(), f.req(h, bk))
			outs <- out{r, err}
		}()
	}
	close(start)
	var ok []reserve.Result
	for i := 0; i < n; i++ {
		o := <-outs
		switch {
		case o.err == nil:
			ok = append(ok, o.res)
		case code(o.err) == "RESERVE_IN_PROGRESS":
		default:
			t.Fatalf("unexpected: %v", o.err)
		}
	}
	if len(ok) == 0 {
		t.Fatal("nobody succeeded")
	}
	for _, r := range ok {
		for _, s := range ok[0].Seats {
			if !containsVersion(r, s.SeatID, s.OwnershipVersion) {
				t.Fatalf("different versions across duplicates: %+v vs %+v", r, ok[0])
			}
		}
	}
	if f.rowsOf(bk) != 3 || f.q1(`SELECT count(*) FROM outbox`) != 1 || f.q1(`SELECT count(*) FROM seat_hold_history`) != 3 {
		t.Fatal("duplicates wrote extra rows")
	}
	if _, err := f.svc.Reserve(context.Background(), f.req(h, bk)); err != nil {
		t.Fatalf("final retry: %v", err)
	}
}

// Two bookings race for overlapping seats inside Postgres: the second insert
// blocks on the first's uncommitted unique-index entry, then loses with ALL its
// conflicting seats once the first commits. Redis amnesia (deleted keys) is how
// two live holds on the same seats can coexist.
func TestSecondInsertBlocksOnUncommittedFirstThenConflicts(t *testing.T) {
	f := newFX(t, 30)
	hA := f.mustHold("uA", "A1", "A2", "A3")
	inTx := make(chan struct{})
	release := make(chan struct{})
	f.svc.Hooks.BeforeCommit = func(context.Context) error {
		close(inTx)
		<-release
		return nil
	}
	aDone := make(chan error, 1)
	bkA := newBooking()
	go func() { _, err := f.svc.Reserve(context.Background(), f.req(hA, bkA)); aDone <- err }()
	<-inTx // A has inserted its rows and holds them uncommitted

	// Redis loses A's seat keys; B holds an overlapping set and reserves with a
	// hook-free service. Its INSERT must wait for A.
	f.rdb.Del(context.Background(), f.seatKey("A1"), f.seatKey("A2"), f.seatKey("A3"))
	hB := f.mustHold("uB", "A2", "A3", "A4")
	svcB := f.newSvc(f.gate, f.gen)
	bDone := make(chan error, 1)
	bkB := newBooking()
	go func() { _, err := svcB.Reserve(context.Background(), f.req(hB, bkB)); bDone <- err }()
	select {
	case err := <-bDone:
		t.Fatalf("B finished before A committed: %v", err)
	case <-time.After(300 * time.Millisecond):
	}
	close(release)
	if err := <-aDone; err != nil {
		t.Fatal(err)
	}
	e := f.wantCode(<-bDone, http.StatusConflict, "SEAT_CONFLICT")
	sort.Strings(e.SeatIDs)
	if strings.Join(e.SeatIDs, ",") != "A2,A3" {
		t.Fatalf("B conflicts %v, want A2,A3", e.SeatIDs)
	}
	if f.rowsOf(bkA) != 3 || f.rowsOf(bkB) != 0 {
		t.Fatalf("rows A=%d B=%d", f.rowsOf(bkA), f.rowsOf(bkB))
	}
}

// A replay must come from the very same reservation. A reused bookingId with a
// different hold, user, seat set, show version or show is BOOKING_ID_CONFLICT,
// and the request's own hold must not be touched in Redis.
func TestReplayWithDifferentIdentityIsConflict(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	h := f.mustHold("u1", "A1", "A2")
	bk := newBooking()
	if _, err := f.svc.Reserve(ctx, f.req(h, bk)); err != nil {
		t.Fatal(err)
	}
	f.rdb.Del(ctx, f.seatKey("A1"), f.seatKey("A2")) // Redis lost them: a wrongly accepted replay would "repair" them

	h2 := f.mustHold("u2", "A5", "A6") // a different hold on a different seat set
	otherUser := f.req(h, bk)
	otherUser.UserID = "u2"
	otherVersion := f.req(h, bk)
	otherVersion.ShowVersion = showVersion + 1
	otherShow := f.req(h, bk)
	otherShow.ShowID = "another-show"
	for name, req := range map[string]reserve.Request{
		"different hold and seats": f.req(h2, bk),
		"different user":           otherUser,
		"different show version":   otherVersion,
		"different show":           otherShow,
	} {
		_, err := f.svc.Reserve(ctx, req)
		if e := asErr(t, err); e.Status != http.StatusConflict || e.Code != "BOOKING_ID_CONFLICT" {
			t.Fatalf("%s: %+v", name, e)
		}
	}
	if st := f.rdb.HGet(ctx, "holdrec:{"+f.show+"}:"+h2.id, "state").Val(); st != "HELD" {
		t.Fatalf("the other hold was touched: state %q", st)
	}
	for s, st := range f.states("A1", "A2") {
		if st != "FREE" {
			t.Fatalf("rejected replay repaired Redis for %s", s)
		}
	}
	if f.rowsOf(bk) != 2 || f.q1(`SELECT count(*) FROM seat_booking`) != 2 || f.q1(`SELECT count(*) FROM outbox`) != 1 {
		t.Fatal("rows changed by a conflicting replay")
	}
	// The genuine replay still works.
	if _, err := f.svc.Reserve(ctx, f.req(h, bk)); err != nil {
		t.Fatalf("genuine replay: %v", err)
	}
}

func TestReplayOfExpiredReservationIsExpired(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	h := f.mustHold("u1", "A1", "A2")
	bk := newBooking()
	if _, err := f.svc.Reserve(ctx, f.req(h, bk)); err != nil {
		t.Fatal(err)
	}
	if _, err := f.pool.Exec(ctx, `UPDATE seat_booking SET reserved_until = now() - interval '2 seconds' WHERE booking_id=$1`, bk); err != nil {
		t.Fatal(err)
	}
	f.rdb.Del(ctx, f.seatKey("A1"), f.seatKey("A2"))
	_, err := f.svc.Reserve(ctx, f.req(h, bk))
	f.wantCode(err, http.StatusConflict, "RESERVATION_EXPIRED")
	for s, st := range f.states("A1", "A2") {
		if st != "FREE" {
			t.Fatalf("expired replay repaired Redis for %s", s)
		}
	}
	// A CONFIRMED booking has no deadline: its replay is still a success.
	if _, err := f.pool.Exec(ctx, `UPDATE seat_booking SET status='CONFIRMED' WHERE booking_id=$1`, bk); err != nil {
		t.Fatal(err)
	}
	if res, err := f.svc.Reserve(ctx, f.req(h, bk)); err != nil || !res.Replayed {
		t.Fatalf("confirmed replay: %+v %v", res, err)
	}
}

func TestHardCapAndMinimumDeadlineValidated(t *testing.T) {
	f := newFX(t, 30)
	for _, hc := range []time.Duration{0, -time.Second} {
		if _, err := reserve.NewService(reserve.Config{HardCap: hc}, reserve.Deps{Pool: f.pool, Gate: f.gate, Gen: f.gen}); err == nil {
			t.Fatalf("HardCap %v accepted", hc)
		}
	}
	h := f.mustHold("u1", "A1")
	short := f.req(h, newBooking())
	short.Deadline = time.Now().Add(500 * time.Millisecond)
	_, err := f.svc.Reserve(context.Background(), short)
	f.wantCode(err, http.StatusBadRequest, "VALIDATION_ERROR")
	if f.q1(`SELECT count(*) FROM seat_booking`) != 0 || f.rdb.HGet(context.Background(), "holdrec:{"+f.show+"}:"+h.id, "state").Val() != "HELD" {
		t.Fatal("a rejected short deadline had side effects")
	}
	ok := f.req(h, newBooking())
	ok.Deadline = time.Now().Add(3 * time.Second)
	if _, err := f.svc.Reserve(context.Background(), ok); err != nil {
		t.Fatalf("3s deadline: %v", err)
	}
}

// A bookingId whose reservation was released must not be reusable: the
// immutable reservation record answers BOOKING_ID_CONFLICT (409), not a 503.
func TestReusedReleasedBookingIDIsConflict(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	_, bk, res := f.reserveFor("u1", "A1", "A2")
	if _, err := f.svc.Release(ctx, bk, res.Seats, "PAYMENT_FAILED"); err != nil {
		t.Fatal(err)
	}
	h2 := f.mustHold("u1", "A3")
	_, err := f.svc.Reserve(ctx, f.req(h2, bk))
	f.wantCode(err, http.StatusConflict, "BOOKING_ID_CONFLICT")
	if f.rowsOf(bk) != 0 {
		t.Fatal("the reused bookingId got rows")
	}
}

// The seat of a released reservation can be reserved by a different booking.
func TestSameSeatReReservedByDifferentBookingAfterRelease(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	_, bkA, resA := f.reserveFor("u1", "A1", "A2")
	if _, err := f.svc.Release(ctx, bkA, resA.Seats, "PAYMENT_FAILED"); err != nil {
		t.Fatal(err)
	}
	_, bkB, resB := f.reserveFor("u2", "A1", "A2")
	if f.rowsOf(bkA) != 0 || f.rowsOf(bkB) != 2 {
		t.Fatalf("rows A=%d B=%d", f.rowsOf(bkA), f.rowsOf(bkB))
	}
	for i, st := range resB.Seats {
		if st.OwnershipVersion <= resA.Seats[i].OwnershipVersion {
			t.Fatalf("ownership_version did not advance: %d <= %d", st.OwnershipVersion, resA.Seats[i].OwnershipVersion)
		}
	}
	// A's stale release/confirm must not touch B.
	if got, err := f.svc.Release(ctx, bkA, resA.Seats, "PAYMENT_FAILED"); err != nil || len(got.Released) != 0 {
		t.Fatalf("stale release: %+v %v", got, err)
	}
	if f.rowsOf(bkB) != 2 {
		t.Fatal("A's stale release removed B's rows")
	}
}

type recFeed struct{ resyncs atomic.Int64 }

func (*recFeed) Publish(string, ...feed.Change) {}
func (r *recFeed) Resync(string)                { r.resyncs.Add(1) }

func (f *fx) svcWithFeed(fd reserve.Feed) *reserve.Service {
	f.t.Helper()
	s, err := reserve.NewService(f.cfg, reserve.Deps{Pool: f.pool, Gate: f.gate, Gen: f.gen, Outbox: outbox.New(), Feed: fd, Log: quiet()})
	if err != nil {
		f.t.Fatal(err)
	}
	return s
}

func (f *fx) recKey(h held) string { return "holdrec:{" + f.show + "}:" + h.id }

// assertKept checks that a failed attempt wrote nothing in Postgres and that the
// hold is still HELD with (about) its original expiry, so others cannot take the
// seats.
func (f *fx) assertKept(h held, booking string) {
	f.t.Helper()
	ctx := context.Background()
	if f.rowsOf(booking) != 0 || f.q1(`SELECT count(*) FROM outbox`) != 0 || f.q1(`SELECT count(*) FROM seat_hold_history`) != 0 {
		f.t.Fatal("a failed attempt left rows behind")
	}
	if st := f.rdb.HGet(ctx, f.recKey(h), "state").Val(); st != "HELD" {
		f.t.Fatalf("hold state %q, want HELD", st)
	}
	for _, s := range h.seats {
		// The hold was made for 5 minutes; RESERVING_TTL is 10 s.
		if ttl := f.rdb.PTTL(ctx, f.seatKey(s)).Val(); ttl <= 4*time.Minute || ttl > 5*time.Minute {
			f.t.Fatalf("seat %s ttl %v, want the original hold expiry", s, ttl)
		}
	}
	if _, res := f.hold("other-user", h.seats...); res.OK || res.Err != "SEAT_HELD" {
		f.t.Fatalf("another user's hold on kept seats: %+v", res)
	}
}

func (f *fx) assertRetryReserves(h held, booking string) {
	f.t.Helper()
	res, err := f.newSvc(f.gate, f.gen).Reserve(context.Background(), f.req(h, booking))
	if err != nil || res.Replayed || len(res.Seats) != len(h.seats) {
		f.t.Fatalf("retry with the same bookingId: %+v %v", res, err)
	}
	if f.rowsOf(booking) != int64(len(h.seats)) {
		f.t.Fatal("retry wrote no rows")
	}
}

// lostReplyGate runs the real ToReserving and then reports a transport error.
// With foreign set, the script that ran counts as another attempt's: the caller
// gets an attempt id that is not the stored one.
type lostReplyGate struct {
	reserve.Gate
	foreign bool
}

func (g *lostReplyGate) ToReserving(ctx context.Context, show, user, hold string, gen int64, ttl time.Duration) (redisgate.Result, error) {
	r, err := g.Gate.ToReserving(ctx, show, user, hold, gen, ttl)
	if err != nil || !r.OK {
		return r, fmt.Errorf("test setup: real ToReserving failed: %+v %v", r, err)
	}
	if g.foreign {
		r.Attempt = uuid.NewString()
	}
	return redisgate.Result{Attempt: r.Attempt}, errors.New("i/o timeout (reply lost)")
}

func TestTransientFailureKeepsHold(t *testing.T) {
	t.Run("lock timeout", func(t *testing.T) {
		f := newFX(t, 30)
		ctx := context.Background()
		h := f.mustHold("u1", "A1", "A2")
		lock, err := f.pool.Begin(ctx)
		if err != nil {
			t.Fatal(err)
		}
		defer lock.Rollback(ctx)
		if _, err := lock.Exec(ctx, `SELECT 1 FROM show_state WHERE show_id=$1 FOR UPDATE`, f.show); err != nil {
			t.Fatal(err)
		}
		f.cfg.TxTimeout = 300 * time.Millisecond
		fd := &recFeed{}
		bk := newBooking()
		_, err = f.svcWithFeed(fd).Reserve(ctx, f.req(h, bk))
		f.wantCode(err, http.StatusServiceUnavailable, "DB_UNAVAILABLE")
		if err := lock.Rollback(ctx); err != nil {
			t.Fatal(err)
		}
		f.cfg.TxTimeout = 0
		f.assertKept(h, bk)
		if n := fd.resyncs.Load(); n != 0 {
			t.Fatalf("feed resynced %d times although the seats stay held", n)
		}
		f.assertRetryReserves(h, bk)
	})
	for _, code := range []string{"DB_UNAVAILABLE", "GENERATION_RECOVERING"} {
		t.Run(code, func(t *testing.T) {
			f := newFX(t, 30)
			h := f.mustHold("u1", "A1", "A2")
			f.svc.Hooks.BeforeCommit = func(context.Context) error {
				return &reserve.Error{Status: http.StatusServiceUnavailable, Code: code}
			}
			bk := newBooking()
			_, err := f.svc.Reserve(context.Background(), f.req(h, bk))
			f.wantCode(err, http.StatusServiceUnavailable, code)
			f.assertKept(h, bk)
			f.assertRetryReserves(h, bk)
		})
	}
	t.Run("ToReserving reply lost", func(t *testing.T) {
		f := newFX(t, 30)
		h := f.mustHold("u1", "A1", "A2")
		bk := newBooking()
		_, err := f.newSvc(&lostReplyGate{Gate: f.gate}, f.gen).Reserve(context.Background(), f.req(h, bk))
		f.wantCode(err, http.StatusServiceUnavailable, "REDIS_UNAVAILABLE")
		f.assertKept(h, bk)
		f.assertRetryReserves(h, bk)
	})
}

// A failed attempt must never revert the RESERVING hold of another attempt.
func TestFailedAttemptLeavesAnotherAttemptsHoldReserving(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	h := f.mustHold("u1", "A1", "A2")
	bk := newBooking()
	_, err := f.newSvc(&lostReplyGate{Gate: f.gate, foreign: true}, f.gen).Reserve(ctx, f.req(h, bk))
	f.wantCode(err, http.StatusServiceUnavailable, "REDIS_UNAVAILABLE")
	if st := f.rdb.HGet(ctx, f.recKey(h), "state").Val(); st != "RESERVING" {
		t.Fatalf("state %q, want the other attempt's RESERVING", st)
	}
	for _, s := range h.seats {
		if ttl := f.rdb.PTTL(ctx, f.seatKey(s)).Val(); ttl <= 0 || ttl > f.cfg.ReservingTTL {
			t.Fatalf("seat %s ttl %v changed", s, ttl)
		}
	}
}

// Every definitive pre-commit failure still releases the hold.
func TestDefinitiveFailureStillReleasesHold(t *testing.T) {
	for _, tc := range []struct {
		code   string
		status int
	}{
		{"SEAT_CONFLICT", http.StatusConflict},
		{"HOLD_INVALID", http.StatusConflict},
		{"SHOW_VERSION_MISMATCH", http.StatusConflict},
		{"SHOW_NOT_BOOKABLE", http.StatusConflict},
		{"SHOW_NOT_FOUND", http.StatusNotFound},
		{"BOOKING_ID_CONFLICT", http.StatusConflict},
		{"RESERVATION_EXPIRED", http.StatusConflict},
		{"INTERNAL", http.StatusInternalServerError},
	} {
		t.Run(tc.code, func(t *testing.T) {
			f := newFX(t, 30)
			h := f.mustHold("u1", "A1", "A2")
			f.svc.Hooks.BeforeCommit = func(context.Context) error { return &reserve.Error{Status: tc.status, Code: tc.code} }
			_, err := f.svc.Reserve(context.Background(), f.req(h, newBooking()))
			f.wantCode(err, tc.status, tc.code)
			for s, st := range f.states("A1", "A2") {
				if st != "FREE" {
					t.Fatalf("seat %s not released after %s: %s", s, tc.code, st)
				}
			}
			if f.rdb.Exists(context.Background(), f.recKey(h), "uhold:{"+f.show+"}:u1").Val() != 0 {
				t.Fatal("hold records left behind")
			}
		})
	}
}

// The original expiry passed during the attempt: the hold is removed, not revived.
func TestTransientFailureAfterHoldExpiryRemovesHold(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	h := f.mustHold("u1", "A1")
	for _, k := range []string{f.seatKey("A1"), f.recKey(h), "uhold:{" + f.show + "}:u1"} {
		if err := f.rdb.PExpire(ctx, k, 500*time.Millisecond).Err(); err != nil {
			t.Fatal(err)
		}
	}
	fd := &recFeed{}
	svc := f.svcWithFeed(fd)
	svc.Hooks.BeforeCommit = func(context.Context) error {
		time.Sleep(700 * time.Millisecond)
		return &reserve.Error{Status: http.StatusServiceUnavailable, Code: "DB_UNAVAILABLE"}
	}
	_, err := svc.Reserve(ctx, f.req(h, newBooking()))
	f.wantCode(err, http.StatusServiceUnavailable, "DB_UNAVAILABLE")
	if f.rdb.Exists(ctx, f.seatKey("A1"), f.recKey(h), "uhold:{"+f.show+"}:u1").Val() != 0 {
		t.Fatal("expired hold still has keys")
	}
	if fd.resyncs.Load() != 1 {
		t.Fatalf("feed resyncs = %d, want 1", fd.resyncs.Load())
	}
}

// A committed booking whose hold record is HELD again: the replay writes owner
// markers and drops the leftover records, so the user's next hold is not blocked.
func TestReplayOverAHeldRecordRepairsAndDropsIt(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	h := f.mustHold("u1", "A1", "A2")
	bk := newBooking()
	if _, err := f.svc.Reserve(ctx, f.req(h, bk)); err != nil {
		t.Fatal(err)
	}
	if err := f.rdb.HSet(ctx, f.recKey(h), "state", "HELD").Err(); err != nil {
		t.Fatal(err)
	}
	if res, err := f.svc.Reserve(ctx, f.req(h, bk)); err != nil || !res.Replayed {
		t.Fatalf("replay: %+v %v", res, err)
	}
	for _, s := range h.seats {
		v := f.rdb.Get(ctx, f.seatKey(s)).Val()
		if !strings.Contains(v, redisgate.OwnerMarkPrefix+bk) {
			t.Fatalf("seat %s = %q, want the owner marker", s, v)
		}
		if ttl := f.rdb.PTTL(ctx, f.seatKey(s)).Val(); ttl < 9*time.Minute || ttl > 10*time.Minute+3*time.Second {
			t.Fatalf("seat %s ttl %v, want the reservation deadline", s, ttl)
		}
	}
	if f.rdb.Exists(ctx, f.recKey(h), "uhold:{"+f.show+"}:u1").Val() != 0 {
		t.Fatal("holdrec/uhold left behind")
	}
	f.mustHold("u1", "A5")
}

// A restore that finds the hold gone tells the feed to re-read and logs why.
func TestRefusedRestoreIsLoggedAndResynced(t *testing.T) {
	for _, tc := range []struct {
		code string
		lose func(f *fx, h held) string // the key to delete during the attempt
	}{
		{"HOLD_NOT_FOUND", func(f *fx, h held) string { return f.recKey(h) }},
		{"HOLD_LOST", func(f *fx, h held) string { return f.seatKey("A2") }},
	} {
		t.Run(tc.code, func(t *testing.T) {
			f := newFX(t, 30)
			h := f.mustHold("u1", "A1", "A2")
			fd := &recFeed{}
			svc := f.svcWithFeed(fd)
			svc.Hooks.BeforeCommit = func(ctx context.Context) error {
				if err := f.rdb.Del(ctx, tc.lose(f, h)).Err(); err != nil {
					return err
				}
				return &reserve.Error{Status: http.StatusServiceUnavailable, Code: "DB_UNAVAILABLE"}
			}
			var logs bytes.Buffer
			ctx := logx.Bind(context.Background(), slog.New(slog.NewTextHandler(&logs, nil)))
			_, err := svc.Reserve(ctx, f.req(h, newBooking()))
			f.wantCode(err, http.StatusServiceUnavailable, "DB_UNAVAILABLE")
			if n := fd.resyncs.Load(); n != 1 {
				t.Fatalf("feed resyncs = %d, want 1", n)
			}
			if !strings.Contains(logs.String(), "result="+tc.code) {
				t.Fatalf("refusal %s not logged: %s", tc.code, logs.String())
			}
		})
	}
}

// When COMMIT fails the booking may or may not exist (RFC 0001 erratum 7). The hold is put
// back to HELD at its ORIGINAL expiry (never extended) so a retry finds it in both worlds.
func TestUnknownCommitNotAppliedRestoresTheHoldAtItsOriginalExpiry(t *testing.T) {
	// A short RESERVING TTL stands for Booking's retry arriving later than it.
	f := newFX(t, 30, func(c *reserve.Config) { c.ReservingTTL = 300 * time.Millisecond })
	ctx := context.Background()
	h := f.mustHold("u1", "A1", "A2")
	expiresAt := f.rdb.HGet(ctx, f.recKey(h), "expiresAt").Val()
	fd := &recFeed{}
	svc := f.svcWithFeed(fd)
	svc.Hooks.BeforeCommit = func(ctx context.Context) error {
		// Kill the reserve transaction's connection so that COMMIT itself fails: nothing is committed.
		var killed int
		err := f.pool.QueryRow(ctx, `SELECT count(*) FILTER (WHERE pg_terminate_backend(pid, 5000))
			FROM pg_stat_activity WHERE datname = current_database() AND usename = current_user
			 AND state = 'idle in transaction' AND pid <> pg_backend_pid()`).Scan(&killed)
		if err != nil || killed != 1 {
			t.Errorf("killed %d backends: %v", killed, err)
		}
		return nil
	}
	bk := newBooking()
	_, err := svc.Reserve(ctx, f.req(h, bk))
	e := f.wantCode(err, http.StatusServiceUnavailable, "DB_UNAVAILABLE")
	if !strings.Contains(e.Message, "outcome unknown") {
		t.Fatalf("not the unknown-commit branch: %v", e)
	}
	f.assertHeldAtOriginalExpiry(h, expiresAt)
	if f.rowsOf(bk) != 0 {
		t.Fatal("rows exist although the commit did not happen")
	}
	if fd.resyncs.Load() != 0 {
		t.Fatal("feed resynced for an unknown commit")
	}
	time.Sleep(700 * time.Millisecond) // past the RESERVING TTL
	f.assertHeldAtOriginalExpiry(h, expiresAt)
	// Nobody else can take the seats while the hold lives.
	if _, r := f.hold("u2", "A2"); r.OK || r.Err != "SEAT_HELD" {
		t.Fatalf("u2 on A2: %+v, want SEAT_HELD", r)
	}
	// The retry commits normally (the hook is gone: the connection is healthy).
	svc.Hooks.BeforeCommit = nil
	res, err := svc.Reserve(ctx, f.req(h, bk))
	if err != nil {
		t.Fatalf("retry: %v", err)
	}
	if res.Replayed || len(res.Seats) != 2 || f.rowsOf(bk) != 2 {
		t.Fatalf("retry result %+v rows %d", res, f.rowsOf(bk))
	}
	if st := f.rdb.HGet(ctx, f.recKey(h), "state").Val(); st != "RESERVED" {
		t.Fatalf("state %q, want RESERVED", st)
	}
	f.assertConsistent(bk, 2)
}

// COMMIT landed but its answer was lost. The hold is HELD again and the seats are owned in
// Postgres: nobody else may hold them, and the replay answers idempotently.
func TestUnknownCommitAppliedKeepsSeatsTakenAndReplaysIdempotently(t *testing.T) {
	f := newFX(t, 30, func(c *reserve.Config) { c.ReservingTTL = 300 * time.Millisecond })
	ctx := context.Background()
	h := f.mustHold("u1", "B1", "B2")
	svc := f.svcWithFeed(&recFeed{})
	svc.Hooks.AfterCommitUnknown = func(context.Context) error { return errors.New("connection lost after commit") }
	bk := newBooking()
	_, err := svc.Reserve(ctx, f.req(h, bk))
	e := f.wantCode(err, http.StatusServiceUnavailable, "DB_UNAVAILABLE")
	if !strings.Contains(e.Message, "outcome unknown") {
		t.Fatalf("not the unknown-commit branch: %v", e)
	}
	if f.rowsOf(bk) != 2 {
		t.Fatalf("rows %d, want 2 (the commit landed)", f.rowsOf(bk))
	}
	time.Sleep(700 * time.Millisecond) // past the RESERVING TTL: the retry is "late"
	for _, seat := range []string{"B1", "B2"} {
		if _, r := f.hold("u2", seat); r.OK || r.Err != "SEAT_HELD" {
			t.Fatalf("u2 on %s: %+v, want SEAT_HELD", seat, r)
		}
	}
	svc.Hooks.AfterCommitUnknown = nil
	res, err := svc.Reserve(ctx, f.req(h, bk))
	if err != nil {
		t.Fatalf("replay: %v", err)
	}
	if !res.Replayed || len(res.Seats) != 2 {
		t.Fatalf("replay result %+v", res)
	}
	for _, seat := range []string{"B1", "B2"} {
		if _, r := f.hold("u2", seat); r.OK {
			t.Fatalf("u2 got %s after the replay", seat)
		}
	}
	f.assertConsistent(bk, 2)
}

// The replay alone (no probe) must finish the job when the commit landed and the hold is HELD.
func TestReplayAfterUnknownCommitFinishesRedisWithoutTheProbe(t *testing.T) {
	f := newFX(t, 30)
	ctx := context.Background()
	h := f.mustHold("u1", "A5")
	svc := f.svcWithFeed(&recFeed{})
	bk := newBooking()
	if _, err := svc.Reserve(ctx, f.req(h, bk)); err != nil {
		t.Fatal(err)
	}
	// Put Redis back the way an unknown commit leaves it: hold present and HELD, rows committed.
	f.rdb.HSet(ctx, f.recKey(h), "state", "HELD")
	res, err := svc.Reserve(ctx, f.req(h, bk))
	if err != nil || !res.Replayed {
		t.Fatalf("replay: %+v %v", res, err)
	}
	if _, r := f.hold("u2", "A5"); r.OK {
		t.Fatal("u2 got C1")
	}
	f.assertConsistent(bk, 1)
}

// assertConsistent checks one booking's Postgres rows, history and outbox after any mix of attempts.
func (f *fx) assertConsistent(bk string, seats int64) {
	f.t.Helper()
	if n := f.q1(`SELECT count(*) FROM seat_booking WHERE booking_id=$1 AND status='PENDING_PAYMENT'`, bk); n != seats {
		f.t.Fatalf("pending rows %d, want %d", n, seats)
	}
	if n := f.q1(`SELECT count(*) FROM seat_hold_history WHERE booking_id=$1 AND transition='RESERVED'`, bk); n != seats {
		f.t.Fatalf("RESERVED history rows %d, want %d", n, seats)
	}
	if n := f.q1(`SELECT count(*) FROM seat_hold_history h JOIN seat_booking b USING (show_id, seat_id, booking_id, ownership_version) WHERE h.booking_id=$1`, bk); n != seats {
		f.t.Fatalf("history rows matching ownership_version %d, want %d", n, seats)
	}
	if n := f.q1(`SELECT count(*) FROM outbox WHERE body->'payload'->>'bookingId' = $1 AND body->>'type' = 'SeatsReserved'`, bk); n != 1 {
		f.t.Fatalf("SeatsReserved events %d, want 1", n)
	}
	if n := f.q1(`SELECT count(*) FROM (SELECT show_id, seat_id FROM seat_booking GROUP BY 1,2 HAVING count(*) > 1) d`); n != 0 {
		f.t.Fatalf("%d seats owned twice", n)
	}
}

// assertHeldAtOriginalExpiry: HELD, and every key still ends at the hold's own expiry (never extended).
func (f *fx) assertHeldAtOriginalExpiry(h held, expiresAt string) {
	f.t.Helper()
	ctx := context.Background()
	if st := f.rdb.HGet(ctx, f.recKey(h), "state").Val(); st != "HELD" {
		f.t.Fatalf("state %q, want HELD", st)
	}
	if got := f.rdb.HGet(ctx, f.recKey(h), "expiresAt").Val(); got != expiresAt {
		f.t.Fatalf("expiresAt %s, want the original %s", got, expiresAt)
	}
	for _, s := range h.seats {
		ttl := f.rdb.PTTL(ctx, f.seatKey(s)).Val()
		if ttl <= 4*time.Minute || ttl > 5*time.Minute {
			f.t.Fatalf("seat %s ttl %v, want the rest of the original 5 minutes", s, ttl)
		}
	}
}

func (f *fx) assertStillReserving(h held) {
	f.t.Helper()
	ctx := context.Background()
	if st := f.rdb.HGet(ctx, f.recKey(h), "state").Val(); st != "RESERVING" {
		f.t.Fatalf("state %q, want RESERVING", st)
	}
	for _, s := range h.seats {
		if ttl := f.rdb.PTTL(ctx, f.seatKey(s)).Val(); ttl <= 0 || ttl > f.cfg.ReservingTTL {
			f.t.Fatalf("seat %s ttl %v, want at most RESERVING_TTL", s, ttl)
		}
	}
}

type restoreDownGate struct{ reserve.Gate }

func (restoreDownGate) RestoreHeld(context.Context, string, string, string, int64, string) (redisgate.Result, error) {
	return redisgate.Result{}, errors.New("redis down")
}

// A failing restore changes nothing for the caller; the RESERVING TTL is the backstop.
func TestFailedRestoreLeavesTheReservingTTLAsBackstop(t *testing.T) {
	f := newFX(t, 30)
	h := f.mustHold("u1", "A1", "A2")
	svc := f.newSvc(restoreDownGate{f.gate}, f.gen)
	svc.Hooks.BeforeCommit = func(context.Context) error {
		return &reserve.Error{Status: http.StatusServiceUnavailable, Code: "DB_UNAVAILABLE"}
	}
	_, err := svc.Reserve(context.Background(), f.req(h, newBooking()))
	f.wantCode(err, http.StatusServiceUnavailable, "DB_UNAVAILABLE")
	f.assertStillReserving(h)
}

func TestDoubleBookingPreventedIsCounted(t *testing.T) {
	f := newFX(t, 4)
	if _, err := f.pool.Exec(context.Background(),
		`INSERT INTO seat_booking (show_id, seat_id, booking_id, ownership_version, status, reserved_until)
		 VALUES ($1,'A1','other-bk',nextval('ownership_seq'),'PENDING_PAYMENT', now() + interval '10 minutes')`, f.show); err != nil {
		t.Fatal(err)
	}
	before := testutil.ToFloat64(metrics.DoubleBookingPrevented)
	h := f.mustHold("u1", "A1")
	_, err := f.svc.Reserve(context.Background(), f.req(h, newBooking()))
	f.wantCode(err, http.StatusConflict, "SEAT_CONFLICT")
	if testutil.ToFloat64(metrics.DoubleBookingPrevented) != before+1 {
		t.Fatal("not counted")
	}
}
