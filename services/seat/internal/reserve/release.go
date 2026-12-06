package reserve

import (
	"context"
	"net/http"
	"regexp"
	"sort"

	"seatflow/libs/platform/envx"
	"seatflow/libs/platform/logx"
	"seatflow/services/seat/internal/feed"
)

// ReasonCancelled is the only reason that may release a CONFIRMED seat (the
// booking cancel flow). Every other reason releases PENDING_PAYMENT rows only.
const ReasonCancelled = "CANCELLED"

var reasonRe = regexp.MustCompile(`^[A-Z][A-Z_]{2,31}$`)

var (
	errConfirmedSeat = errf(http.StatusConflict, "SEAT_CONFIRMED", "a confirmed seat can only be released with reason "+ReasonCancelled)
)

// ReleaseResult is the outcome of a successful Release.
type ReleaseResult struct {
	BookingID string
	ShowID    string
	// Released are the seats deleted by this call; AlreadyReleased are seats
	// that an earlier release or expiry of exactly this ownership already removed.
	Released        []Seat
	AlreadyReleased []Seat
}

// Release deletes the booking's seat rows, conditional on (show_id, seat_id,
// booking_id, ownership_version) (invariant 1: never an unconditional delete),
// with a RELEASED history row and a SeatsReleased outbox event in the SAME
// transaction; only then it cleans Redis, best effort.
//
// Per requested (seat, version):
//   - a row of this booking at that version exists: it is deleted (a CONFIRMED
//     row only with reason CANCELLED, else 409 SEAT_CONFIRMED for the whole call);
//   - no such row, but the history shows that exact ownership was released or
//     expired: already done, a no-op success (repeating a release is safe, also
//     after another booking took the seat: the newer owner is never touched);
//   - anything else (wrong or never-issued version): 409 STALE_OWNERSHIP with
//     the seat ids, and nothing is changed.
//
// The request must name every row the booking still holds (whole-booking only;
// partial-seat cancellation is a non-goal), which also keeps the Redis hold
// cleanup safe.
func (s *Service) Release(ctx context.Context, bookingID string, seats []Seat, reason string) (ReleaseResult, error) {
	if !eventIDRe.MatchString(bookingID) {
		return ReleaseResult{}, errf(http.StatusBadRequest, "VALIDATION_ERROR", "invalid bookingId")
	}
	if !reasonRe.MatchString(reason) {
		return ReleaseResult{}, errf(http.StatusBadRequest, "VALIDATION_ERROR", "reason must be an UPPER_SNAKE_CASE code")
	}
	want, verr := cleanSeats(seats)
	if verr != nil {
		return ReleaseResult{}, verr
	}
	res, job, err := s.releaseTx(ctx, bookingID, want, reason)
	if err != nil {
		return ReleaseResult{}, err
	}
	if len(res.Released) > 0 {
		ids := make([]string, len(res.Released))
		for i, st := range res.Released {
			ids[i] = st.SeatID
		}
		s.d.Feed.Publish(res.ShowID, feed.Changes(feed.StateAvailable, ids...)...)
		s.cleanupAfterCommit(ctx, job)
	} else {
		s.healReplay(ctx, bookingID, res.AlreadyReleased)
	}
	return res, nil
}

