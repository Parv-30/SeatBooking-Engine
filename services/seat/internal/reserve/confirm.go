package reserve

import (
	"context"
	"fmt"
	"net/http"
	"regexp"
	"sort"

	"github.com/jackc/pgx/v5"

	"seatflow/libs/platform/envx"
	"seatflow/libs/platform/logx"
	"seatflow/services/seat/internal/feed"
)

var seatRe = regexp.MustCompile(`^[A-Za-z0-9_.:-]{1,32}$`)

const maxSeatsPerBooking = 6

var (
	errLost = errf(http.StatusConflict, "RESERVATION_LOST", "the reservation is gone or owned by another version")
)

// ConfirmResult is the outcome of a successful Confirm.
type ConfirmResult struct {
	BookingID string
	ShowID    string
	Seats     []Seat
	// AlreadyConfirmed is true when every seat was already CONFIRMED (a replay):
	// nothing was written.
	AlreadyConfirmed bool
}

// cleanSeats validates a caller-supplied (seat, ownership_version) list and
// returns it sorted by seat id.
func cleanSeats(seats []Seat) ([]Seat, *Error) {
	bad := func(m string) *Error { return errf(http.StatusBadRequest, "VALIDATION_ERROR", m) }
	if len(seats) < 1 || len(seats) > maxSeatsPerBooking {
		return nil, bad(fmt.Sprintf("ownershipVersions must name 1..%d seats", maxSeatsPerBooking))
	}
	out := append([]Seat(nil), seats...)
	sort.Slice(out, func(i, j int) bool { return out[i].SeatID < out[j].SeatID })
	for i, s := range out {
		switch {
		case !seatRe.MatchString(s.SeatID):
			return nil, bad("invalid seatId")
		case s.OwnershipVersion < 1:
			return nil, bad("ownershipVersion must be >= 1")
		case i > 0 && out[i-1].SeatID == s.SeatID:
			return nil, bad("duplicate seatId")
		}
	}
	return out, nil
}

// bookingRow is one seat_booking row of a booking, read under FOR UPDATE.
type bookingRow struct {
	showID, seatID string
	version        int64
	status         string
}

