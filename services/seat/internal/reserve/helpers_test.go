//go:build integration

package reserve_test

import (
	"context"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"sync/atomic"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/redis/go-redis/v9"

	"seatflow/services/seat/internal/db/dbtest"
	"seatflow/services/seat/internal/generation"
	"seatflow/services/seat/internal/layout"
	"seatflow/services/seat/internal/outbox"
	"seatflow/services/seat/internal/redisgate"
	"seatflow/services/seat/internal/redisgate/redistest"
	"seatflow/services/seat/internal/reserve"
)

var errCrash = errors.New("simulated crash")

func quiet() *slog.Logger { return slog.New(slog.NewTextHandler(io.Discard, nil)) }

const showVersion = 3

// fx is the real stack: Postgres, Redis, Gate, generation manager, reserve service.
type fx struct {
	t     *testing.T
	pool  *pgxpool.Pool
	rdb   *redis.Client
	gate  *redisgate.Gate
	gen   *generation.Manager
	runID atomic.Value
	store *layout.Store
	svc   *reserve.Service
	rec   *reserve.Recovery
	show  string
	seats []string
	cfg   reserve.Config
}

func newFX(t *testing.T, nSeats int, mod ...func(*reserve.Config)) *fx {
	t.Helper()
	f := &fx{t: t, pool: dbtest.Pool(t), rdb: redistest.Client(t)}
	f.gate = redisgate.New(f.rdb)
	f.store = layout.New(f.pool)
	f.show = redistest.ShowID(t, f.rdb)
	f.runID.Store("reserve-test-run")
	f.gen = generation.New(f.pool, f.rdb, quiet(), generation.Config{LockTimeout: 2 * time.Second})
	f.gen.RunIDFunc = func(context.Context) (string, error) { return f.runID.Load().(string), nil }
	if err := f.gen.Check(context.Background()); err != nil || !f.gen.Ready() {
		t.Fatalf("generation not ready: %v", err)
	}
	f.seats = layout.GenerateSeatIDs(nSeats, 20)
	tx, err := f.pool.Begin(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	if err := f.store.Upsert(context.Background(), tx, layout.ShowSnapshot{ShowID: f.show, ShowVersion: showVersion,
		Status: layout.StatusOpen, Hot: false, LayoutVersion: 1, SeatIDs: f.seats}); err != nil {
		t.Fatal(err)
	}
	if err := tx.Commit(context.Background()); err != nil {
		t.Fatal(err)
	}
	if err := f.gate.LoadLayout(context.Background(), f.show, f.seats); err != nil {
		t.Fatal(err)
	}
	f.cfg = reserve.Config{HardCap: 15 * time.Minute, ReservingTTL: 10 * time.Second}
	for _, m := range mod {
		m(&f.cfg)
	}
	f.svc = f.newSvc(f.gate, f.gen)
	f.rec = reserve.NewRecovery(f.pool, f.gate, f.gen, quiet())
	return f
}

func (f *fx) newSvc(g reserve.Gate, gen reserve.Generation) *reserve.Service {
	s, err := reserve.NewService(f.cfg, reserve.Deps{Pool: f.pool, Gate: g, Gen: gen, Outbox: outbox.New(), Log: quiet()})
	if err != nil {
		f.t.Fatal(err)
	}
	return s
}

// held is a live Redis hold made through the real Gate.
type held struct {
	id, user string
	seats    []string
	gen, ctr int64
}

func (f *fx) hold(user string, seats ...string) (held, redisgate.Result) {
	f.t.Helper()
	gen, ok := f.gen.Current()
	if !ok {
		return held{}, redisgate.Result{Err: "NOT_READY"}
	}
	h := held{id: uuid.NewString(), user: user, seats: seats, gen: gen}
	res, err := f.gate.Hold(context.Background(), redisgate.HoldParams{ShowID: f.show, UserID: user, HoldID: h.id, SeatIDs: seats,
		ShowVersion: showVersion, Generation: gen, TTL: 5 * time.Minute, MaxSeats: 6, Now: time.Now()})
	if err != nil {
		f.t.Fatalf("hold: %v", err)
	}
	h.ctr = res.Counter
	return h, res
}

func (f *fx) mustHold(user string, seats ...string) held {
	f.t.Helper()
	h, res := f.hold(user, seats...)
	if !res.OK {
		f.t.Fatalf("hold %v: %+v", seats, res)
	}
	return h
}

var bookingSeq atomic.Int64

func newBooking() string { return fmt.Sprintf("bk-%s-%d", uuid.NewString()[:8], bookingSeq.Add(1)) }

func (f *fx) req(h held, booking string) reserve.Request {
	return reserve.Request{BookingID: booking, ShowID: f.show, HoldID: h.id, UserID: h.user, ShowVersion: showVersion,
		Fencing: reserve.Fencing{Generation: h.gen, Counter: h.ctr}, Deadline: time.Now().Add(10 * time.Minute)}
}

func (f *fx) q1(sql string, args ...any) int64 {
	f.t.Helper()
	var n int64
	if err := f.pool.QueryRow(context.Background(), sql, args...).Scan(&n); err != nil {
		f.t.Fatalf("%s: %v", sql, err)
	}
	return n
}

func (f *fx) rowsOf(booking string) int64 {
	return f.q1(`SELECT count(*) FROM seat_booking WHERE booking_id=$1`, booking)
}

func (f *fx) seatKey(seat string) string { return "hold:{" + f.show + "}:" + seat }

func (f *fx) states(seats ...string) map[string]string {
	f.t.Helper()
	m, err := f.gate.SeatStates(context.Background(), f.show, seats)
	if err != nil {
		f.t.Fatal(err)
	}
	return m
}

func asErr(t *testing.T, err error) *reserve.Error {
	t.Helper()
	var e *reserve.Error
	if !errors.As(err, &e) {
		t.Fatalf("want *reserve.Error, got %T %v", err, err)
	}
	return e
}

func (f *fx) wantCode(err error, status int, code string) *reserve.Error {
	f.t.Helper()
	e := asErr(f.t, err)
	if e.Status != status || e.Code != code {
		f.t.Fatalf("got %d %s (%s), want %d %s", e.Status, e.Code, e.Message, status, code)
	}
	return e
}

type notOK struct{}

func (notOK) Current() (int64, bool) { return 0, false }

// newDownGate is a Gate whose Redis is unreachable.
func newDownGate() reserve.Gate {
	rdb := redis.NewClient(&redis.Options{Addr: "127.0.0.1:1", DialTimeout: 200 * time.Millisecond, MaxRetries: -1})
	return redisgate.New(rdb)
}

// testRelease frees a reservation the way the release path will (conditional on
// booking_id + ownership_version, history row, Redis cleanup). Test-only.
func (f *fx) testRelease(ctx context.Context, h held, res reserve.Result) {
	f.t.Helper()
	keys := []string{"holdrec:{" + f.show + "}:" + h.id, "uhold:{" + f.show + "}:" + h.user}
	for _, s := range res.Seats {
		tag, err := f.pool.Exec(ctx, `DELETE FROM seat_booking WHERE show_id=$1 AND seat_id=$2 AND booking_id=$3 AND ownership_version=$4`,
			f.show, s.SeatID, res.BookingID, s.OwnershipVersion)
		if err != nil || tag.RowsAffected() != 1 {
			f.t.Errorf("test release of %s/%s: rows=%d err=%v", res.BookingID, s.SeatID, tag.RowsAffected(), err)
			continue
		}
		if _, err := f.pool.Exec(ctx, `INSERT INTO seat_hold_history (show_id, seat_id, booking_id, ownership_version, transition, reason)
			VALUES ($1,$2,$3,$4,'RELEASED','test')`, f.show, s.SeatID, res.BookingID, s.OwnershipVersion); err != nil {
			f.t.Error(err)
		}
		keys = append(keys, f.seatKey(s.SeatID))
	}
	f.rdb.Del(ctx, keys...)
}