func (s *Service) releaseTx(ctx context.Context, bookingID string, want []Seat, reason string) (ReleaseResult, cleanupJob, error) {
	tctx, cancel := context.WithTimeout(ctx, s.cfg.TxTimeout)
	defer cancel()
	tx, err := s.d.Pool.Begin(tctx)
	if err != nil {
		return ReleaseResult{}, cleanupJob{}, dbErr(ctx, "begin release", err)
	}
	defer func() { _ = tx.Rollback(context.WithoutCancel(ctx)) }()

	rows, err := lockBookingRows(tctx, tx, bookingID)
	if err != nil {
		return ReleaseResult{}, cleanupJob{}, dbErr(ctx, "lock booking rows", err)
	}
	wantSeat := make(map[string]bool, len(want))
	for _, w := range want {
		wantSeat[w.SeatID] = true
	}
	byseat := make(map[string]bookingRow, len(rows))
	for _, r := range rows {
		if !wantSeat[r.seatID] {
			return ReleaseResult{}, cleanupJob{}, errf(http.StatusBadRequest, "VALIDATION_ERROR", "ownershipVersions must name every seat of the booking")
		}
		byseat[r.seatID] = r
	}

	var del, already, unmatched []Seat
	confirmedRefused := false
	showID := ""
	for _, w := range want {
		if r, ok := byseat[w.SeatID]; ok && r.version == w.OwnershipVersion {
			if r.status == "CONFIRMED" && reason != ReasonCancelled {
				confirmedRefused = true
			}
			del = append(del, w)
			showID = r.showID
			continue
		}
		unmatched = append(unmatched, w) // no row at this version: replay or stale
	}
	if len(unmatched) > 0 {
		ids := make([]string, len(unmatched))
		vers := make([]int64, len(unmatched))
		for i, u := range unmatched {
			ids[i], vers[i] = u.SeatID, u.OwnershipVersion
		}
		hist, err := tx.Query(tctx,
			`SELECT DISTINCT h.seat_id FROM seat_hold_history h, unnest($2::text[], $3::bigint[]) AS u(seat, ver)
			  WHERE h.booking_id = $1 AND h.seat_id = u.seat AND h.ownership_version = u.ver
			    AND h.transition IN ('RELEASED', 'EXPIRED')`, bookingID, ids, vers)
		if err != nil {
			return ReleaseResult{}, cleanupJob{}, dbErr(ctx, "read release history", err)
		}
		done := map[string]bool{}
		for hist.Next() {
			var seat string
			if err := hist.Scan(&seat); err != nil {
				hist.Close()
				return ReleaseResult{}, cleanupJob{}, dbErr(ctx, "scan release history", err)
			}
			done[seat] = true
		}
		hist.Close()
		if err := hist.Err(); err != nil {
			return ReleaseResult{}, cleanupJob{}, dbErr(ctx, "read release history", err)
		}
		var stale []string
		for _, u := range unmatched {
			if done[u.SeatID] {
				already = append(already, u)
			} else {
				stale = append(stale, u.SeatID)
			}
		}
		if len(stale) > 0 {
			sort.Strings(stale)
			return ReleaseResult{}, cleanupJob{}, &Error{Status: http.StatusConflict, Code: "STALE_OWNERSHIP",
				Message: "ownership version does not match for: seats are owned at another version or never were", SeatIDs: stale}
		}
	}
	if confirmedRefused {
		return ReleaseResult{}, cleanupJob{}, errConfirmedSeat
	}
	out := ReleaseResult{BookingID: bookingID, ShowID: showID, Released: del, AlreadyReleased: already}
	if len(del) == 0 {
		return out, cleanupJob{}, nil // pure replay: nothing to write
	}

	ids := make([]string, len(del))
	vers := make([]int64, len(del))
	for i, d := range del {
		ids[i], vers[i] = d.SeatID, d.OwnershipVersion
	}
	tag, err := tx.Exec(tctx,
		`DELETE FROM seat_booking sb USING unnest($3::text[], $4::bigint[]) AS u(seat, ver)
		  WHERE sb.show_id = $1 AND sb.seat_id = u.seat AND sb.booking_id = $2 AND sb.ownership_version = u.ver
		    AND ($5::boolean OR sb.status = 'PENDING_PAYMENT')`,
		showID, bookingID, ids, vers, reason == ReasonCancelled)
	if err != nil {
		return ReleaseResult{}, cleanupJob{}, dbErr(ctx, "release delete", err)
	}
	if int(tag.RowsAffected()) != len(del) {
		// The rows are locked, so this cannot happen; refuse rather than half-release.
		return ReleaseResult{}, cleanupJob{}, &Error{Status: http.StatusConflict, Code: "STALE_OWNERSHIP", Message: "ownership changed during release"}
	}
	if _, err := tx.Exec(tctx,
		`INSERT INTO seat_hold_history (show_id, seat_id, booking_id, ownership_version, transition, reason)
		 SELECT $1, u.seat, $2, u.ver, 'RELEASED', $5 FROM unnest($3::text[], $4::bigint[]) AS u(seat, ver)`,
		showID, bookingID, ids, vers, reason); err != nil {
		return ReleaseResult{}, cleanupJob{}, dbErr(ctx, "write release history", err)
	}
	env, err := envx.New(Producer, "SeatsReleased", showID, 0, envx.Actor{ID: "seat-service", Role: "system"}, ctx,
		map[string]any{"bookingId": bookingID, "showId": showID, "seats": del, "reason": reason})
	if err != nil {
		return ReleaseResult{}, cleanupJob{}, errf(http.StatusInternalServerError, "INTERNAL", "could not build SeatsReleased: "+err.Error())
	}
	job, err := s.queueCleanup(tctx, tx, showID, bookingID, del)
	if err != nil {
		return ReleaseResult{}, cleanupJob{}, dbErr(ctx, "queue redis cleanup", err)
	}
	if err := s.d.Outbox.Add(tctx, tx, env, Topic, showID); err != nil { // last
		return ReleaseResult{}, cleanupJob{}, dbErr(ctx, "write outbox", err)
	}
	if err := tx.Commit(tctx); err != nil {
		logx.FromContext(ctx).Error("release commit failed, outcome unknown", "bookingId", bookingID, "error", err.Error())
		return ReleaseResult{}, cleanupJob{}, &Error{Status: http.StatusServiceUnavailable, Code: "DB_UNAVAILABLE",
			Message: "release outcome unknown, retry (it is idempotent)", Err: err}
	}
	return out, job, nil
}

// healReplay re-runs the Redis cleanup for a pure replay (every seat already
// released): a previous attempt may have failed after its commit. It is
// compare-by-marker / by hold id, so a newer owner of the seat is never
// touched; on success any pending redis_cleanup rows of the booking go too.
func (s *Service) healReplay(ctx context.Context, bookingID string, seats []Seat) {
	if len(seats) == 0 {
		return
	}
	c, cancel := context.WithTimeout(context.WithoutCancel(ctx), 2*s.cfg.OpTimeout+s.cfg.TxTimeout)
	defer cancel()
	job := cleanupJob{bookingID: bookingID}
	for _, st := range seats {
		job.seatIDs = append(job.seatIDs, st.SeatID)
	}
	if err := s.d.Pool.QueryRow(c, `SELECT show_id FROM seat_hold_history WHERE booking_id = $1 LIMIT 1`, bookingID).Scan(&job.showID); err != nil {
		return
	}
	if h, ok, err := s.reservationHold(c, bookingID); err == nil && ok {
		job.holdID, job.userID = h.holdID, h.userID
	}
	if err := s.runCleanup(c, job); err != nil {
		logx.FromContext(ctx).Warn("redis heal on release replay failed", "bookingId", bookingID, "error", err.Error())
		return
	}
	_, _ = s.d.Pool.Exec(c, `DELETE FROM redis_cleanup WHERE booking_id = $1`, bookingID)
}