// lockBookingRows locks every seat_booking row of the booking in (show, seat)
// order (a fixed order, so concurrent confirm/release of one booking cannot
// deadlock; the sweeper only ever SKIPs locked rows).
func lockBookingRows(ctx context.Context, tx pgx.Tx, bookingID string) ([]bookingRow, error) {
	rows, err := tx.Query(ctx,
		`SELECT show_id, seat_id, ownership_version, status FROM seat_booking
		  WHERE booking_id = $1 ORDER BY show_id, seat_id FOR UPDATE`, bookingID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []bookingRow
	for rows.Next() {
		var r bookingRow
		if err := rows.Scan(&r.showID, &r.seatID, &r.version, &r.status); err != nil {
			return nil, err
		}
		out = append(out, r)
	}
	return out, rows.Err()
}

// Confirm moves the booking's PENDING_PAYMENT rows to CONFIRMED (invariant 4:
// Booking calls it after PaymentSettled). seats are the (seatId,
// ownershipVersion) pairs Booking got from ReserveSeats.
//
// Semantics:
//   - All or nothing: success needs rowsAffected + alreadyConfirmed ==
//     len(seats); any seat missing or owned at another version rolls the whole
//     call back and returns 409 RESERVATION_LOST (Booking then refunds 100%).
//   - Idempotent: when every seat is already CONFIRMED at that version nothing is
//     written (no second history row, no second SeatsConfirmed event).
//   - The request must name every row the booking holds (whole-booking only).
//   - reserved_until becomes 'infinity': a confirmed seat never expires.
//   - A row past reserved_until that the sweeper has not deleted yet still
//     confirms: Postgres owns the seat until a row is deleted, and the customer
//     has paid. Whoever locks the row first wins (the sweeper skips locked rows,
//     and a confirm blocked behind a sweeper delete finds no row: LOST).
//
// Locking: the booking's seat rows FOR UPDATE, then the outbox aggregate_seq
// row (last). Confirm deliberately does NOT take the redis_generation or
// show_state locks that ReserveSeats takes: it does not depend on the Redis
// generation (the Postgres rows are the authority and exist before payment),
// and it must stay possible while a generation bump or a show change is
// running; the fenced decision was already made when the rows were inserted.
//
// After the commit the Redis owner marker of every seat is made non-expiring
// (otherwise Redis would show the seat free after the old reserved_until). That
// step never fails the confirm; a durable redis_repair row, written in the same
// transaction, lets the sweeper redo it.
func (s *Service) Confirm(ctx context.Context, bookingID string, seats []Seat) (ConfirmResult, error) {
	if !eventIDRe.MatchString(bookingID) {
		return ConfirmResult{}, errf(http.StatusBadRequest, "VALIDATION_ERROR", "invalid bookingId")
	}
	want, verr := cleanSeats(seats)
	if verr != nil {
		return ConfirmResult{}, verr
	}
	res, err := s.confirmTx(ctx, bookingID, want)
	if err != nil {
		return ConfirmResult{}, err
	}
	// Best effort, after Postgres decided. Runs for replays too (heals Redis).
	s.afterConfirm(ctx, bookingID, res.ShowID)
	ids := make([]string, len(res.Seats))
	for i, st := range res.Seats {
		ids[i] = st.SeatID
	}
	s.d.Feed.Publish(res.ShowID, feed.Changes(feed.StateConfirmed, ids...)...)
	return res, nil
}

func (s *Service) confirmTx(ctx context.Context, bookingID string, want []Seat) (ConfirmResult, error) {
	tctx, cancel := context.WithTimeout(ctx, s.cfg.TxTimeout)
	defer cancel()
	tx, err := s.d.Pool.Begin(tctx)
	if err != nil {
		return ConfirmResult{}, dbErr(ctx, "begin confirm", err)
	}
	defer func() { _ = tx.Rollback(context.WithoutCancel(ctx)) }()

	rows, err := lockBookingRows(tctx, tx, bookingID)
	if err != nil {
		return ConfirmResult{}, dbErr(ctx, "lock booking rows", err)
	}
	if len(rows) == 0 {
		return ConfirmResult{}, errLost
	}
	if len(rows) > len(want) {
		return ConfirmResult{}, errf(http.StatusBadRequest, "VALIDATION_ERROR", "ownershipVersions must name every seat of the booking")
	}
	byseat := make(map[string]bookingRow, len(rows))
	for _, r := range rows {
		byseat[r.seatID] = r
	}
	showID := rows[0].showID
	var toConfirm []Seat
	alreadyConfirmed := 0
	for _, w := range want {
		r, ok := byseat[w.SeatID]
		if !ok || r.version != w.OwnershipVersion || r.showID != showID {
			return ConfirmResult{}, errLost
		}
		switch r.status {
		case "CONFIRMED":
			alreadyConfirmed++
		case "PENDING_PAYMENT":
			toConfirm = append(toConfirm, w)
		default:
			return ConfirmResult{}, errLost
		}
	}
	out := ConfirmResult{BookingID: bookingID, ShowID: showID, Seats: want}
	if len(toConfirm) == 0 {
		out.AlreadyConfirmed = true
		return out, nil // replay: nothing to write
	}

	ids := make([]string, len(toConfirm))
	vers := make([]int64, len(toConfirm))
	for i, c := range toConfirm {
		ids[i], vers[i] = c.SeatID, c.OwnershipVersion
	}
	tag, err := tx.Exec(tctx,
		`UPDATE seat_booking sb SET status = 'CONFIRMED', reserved_until = 'infinity'
		   FROM unnest($2::text[], $3::bigint[]) AS u(seat, ver)
		  WHERE sb.booking_id = $1 AND sb.seat_id = u.seat AND sb.ownership_version = u.ver AND sb.status = 'PENDING_PAYMENT'`,
		bookingID, ids, vers)
	if err != nil {
		return ConfirmResult{}, dbErr(ctx, "confirm update", err)
	}
	// rowsAffected + alreadyConfirmed must equal the seat count.
	if int(tag.RowsAffected())+alreadyConfirmed != len(want) {
		return ConfirmResult{}, errLost
	}
	if _, err := tx.Exec(tctx,
		`INSERT INTO seat_hold_history (show_id, seat_id, booking_id, ownership_version, transition)
		 SELECT $1, u.seat, $2, u.ver, 'CONFIRMED' FROM unnest($3::text[], $4::bigint[]) AS u(seat, ver)`,
		showID, bookingID, ids, vers); err != nil {
		return ConfirmResult{}, dbErr(ctx, "write confirm history", err)
	}
	if _, err := tx.Exec(tctx,
		`INSERT INTO redis_repair (booking_id, show_id) VALUES ($1, $2) ON CONFLICT (booking_id) DO NOTHING`,
		bookingID, showID); err != nil {
		return ConfirmResult{}, dbErr(ctx, "write redis repair marker", err)
	}
	env, err := envx.New(Producer, "SeatsConfirmed", showID, 0, envx.Actor{ID: "seat-service", Role: "system"}, ctx,
		map[string]any{"bookingId": bookingID, "showId": showID, "seats": want})
	if err != nil {
		return ConfirmResult{}, errf(http.StatusInternalServerError, "INTERNAL", "could not build SeatsConfirmed: "+err.Error())
	}
	if err := s.d.Outbox.Add(tctx, tx, env, Topic, showID); err != nil { // last: takes the aggregate_seq lock
		return ConfirmResult{}, dbErr(ctx, "write outbox", err)
	}
	if err := tx.Commit(tctx); err != nil {
		logx.FromContext(ctx).Error("confirm commit failed, outcome unknown", "bookingId", bookingID, "error", err.Error())
		return ConfirmResult{}, &Error{Status: http.StatusServiceUnavailable, Code: "DB_UNAVAILABLE",
			Message: "confirm outcome unknown, retry (it is idempotent)", Err: err}
	}
	return out, nil
}

// afterConfirm runs the post-commit Redis step and clears the repair row on
// success. Failures are logged; the repair row (still present) is the retry.
func (s *Service) afterConfirm(ctx context.Context, bookingID, showID string) {
	c, cancel := context.WithTimeout(context.WithoutCancel(ctx), s.cfg.OpTimeout+s.cfg.TxTimeout)
	defer cancel()
	if err := s.syncConfirmedRedis(c, bookingID); err != nil {
		logx.FromContext(ctx).Warn("redis step after confirm failed; the sweeper will repair it", "bookingId", bookingID, "showId", showID, "error", err.Error())
		return
	}
	if _, err := s.d.Pool.Exec(c, `DELETE FROM redis_repair WHERE booking_id = $1`, bookingID); err != nil {
		logx.FromContext(ctx).Warn("could not clear redis_repair row", "bookingId", bookingID, "error", err.Error())
	}
}
