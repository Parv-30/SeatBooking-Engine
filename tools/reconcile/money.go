package main

import (
	"context"
	"fmt"
	"io"
	"slices"
	"sort"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

// Money and booking reconciliation, K1 to K10 of RFC 0002 section 13. SeatFlow's
// schemas are read with a SELECT-only role in one snapshot and the provider only
// through its report API. Seat rows and ledger postings win any disagreement;
// nothing is ever repaired. Run it after traffic has drained.

const (
	// hardCap is the default of Seat's RESERVE_HARD_CAP, the latest a payment-unknown reservation lives past
	// reserved_until. The setting of the same name overrides it, as it does in Seat.
	hardCap = 15 * time.Minute
	// paymentStuck is how long past pay_by an unfinished payment may still be resolving.
	paymentStuck = time.Hour
	// sagaGrace is how long past its deadline an active saga step may still be running (RFC 0002 6.7).
	sagaGrace = 5 * time.Minute
	// refundSlow is Payment's own alert age of an unsettled refund (RFC 0002 5.3).
	refundSlow = time.Hour
	// compensationGrace is how long a compensating booking that took no money may wait for Payment's answer.
	compensationGrace = 15 * time.Minute
	// reportLag exceeds the 5 s during which the provider withholds a new posting from its report.
	reportLag = 6 * time.Second
)

// Finding is one violated invariant. Key and Detail hold ids, states, codes and
// amounts only: never contact data, card tokens or keys.
type Finding struct{ Check, Key, Detail string }

// checkNames are the invariants in report order.
var checkNames = []struct{ id, name string }{
	{"K1", "confirmed_booking_is_paid"},
	{"K2", "confirmed_seat_has_booking"},
	{"K3", "charge_is_accounted_for"},
	{"K4", "refunds_within_payment"},
	{"K5", "one_charge_one_refund"},
	{"K6", "owed_refunds_exist"},
	{"K7", "live_tickets_confirmed_only"},
	{"K8", "nothing_past_its_deadline"},
	{"K9", "ledger_integrity"},
	{"K10", "quarantine_and_escalations"},
}

// Booking is a booking.booking row with its booking_seat ids.
type Booking struct {
	ID, Status, ShowID, Currency string
	AmountPaise                  int64
	Seats                        []string
	ReservedUntil                *time.Time
	ReserveDeadline              *time.Time
	PaymentSettled               bool   // payment_settled_at is set
	RefundDuePaise               *int64 // cancellation.refundPaise
	UpdatedAt                    time.Time
}

// SeatRow is a seat.seat_booking row. ReservedUntil is nil when infinite (CONFIRMED).
type SeatRow struct {
	ShowID, SeatID, BookingID, Status string
	ReservedUntil                     *time.Time
}

// Payment is a payment.payment row.
type Payment struct {
	ID, BookingID, Status string
	AmountPaise           int64
	PostedPaise           *int64 // only for a mismatched posting
	RefundedPaise         int64
	ReservedPaise         int64
	Escalated             bool // escalated_at is set
	EscalationReason      string
	PayBy                 *time.Time
}

// Refund is a payment.refund row.
type Refund struct {
	ID, PaymentID, BookingID, Status, EscalationReason string
	AmountPaise                                        int64
	CreatedAt                                          time.Time
}

// Ticket is a booking.ticket row.
type Ticket struct{ BookingID, Status string }

// Saga is a booking.saga_state row.
type Saga struct {
	BookingID, Saga, Step, Status string
	DeadlineAt                    *time.Time
}

// Quarantined is an unhandled payment.webhook_quarantine row (its body is never read).
type Quarantined struct {
	ID      int64
	Reason  string
	Handled bool
}

// Snapshot is everything the checks look at.
type Snapshot struct {
	Now        time.Time // the database's clock
	Bookings   []Booking
	Seats      []SeatRow
	Payments   []Payment
	Refunds    []Refund
	Tickets    []Ticket
	Sagas      []Saga
	Quarantine []Quarantined
	Ledger     []LedgerTxn
	Integrity  Integrity
	HardCap    time.Duration // Seat's RESERVE_HARD_CAP; 0 means the default
}

type index struct {
	bookings               map[string]Booking
	seats                  map[seatRef]SeatRow
	payments               map[string]Payment // by booking id
	refunds                map[string][]Refund
	charges, ledgerRefunds map[string][]LedgerTxn // by booking id
	sagas                  map[string]Saga
}

// ledgerBooking is the booking id a posting's reference names.
func ledgerBooking(t LedgerTxn) string {
	if t.Type == TxnRefund {
		return strings.TrimPrefix(t.Reference, "refund:")
	}
	return t.Reference
}

func indexOf(s Snapshot) index {
	ix := index{bookings: map[string]Booking{}, seats: map[seatRef]SeatRow{}, payments: map[string]Payment{},
		refunds: map[string][]Refund{}, charges: map[string][]LedgerTxn{}, ledgerRefunds: map[string][]LedgerTxn{},
		sagas: map[string]Saga{}}
	for _, b := range s.Bookings {
		ix.bookings[b.ID] = b
	}
	for _, r := range s.Seats {
		ix.seats[seatRef{r.ShowID, r.SeatID}] = r
	}
	for _, p := range s.Payments {
		ix.payments[p.BookingID] = p
	}
	for _, r := range s.Refunds {
		ix.refunds[r.BookingID] = append(ix.refunds[r.BookingID], r)
	}
	for _, t := range s.Ledger {
		if t.Type == TxnRefund {
			ix.ledgerRefunds[ledgerBooking(t)] = append(ix.ledgerRefunds[ledgerBooking(t)], t)
		} else {
			ix.charges[ledgerBooking(t)] = append(ix.charges[ledgerBooking(t)], t)
		}
	}
	for _, g := range s.Sagas {
		ix.sagas[g.BookingID] = g
	}
	return ix
}

func total(ts []LedgerTxn) (n int64) {
	for _, t := range ts {
		n += t.AmountMinor
	}
	return n
}

func (s Snapshot) hardCap() time.Duration {
	if s.HardCap > 0 {
		return s.HardCap
	}
	return hardCap
}

// comparable drops the postings made after the database snapshot: SeatFlow's side of them was not read, so
// they would show as discrepancies of traffic in flight. A run that dropped any is never reported clean.
func comparable(s Snapshot) (Snapshot, int) {
	all := s.Ledger
	s.Ledger = nil
	for _, t := range all {
		if !t.CreatedAt.After(s.Now) {
			s.Ledger = append(s.Ledger, t)
		}
	}
	return s, len(all) - len(s.Ledger)
}

// checkMoney evaluates K1 to K10. The result is sorted by check, then key.
func checkMoney(s Snapshot) []Finding {
	s, _ = comparable(s)
	ix := indexOf(s)
	var out []Finding
	add := func(check, key, format string, a ...any) {
		out = append(out, Finding{check, key, fmt.Sprintf(format, a...)})
	}
	k1(s, ix, add)
	k2(s, ix, add)
	k3(s, ix, add)
	k4(s, ix, add)
	k5(s, ix, add)
	k6(s, ix, add)
	k7(s, ix, add)
	k8(s, ix, add)
	k9(s, add)
	k10(s, add)
	order := map[string]int{}
	for i, c := range checkNames {
		order[c.id] = i
	}
	sort.SliceStable(out, func(i, j int) bool {
		a, b := out[i], out[j]
		if a.Check != b.Check {
			return order[a.Check] < order[b.Check]
		}
		if a.Key != b.Key {
			return a.Key < b.Key
		}
		return a.Detail < b.Detail
	})
	return out
}

type adder func(check, key, format string, a ...any)

// K1: a CONFIRMED booking has confirmed seat rows, a SETTLED payment and a ledger CHARGE of its amount, and
// neither it nor a CONFIRMING_SEATS one has any money given back: the seat stays sold.
func k1(s Snapshot, ix index, add adder) {
	for _, b := range s.Bookings {
		if b.Status != "CONFIRMED" && b.Status != "CONFIRMING_SEATS" {
			continue
		}
		p, paid := ix.payments[b.ID]
		var back []string
		if len(ix.refunds[b.ID]) > 0 {
			back = append(back, "a refund row")
		}
		if len(ix.ledgerRefunds[b.ID]) > 0 {
			back = append(back, "a ledger REFUND")
		}
		if paid && (p.RefundedPaise > 0 || p.ReservedPaise > 0) {
			back = append(back, "refund money counted on the payment")
		}
		if len(back) > 0 {
			add("K1", b.ID, "%s but has %s", b.Status, strings.Join(back, ", "))
		}
		if b.Status != "CONFIRMED" {
			continue
		}
		var wrong []string
		if len(b.Seats) == 0 {
			wrong = append(wrong, "it has no seats")
		}
		for _, seat := range b.Seats {
			r, ok := ix.seats[seatRef{b.ShowID, seat}]
			switch {
			case !ok:
				wrong = append(wrong, "seat "+safe(seat)+" has no seat row")
			case r.BookingID != b.ID:
				wrong = append(wrong, "seat "+safe(seat)+" belongs to booking "+safe(r.BookingID))
			case r.Status != "CONFIRMED":
				wrong = append(wrong, "seat "+safe(seat)+" is "+safe(r.Status))
			}
		}
		if !paid {
			wrong = append(wrong, "no payment")
		} else if p.Status != "SETTLED" {
			wrong = append(wrong, "payment is "+safe(p.Status))
		}
		if !slices.ContainsFunc(ix.charges[b.ID], func(t LedgerTxn) bool {
			return t.AmountMinor == b.AmountPaise && t.Currency == b.Currency
		}) {
			wrong = append(wrong, fmt.Sprintf("no ledger CHARGE of %d %s", b.AmountPaise, safe(b.Currency)))
		}
		if len(wrong) > 0 {
			add("K1", b.ID, "CONFIRMED but %s", strings.Join(wrong, "; "))
		}
	}
}

// K2: a confirmed seat has a booking that accounts for it.
func k2(s Snapshot, ix index, add adder) {
	for _, r := range s.Seats {
		if r.Status != "CONFIRMED" {
			continue
		}
		key := safe(r.ShowID) + "/" + safe(r.SeatID)
		b, ok := ix.bookings[r.BookingID]
		if !ok || b.ShowID != r.ShowID || !slices.Contains(b.Seats, r.SeatID) {
			add("K2", key, "seat is CONFIRMED for %s, which is not a booking of this seat", safe(r.BookingID))
			continue
		}
		switch b.Status {
		case "CONFIRMED":
		case "CONFIRMING_SEATS":
			if b.ReservedUntil == nil || !s.Now.Before(b.ReservedUntil.Add(s.hardCap())) {
				add("K2", key, "seat is CONFIRMED but booking %s is still CONFIRMING_SEATS past its deadline", b.ID)
			}
		case "CANCELLATION_PENDING", "COMPENSATING":
			if g, ok := ix.sagas[b.ID]; !ok || g.Step != "RELEASE_SEATS" || g.Status != "ACTIVE" {
				add("K2", key, "seat is CONFIRMED, booking %s is %s and no release is active", b.ID, safe(b.Status))
			}
		default:
			add("K2", key, "seat is CONFIRMED but booking %s is %s", b.ID, safe(b.Status))
		}
	}
}

// K3: every ledger CHARGE belongs to a booking that keeps the money for a reason, or has refunds that cover it.
// Any other state, COMPENSATING and REFUND_PENDING included, needs refund rows for the whole charge; a row in any
// state counts (an unfinished or escalated refund is tracked, and K8 and K10 report those that stop).
func k3(s Snapshot, ix index, add adder) {
	for _, t := range s.Ledger {
		if t.Type != TxnCharge {
			continue
		}
		id := ledgerBooking(t)
		b, ok := ix.bookings[id]
		switch {
		case !ok:
		case b.Status == "CONFIRMED", b.Status == "CONFIRMING_SEATS": // K1 refuses any refund here
			continue
		case b.Status == "CANCELLATION_PENDING", b.Status == "CANCELLED": // K6 checks what the cancel owes
			continue
		}
		var covered int64
		for _, r := range ix.refunds[id] {
			covered += r.AmountPaise
		}
		if covered >= total(ix.charges[id]) {
			continue
		}
		state := "has no booking"
		if ok {
			state = "is of a " + safe(b.Status) + " booking"
		}
		add("K3", safe(id), "ledger CHARGE %s of %d %s and refunds cover only %d", safe(t.ID), t.AmountMinor, state, covered)
	}
}

// K4: what Payment says was posted is what the ledger charged, in every booking state; refunds never exceed
// it, in Payment and in the ledger, and the settled totals agree.
func k4(s Snapshot, ix index, add adder) {
	for _, p := range s.Payments {
		posted := p.AmountPaise
		if p.PostedPaise != nil {
			posted = *p.PostedPaise
		}
		var tracked, settled int64
		for _, r := range ix.refunds[p.BookingID] {
			// an escalated row records an obligation (a rejected one may name more than fits); K10 lists it
			if r.Status != "FAILED_ESCALATED" {
				tracked += r.AmountPaise
			}
			if r.Status == "SETTLED" {
				settled += r.AmountPaise
			}
		}
		inLedger, charged := total(ix.ledgerRefunds[p.BookingID]), total(ix.charges[p.BookingID])
		var wrong []string
		switch {
		case (p.Status == "SETTLED" || p.PostedPaise != nil) && charged != posted:
			wrong = append(wrong, fmt.Sprintf("Payment has %d posted but the ledger charged %d", posted, charged))
		case p.Status != "SETTLED" && p.PostedPaise == nil && charged > 0:
			wrong = append(wrong, fmt.Sprintf("the ledger charged %d but the payment is %s", charged, safe(p.Status)))
		}
		if p.RefundedPaise+p.ReservedPaise > posted || tracked > posted {
			wrong = append(wrong, fmt.Sprintf("Payment refunds (refunded %d, reserved %d, rows %d) exceed the posted %d",
				p.RefundedPaise, p.ReservedPaise, tracked, posted))
		}
		if inLedger > posted || inLedger > charged {
			wrong = append(wrong, fmt.Sprintf("ledger refunds %d exceed the posted %d (ledger charged %d)", inLedger, posted, charged))
		}
		if settled != inLedger || p.RefundedPaise != settled {
			wrong = append(wrong, fmt.Sprintf("settled totals differ: ledger %d, refund rows %d, payment refunded %d",
				inLedger, settled, p.RefundedPaise))
		}
		if len(wrong) > 0 {
			add("K4", p.BookingID, "%s", strings.Join(wrong, "; "))
		}
	}
	for _, kind := range []struct {
		name     string
		postings map[string][]LedgerTxn
	}{{TxnCharge, ix.charges}, {TxnRefund, ix.ledgerRefunds}} {
		for id, ts := range kind.postings {
			if _, ok := ix.payments[id]; !ok {
				add("K4", safe(id), "ledger %s of %d has no payment", kind.name, total(ts))
			}
		}
	}
}

// K5: at most one CHARGE and at most one refund per booking.
func k5(s Snapshot, ix index, add adder) {
	for id, ts := range ix.charges {
		if len(ts) > 1 {
			add("K5", safe(id), "%d ledger CHARGEs", len(ts))
		}
	}
	for id, ts := range ix.ledgerRefunds {
		if len(ts) > 1 {
			add("K5", safe(id), "%d ledger REFUNDs", len(ts))
		}
	}
	for id, rs := range ix.refunds {
		if len(rs) > 1 {
			add("K5", id, "%d refund rows", len(rs))
		}
	}
}

// taken is the money that is known to have moved for a booking.
func taken(b Booking, ix index) int64 {
	p, ok := ix.payments[b.ID]
	switch {
	case ok && p.PostedPaise != nil:
		return *p.PostedPaise
	case ok && (p.Status == "SETTLED" || b.PaymentSettled):
		return p.AmountPaise
	case b.PaymentSettled:
		return b.AmountPaise
	}
	return total(ix.charges[b.ID])
}

// K6: money owed back has its refund row. Escalated and rejected rows count as tracked (K10 lists them).
// A 0% or zero-rounded cancellation owes nothing and has no row.
func k6(s Snapshot, ix index, add adder) {
	for _, b := range s.Bookings {
		rows := ix.refunds[b.ID]
		var sum int64
		for _, r := range rows {
			sum += r.AmountPaise
		}
		switch b.Status {
		case "COMPENSATING", "REFUND_PENDING", "REFUNDED":
			money := taken(b, ix)
			switch {
			case money > 0 && sum != money:
				add("K6", b.ID, "%s with %d taken but refund rows total %d", b.Status, money, sum)
			case money == 0 && len(rows) == 0 &&
				(b.Status != "COMPENSATING" || s.Now.After(b.UpdatedAt.Add(compensationGrace))):
				// Booking re-issues its request for ever here and raises no alert of its own
				add("K6", b.ID, "%s with no refund and no answer from Payment", b.Status)
			}
		case "CANCELLATION_PENDING", "CANCELLED":
			switch {
			case b.RefundDuePaise == nil:
				add("K6", b.ID, "%s without a recorded refund amount", b.Status)
			case sum != *b.RefundDuePaise:
				add("K6", b.ID, "%s owes %d but refund rows total %d", b.Status, *b.RefundDuePaise, sum)
			}
		}
	}
}

// K7: UNUSED tickets exist only for CONFIRMED bookings.
func k7(s Snapshot, ix index, add adder) {
	live := map[string]int{}
	for _, t := range s.Tickets {
		if t.Status == "UNUSED" {
			live[t.BookingID]++
		}
	}
	for id, n := range live {
		if b := ix.bookings[id]; b.Status != "CONFIRMED" {
			add("K7", safe(id), "%d UNUSED ticket(s) but booking is %q", n, safe(b.Status))
		}
	}
}

// K8: no saga, confirmation, refund, seat reservation or provider object beyond its deadline.
func k8(s Snapshot, ix index, add adder) {
	late := map[string][]string{}
	for _, g := range s.Sagas {
		switch {
		case g.Status == "STUCK":
			late[g.BookingID] = append(late[g.BookingID], safe(g.Saga)+" step "+safe(g.Step)+" is STUCK")
		case g.Status == "ACTIVE" && g.DeadlineAt != nil && s.Now.After(g.DeadlineAt.Add(sagaGrace)):
			late[g.BookingID] = append(late[g.BookingID], safe(g.Saga)+" step "+safe(g.Step)+" is past its deadline")
		}
	}
	for _, b := range s.Bookings {
		switch b.Status {
		case "CONFIRMING_SEATS":
			if b.ReservedUntil == nil || s.Now.After(b.ReservedUntil.Add(s.hardCap())) {
				late[b.ID] = append(late[b.ID], "paid but still CONFIRMING_SEATS past the hard cap")
			}
		case "PENDING", "RESERVING_SEATS", "AWAITING_PAYMENT", "PAYMENT_UNKNOWN":
			// with or without a saga row to show it
			until := b.ReservedUntil
			if until == nil {
				until = b.ReserveDeadline
			}
			if until != nil && s.Now.After(until.Add(s.hardCap())) {
				late[b.ID] = append(late[b.ID], "still "+b.Status+" past the hard cap")
			}
		}
	}
	for _, p := range s.Payments {
		switch p.Status {
		case "INITIATED", "CAPTURE_PENDING", "UNKNOWN", "CAPTURED":
			// a mismatched payment stays CAPTURED for good; K10 lists it
			if p.EscalationReason != "MISMATCH" && p.PayBy != nil && s.Now.After(p.PayBy.Add(paymentStuck)) {
				late[p.BookingID] = append(late[p.BookingID], "payment is still "+p.Status+" long after pay_by")
			}
		}
	}
	for _, r := range s.Refunds {
		switch r.Status {
		case "REQUESTED", "PENDING", "UNKNOWN":
			if s.Now.After(r.CreatedAt.Add(refundSlow)) {
				late[r.BookingID] = append(late[r.BookingID], "refund is still "+r.Status+" after "+refundSlow.String())
			}
		}
	}
	for id, why := range late {
		add("K8", safe(id), "%s", strings.Join(why, "; "))
	}
	for _, r := range s.Seats {
		if r.Status == "PENDING_PAYMENT" && (r.ReservedUntil == nil || s.Now.After(r.ReservedUntil.Add(s.hardCap()))) {
			add("K8", safe(r.ShowID)+"/"+safe(r.SeatID), "PENDING_PAYMENT row of booking %s is past the hard cap", safe(r.BookingID))
		}
	}
	if n := s.Integrity.OverdueObjectCount; n == nil || *n != 0 {
		add("K8", "provider", "overdueObjectCount=%s", count(n))
	}
}

func count(n *int64) string {
	if n == nil {
		return "unknown"
	}
	return fmt.Sprint(*n)
}

// K9: the provider's integrity report shows zero imbalances.
func k9(s Snapshot, add adder) {
	if s.Integrity.Status != integrityCompleted {
		add("K9", "provider", "integrity run status is %q", safe(s.Integrity.Status))
		return
	}
	for _, c := range []struct {
		name string
		n    *int64
	}{
		{"entriesImbalanceCount", s.Integrity.EntriesImbalanceCount},
		{"accountBalanceMismatchCount", s.Integrity.AccountBalanceMismatchCount},
		{"currencyMismatchCount", s.Integrity.CurrencyMismatchCount},
	} {
		if c.n == nil || *c.n != 0 {
			add("K9", "provider", "%s=%s", c.name, count(c.n))
		}
	}
}

// K10: nothing is waiting for a person.
func k10(s Snapshot, add adder) {
	for _, q := range s.Quarantine {
		if !q.Handled {
			add("K10", fmt.Sprintf("quarantine/%d", q.ID), "unhandled webhook, reason %s", safe(q.Reason))
		}
	}
	if n := s.Integrity.DeadWebhookCount; n == nil || *n != 0 {
		add("K10", "provider", "deadWebhookCount=%s", count(n))
	}
	for _, r := range s.Refunds {
		if r.Status == "FAILED_ESCALATED" {
			add("K10", r.BookingID, "refund %s is FAILED_ESCALATED (%s), %d paise", r.ID, safe(r.EscalationReason), r.AmountPaise)
		}
	}
	for _, p := range s.Payments {
		if p.Escalated || p.EscalationReason != "" {
			add("K10", p.BookingID, "payment %s is escalated (%s), state %s", p.ID, safe(p.EscalationReason), safe(p.Status))
		}
	}
}

// safe keeps printed values to the characters of ids and codes, and short.
func safe(v string) string {
	v = strings.Map(func(r rune) rune {
		if r >= 'a' && r <= 'z' || r >= 'A' && r <= 'Z' || r >= '0' && r <= '9' || strings.ContainsRune("_.:-", r) {
			return r
		}
		return '_'
	}, v)
	if len(v) > 80 {
		v = v[:80]
	}
	return v
}

// LoadSnapshot reads SeatFlow's side in one REPEATABLE READ, READ ONLY
// transaction, so all tables are seen at the same instant. No contact data, card
// token or webhook body is selected.
func LoadSnapshot(ctx context.Context, pool *pgxpool.Pool) (Snapshot, error) {
	var s Snapshot
	tx, err := pool.BeginTx(ctx, pgx.TxOptions{IsoLevel: pgx.RepeatableRead, AccessMode: pgx.ReadOnly})
	if err != nil {
		return s, fmt.Errorf("begin read-only transaction: %w", err)
	}
	defer func() { _ = tx.Rollback(context.WithoutCancel(ctx)) }()
	if err := tx.QueryRow(ctx, `SELECT now()`).Scan(&s.Now); err != nil {
		return s, fmt.Errorf("read the database clock: %w", err)
	}

	if s.Bookings, err = query(ctx, tx, "booking.booking", `SELECT booking_id::text, status, show_id, currency, amount_paise,
		       reserved_until, payment_settled_at IS NOT NULL,
		       CASE WHEN jsonb_typeof(cancellation->'refundPaise') = 'number' THEN (cancellation->>'refundPaise')::bigint END,
		       updated_at, reserve_deadline
		  FROM booking.booking`, func(r pgx.Rows, b *Booking) error {
		return r.Scan(&b.ID, &b.Status, &b.ShowID, &b.Currency, &b.AmountPaise, &b.ReservedUntil, &b.PaymentSettled,
			&b.RefundDuePaise, &b.UpdatedAt, &b.ReserveDeadline)
	}); err != nil {
		return s, err
	}
	type bookingSeat struct{ booking, seat string }
	seats, err := query(ctx, tx, "booking.booking_seat", `SELECT booking_id::text, seat_id FROM booking.booking_seat`,
		func(r pgx.Rows, v *bookingSeat) error { return r.Scan(&v.booking, &v.seat) })
	if err != nil {
		return s, err
	}
	of := map[string][]string{}
	for _, v := range seats {
		of[v.booking] = append(of[v.booking], v.seat)
	}
	for i := range s.Bookings {
		s.Bookings[i].Seats = of[s.Bookings[i].ID]
	}

	if s.Seats, err = query(ctx, tx, "seat.seat_booking", `SELECT show_id, seat_id, booking_id, status,
		       NULLIF(reserved_until, 'infinity'::timestamptz) FROM seat.seat_booking`, func(r pgx.Rows, v *SeatRow) error {
		return r.Scan(&v.ShowID, &v.SeatID, &v.BookingID, &v.Status, &v.ReservedUntil)
	}); err != nil {
		return s, err
	}
	if s.Payments, err = query(ctx, tx, "payment.payment", `SELECT payment_id::text, booking_id::text, status, amount_paise,
		       posted_paise, refunded_paise, refund_reserved_paise, escalated_at IS NOT NULL, coalesce(escalation_reason, ''),
		       pay_by FROM payment.payment`, func(r pgx.Rows, p *Payment) error {
		return r.Scan(&p.ID, &p.BookingID, &p.Status, &p.AmountPaise, &p.PostedPaise, &p.RefundedPaise, &p.ReservedPaise,
			&p.Escalated, &p.EscalationReason, &p.PayBy)
	}); err != nil {
		return s, err
	}
	if s.Refunds, err = query(ctx, tx, "payment.refund", `SELECT refund_id::text, payment_id::text, booking_id::text, status,
		       coalesce(escalation_reason, ''), amount_paise, created_at FROM payment.refund`, func(r pgx.Rows, v *Refund) error {
		return r.Scan(&v.ID, &v.PaymentID, &v.BookingID, &v.Status, &v.EscalationReason, &v.AmountPaise, &v.CreatedAt)
	}); err != nil {
		return s, err
	}
	if s.Tickets, err = query(ctx, tx, "booking.ticket", `SELECT booking_id::text, status FROM booking.ticket`,
		func(r pgx.Rows, v *Ticket) error { return r.Scan(&v.BookingID, &v.Status) }); err != nil {
		return s, err
	}
	if s.Sagas, err = query(ctx, tx, "booking.saga_state", `SELECT booking_id::text, saga, step, status, deadline_at
		  FROM booking.saga_state`, func(r pgx.Rows, v *Saga) error {
		return r.Scan(&v.BookingID, &v.Saga, &v.Step, &v.Status, &v.DeadlineAt)
	}); err != nil {
		return s, err
	}
	if s.Quarantine, err = query(ctx, tx, "payment.webhook_quarantine", `SELECT id, reason FROM payment.webhook_quarantine
		 WHERE handled_at IS NULL`, func(r pgx.Rows, v *Quarantined) error { return r.Scan(&v.ID, &v.Reason) }); err != nil {
		return s, err
	}
	return s, nil
}

func query[T any](ctx context.Context, tx pgx.Tx, table, sql string, scan func(pgx.Rows, *T) error) ([]T, error) {
	rows, err := tx.Query(ctx, sql)
	if err != nil {
		return nil, fmt.Errorf("read %s: %w", table, err)
	}
	defer rows.Close()
	var out []T
	for rows.Next() {
		var v T
		if err := scan(rows, &v); err != nil {
			return nil, fmt.Errorf("read %s: %w", table, err)
		}
		out = append(out, v)
	}
	if err := rows.Err(); err != nil {
		return nil, fmt.Errorf("read %s: %w", table, err)
	}
	return out, nil
}

// collect takes the database snapshot, then reads the provider. The wait in
// between covers the report's lag, so every posting made before the snapshot is in it.
func collect(ctx context.Context, pool *pgxpool.Pool, provider *providerClient, lag time.Duration) (Snapshot, error) {
	s, err := LoadSnapshot(ctx, pool)
	if err != nil {
		return Snapshot{}, err
	}
	select {
	case <-ctx.Done():
		return Snapshot{}, ctx.Err()
	case <-time.After(lag):
	}
	if s.Ledger, err = provider.Transactions(ctx); err != nil {
		return Snapshot{}, err
	}
	if s.Integrity, err = provider.Integrity(ctx); err != nil {
		return Snapshot{}, err
	}
	return s, nil
}

// printMoney prints the report; newer is the number of postings left out as newer than the snapshot.
func printMoney(w io.Writer, s Snapshot, findings []Finding, newer int) {
	fmt.Fprintln(w, "reconcile: money and booking invariants (RFC 0002 section 13)")
	fmt.Fprintf(w, "  read: %d bookings, %d seat rows, %d payments, %d refunds, %d tickets, %d ledger postings\n",
		len(s.Bookings), len(s.Seats), len(s.Payments), len(s.Refunds), len(s.Tickets), len(s.Ledger))
	n := map[string]int{}
	for _, f := range findings {
		n[f.Check]++
	}
	for _, c := range checkNames {
		status := "ok  "
		if n[c.id] > 0 {
			status = "FAIL"
		}
		fmt.Fprintf(w, "  %s %-4s %-28s %d\n", status, c.id, c.name, n[c.id])
	}
	// the first findings of every check, so a flood in one cannot hide another
	shown := map[string]int{}
	for _, f := range findings {
		if shown[f.Check]++; shown[f.Check] <= maxDetails {
			fmt.Fprintf(w, "  - %s %s: %s\n", f.Check, f.Key, f.Detail)
		} else if shown[f.Check] == maxDetails+1 {
			fmt.Fprintf(w, "  ... %d more of %s\n", n[f.Check]-maxDetails, f.Check)
		}
	}
	if newer > 0 {
		fmt.Fprintf(w, "  note: %d ledger posting(s) newer than the database snapshot were not checked\n", newer)
	}
	switch {
	case len(findings) > 0:
		fmt.Fprintf(w, "RECONCILE FAILED: %d discrepancies\n", len(findings))
	case newer > 0:
		fmt.Fprintln(w, "RECONCILE INCOMPLETE: traffic has not drained, run again")
	default:
		fmt.Fprintln(w, "RECONCILE OK: 0 discrepancies")
	}
}

type moneyConfig struct {
	dbURL, providerURL, providerKey string
	secrets                         []string // scrubbed from error messages
	hardCap                         time.Duration
	lag, busyWait                   time.Duration
}

// runMoney is `reconcile -money`: exit 0 clean, 1 discrepancies, 2 could not run.
func runMoney(cfg moneyConfig, stdout, stderr io.Writer) int {
	fail := func(err error) int {
		msg := err.Error()
		for _, secret := range cfg.secrets {
			if secret != "" {
				msg = strings.ReplaceAll(msg, secret, "[redacted]")
			}
		}
		fmt.Fprintf(stderr, "reconcile: could not run: %s\n", msg)
		return 2
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Minute)
	defer cancel()
	pool, err := pgxpool.New(ctx, cfg.dbURL)
	if err != nil {
		return fail(fmt.Errorf("postgres: %w", err))
	}
	defer pool.Close()
	provider := newProviderClient(cfg.providerURL, cfg.providerKey)
	if cfg.busyWait > 0 {
		provider.busyWait = cfg.busyWait
	}
	s, err := collect(ctx, pool, provider, cfg.lag)
	if err != nil {
		return fail(err)
	}
	s.HardCap = cfg.hardCap
	_, newer := comparable(s)
	findings := checkMoney(s)
	printMoney(stdout, s, findings, newer)
	switch {
	case len(findings) > 0:
		return 1
	case newer > 0:
		return 2
	}
	return 0
}
