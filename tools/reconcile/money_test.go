package main

import (
	"bytes"
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

var t0 = time.Date(2026, 12, 7, 12, 0, 0, 0, time.UTC)

func ptr[T any](v T) *T { return &v }

const (
	bOK   = "b0000000-0000-4000-8000-000000000001" // CONFIRMED, 45000
	bCanc = "b0000000-0000-4000-8000-000000000002" // CANCELLED, 75 % back
	bComp = "b0000000-0000-4000-8000-000000000003" // REFUNDED, 100 % back
	bZero = "b0000000-0000-4000-8000-000000000004" // CANCELLED, nothing back
	bNew  = "b0000000-0000-4000-8000-000000000099" // not in the clean snapshot
)

func charge(booking string, paise int64) LedgerTxn {
	return LedgerTxn{ID: "c-" + booking, Type: TxnCharge, Reference: booking, AmountMinor: paise, Currency: "INR",
		CreatedAt: t0.Add(-2 * time.Hour)}
}

func ledgerRefund(booking string, paise int64) LedgerTxn {
	return LedgerTxn{ID: "r-" + booking, Type: TxnRefund, Reference: "refund:" + booking, AmountMinor: paise, Currency: "INR",
		CreatedAt: t0.Add(-time.Hour)}
}

func zeroIntegrity() Integrity {
	return Integrity{Status: "COMPLETED", EntriesImbalanceCount: ptr[int64](0), AccountBalanceMismatchCount: ptr[int64](0),
		CurrencyMismatchCount: ptr[int64](0), DeadWebhookCount: ptr[int64](0), OverdueObjectCount: ptr[int64](0)}
}

// clean is a consistent state holding every kind of finished booking. Index 0 of
// each slice belongs to bOK.
func clean() Snapshot {
	old := t0.Add(-2 * time.Hour)
	booking := func(id, status, seat string) Booking {
		return Booking{ID: id, Status: status, ShowID: "s1", Currency: "INR", AmountPaise: 45000, Seats: []string{seat},
			ReservedUntil: ptr(old), PaymentSettled: true, UpdatedAt: old}
	}
	payment := func(id, booking string, refunded int64) Payment {
		return Payment{ID: id, BookingID: booking, Status: "SETTLED", AmountPaise: 45000, RefundedPaise: refunded}
	}
	refund := func(id, payment, booking string, paise int64) Refund {
		return Refund{ID: id, PaymentID: payment, BookingID: booking, Status: "SETTLED", AmountPaise: paise, CreatedAt: old}
	}
	canc, zero := booking(bCanc, "CANCELLED", "A2"), booking(bZero, "CANCELLED", "A4")
	canc.RefundDuePaise, zero.RefundDuePaise = ptr[int64](33750), ptr[int64](0)
	return Snapshot{
		Now:      t0,
		Bookings: []Booking{booking(bOK, "CONFIRMED", "A1"), canc, booking(bComp, "REFUNDED", "A3"), zero},
		Seats:    []SeatRow{{ShowID: "s1", SeatID: "A1", BookingID: bOK, Status: "CONFIRMED"}},
		Payments: []Payment{payment("p1", bOK, 0), payment("p2", bCanc, 33750), payment("p3", bComp, 45000), payment("p4", bZero, 0)},
		Refunds:  []Refund{refund("rf2", "p2", bCanc, 33750), refund("rf3", "p3", bComp, 45000)},
		Tickets:  []Ticket{{BookingID: bOK, Status: "UNUSED"}, {BookingID: bCanc, Status: "VOID"}},
		Sagas:    []Saga{{BookingID: bOK, Saga: "CHECKOUT", Step: "CONFIRM_SEATS", Status: "DONE", DeadlineAt: ptr(old)}},
		Ledger: []LedgerTxn{charge(bOK, 45000), charge(bCanc, 45000), ledgerRefund(bCanc, 33750),
			charge(bComp, 45000), ledgerRefund(bComp, 45000), charge(bZero, 45000)},
		Integrity: zeroIntegrity(),
	}
}

// pending adds a booking with no ledger posting, payment or seat.
func pending(s *Snapshot, status string) *Booking {
	s.Bookings = append(s.Bookings, Booking{ID: bNew, Status: status, ShowID: "s1", Currency: "INR", AmountPaise: 45000,
		Seats: []string{"B1"}, ReservedUntil: ptr(t0.Add(5 * time.Minute)), UpdatedAt: t0.Add(-time.Minute)})
	return &s.Bookings[len(s.Bookings)-1]
}

// paid gives bNew a SETTLED payment; the caller adds the ledger posting.
func paid(s *Snapshot, paise int64) *Payment {
	s.Payments = append(s.Payments, Payment{ID: "p9", BookingID: bNew, Status: "SETTLED", AmountPaise: paise})
	return &s.Payments[len(s.Payments)-1]
}

// dead is bNew in a state that must not keep money, charged 45000.
func dead(s *Snapshot, status string) {
	pending(s, status).PaymentSettled = true
	paid(s, 45000)
	s.Ledger = append(s.Ledger, charge(bNew, 45000))
}

// refunded adds a settled refund of paise for bNew, consistently on both sides.
func refunded(s *Snapshot, paise int64) {
	s.Payments[len(s.Payments)-1].RefundedPaise = paise
	s.Refunds = append(s.Refunds, Refund{ID: "rf9", PaymentID: "p9", BookingID: bNew, Status: "SETTLED", AmountPaise: paise, CreatedAt: t0})
	if paise > 0 {
		s.Ledger = append(s.Ledger, ledgerRefund(bNew, paise))
	}
}

func checksOf(fs []Finding) []string {
	out := []string{}
	for _, f := range fs {
		out = append(out, f.Check)
	}
	return out
}

func TestCheckMoney(t *testing.T) {
	confirmedSeat := func(s *Snapshot, booking string) {
		s.Seats = append(s.Seats, SeatRow{ShowID: "s1", SeatID: "B1", BookingID: booking, Status: "CONFIRMED"})
	}
	releasing := func(s *Snapshot, status string) {
		s.Sagas = append(s.Sagas, Saga{BookingID: bNew, Saga: "CANCEL", Step: "RELEASE_SEATS", Status: status,
			DeadlineAt: ptr(t0.Add(time.Minute))})
	}
	cases := []struct {
		name   string
		mutate func(*Snapshot)
		want   []string // the checks of every finding, in order
	}{
		{"clean", func(*Snapshot) {}, nil},

		{"K1 seat row not confirmed", func(s *Snapshot) { s.Seats[0].Status = "PENDING_PAYMENT"; s.Seats[0].ReservedUntil = ptr(t0) }, []string{"K1"}},
		{"K1 seat row missing", func(s *Snapshot) { s.Seats = nil }, []string{"K1"}},
		{"K1 payment not settled", func(s *Snapshot) { s.Payments[0].Status = "CAPTURED" }, []string{"K1", "K4"}},
		{"K1 no charge", func(s *Snapshot) { s.Ledger = s.Ledger[1:] }, []string{"K1", "K4"}},
		{"K1 charge of another amount", func(s *Snapshot) { s.Ledger[0].AmountMinor = 100 }, []string{"K1", "K4"}},

		{"K2 seat of a booking that does not exist", func(s *Snapshot) { confirmedSeat(s, bNew) }, []string{"K2"}},
		{"K2 seat of an unpaid booking", func(s *Snapshot) { pending(s, "AWAITING_PAYMENT"); confirmedSeat(s, bNew) }, []string{"K2"}},
		{"K2 confirming within the deadline is fine", func(s *Snapshot) { pending(s, "CONFIRMING_SEATS"); confirmedSeat(s, bNew) }, nil},
		{"K2 confirming past the deadline", func(s *Snapshot) {
			pending(s, "CONFIRMING_SEATS").ReservedUntil = ptr(t0.Add(-hardCap))
			confirmedSeat(s, bNew)
		}, []string{"K2"}},
		{"K2 cancel with the release still active is fine", func(s *Snapshot) {
			pending(s, "CANCELLATION_PENDING").RefundDuePaise = ptr[int64](0)
			confirmedSeat(s, bNew)
			releasing(s, "ACTIVE")
		}, nil},
		{"K2 cancel without an active release", func(s *Snapshot) {
			pending(s, "CANCELLATION_PENDING").RefundDuePaise = ptr[int64](0)
			confirmedSeat(s, bNew)
		}, []string{"K2"}},

		{"K3 charge of an unknown booking", func(s *Snapshot) { s.Ledger = append(s.Ledger, charge(bNew, 100)) }, []string{"K3", "K4"}},
		{"K3 charge of an expired booking without refund", func(s *Snapshot) {
			pending(s, "EXPIRED")
			paid(s, 45000)
			s.Ledger = append(s.Ledger, charge(bNew, 45000))
		}, []string{"K3"}},

		{"K4 ledger refunded more than posted", func(s *Snapshot) {
			s.Ledger[4].AmountMinor = 50000
		}, []string{"K4"}},
		{"K4 settled totals differ", func(s *Snapshot) { s.Payments[2].RefundedPaise = 44000 }, []string{"K4"}},
		{"K4 ledger refund of an unknown payment", func(s *Snapshot) { s.Ledger = append(s.Ledger, ledgerRefund(bNew, 1)) }, []string{"K4"}},

		{"K5 two charges", func(s *Snapshot) { s.Ledger = append(s.Ledger, charge(bOK, 45000)) }, []string{"K4", "K5"}},
		{"K5 two refunds", func(s *Snapshot) {
			// the two postings add up to what Payment recorded, so only the count is wrong
			s.Ledger[2].AmountMinor = 30000
			s.Ledger = append(s.Ledger, ledgerRefund(bCanc, 3750))
		}, []string{"K5"}},

		{"K6 compensating with money taken and no refund", func(s *Snapshot) {
			pending(s, "COMPENSATING").PaymentSettled = true
		}, []string{"K6"}},
		{"K6 refunded in part only", func(s *Snapshot) {
			s.Refunds[1].AmountPaise, s.Payments[2].RefundedPaise, s.Ledger[4].AmountMinor = 40000, 40000, 40000
		}, []string{"K3", "K6"}},
		{"K6 cancel with a refund due and no row", func(s *Snapshot) {
			pending(s, "CANCELLED").RefundDuePaise = ptr[int64](100)
		}, []string{"K6"}},
		{"K6 cancel pending re-issued for ever", func(s *Snapshot) {
			b := pending(s, "CANCELLATION_PENDING")
			b.RefundDuePaise, b.UpdatedAt = ptr[int64](100), t0.Add(-24*time.Hour)
		}, []string{"K6"}},
		{"K6 compensating, nothing taken, just now", func(s *Snapshot) { pending(s, "COMPENSATING") }, nil},
		{"K6 compensating, nothing taken, never resolving", func(s *Snapshot) {
			pending(s, "COMPENSATING").UpdatedAt = t0.Add(-compensationGrace - time.Second)
		}, []string{"K6"}},
		{"K6 cancel row of another amount", func(s *Snapshot) { s.Bookings[1].RefundDuePaise = ptr[int64](40500) }, []string{"K6"}},

		{"K7 live ticket of a cancelled booking", func(s *Snapshot) { s.Tickets[1].Status = "UNUSED" }, []string{"K7"}},
		{"K7 live ticket of no booking", func(s *Snapshot) { s.Tickets = append(s.Tickets, Ticket{BookingID: bNew, Status: "UNUSED"}) }, []string{"K7"}},

		{"K8 active saga past deadline by more than 5 min", func(s *Snapshot) {
			s.Sagas[0].Status, s.Sagas[0].DeadlineAt = "ACTIVE", ptr(t0.Add(-sagaGrace-time.Second))
		}, []string{"K8"}},
		{"K8 active saga just past deadline is fine", func(s *Snapshot) {
			s.Sagas[0].Status, s.Sagas[0].DeadlineAt = "ACTIVE", ptr(t0.Add(-sagaGrace))
		}, nil},
		{"K8 stuck saga", func(s *Snapshot) { s.Sagas[0].Status = "STUCK" }, []string{"K8"}},
		{"K8 paid booking stuck in CONFIRMING_SEATS", func(s *Snapshot) {
			// ticket conflict or stopped confirm: no seat row is CONFIRMED, the sweeper already removed them
			b := pending(s, "CONFIRMING_SEATS")
			b.ReservedUntil, b.PaymentSettled = ptr(t0.Add(-hardCap-time.Second)), true
			paid(s, 45000)
			s.Ledger = append(s.Ledger, charge(bNew, 45000))
		}, []string{"K8"}},
		{"K8 pending row past the hard cap", func(s *Snapshot) {
			s.Seats = append(s.Seats, SeatRow{ShowID: "s1", SeatID: "B1", BookingID: bNew, Status: "PENDING_PAYMENT",
				ReservedUntil: ptr(t0.Add(-hardCap - time.Second))})
		}, []string{"K8"}},
		{"K8 refund unsettled for over an hour", func(s *Snapshot) {
			pending(s, "CANCELLED").RefundDuePaise = ptr[int64](100)
			paid(s, 45000).ReservedPaise = 100
			s.Ledger = append(s.Ledger, charge(bNew, 45000))
			s.Refunds = append(s.Refunds, Refund{ID: "rf9", PaymentID: "p9", BookingID: bNew, Status: "UNKNOWN",
				AmountPaise: 100, CreatedAt: t0.Add(-2 * time.Hour)})
		}, []string{"K8"}},
		{"K8 overdue provider object", func(s *Snapshot) { s.Integrity.OverdueObjectCount = ptr[int64](1) }, []string{"K8"}},

		{"K9 entries imbalance", func(s *Snapshot) { s.Integrity.EntriesImbalanceCount = ptr[int64](1) }, []string{"K9"}},
		{"K9 balance mismatch", func(s *Snapshot) { s.Integrity.AccountBalanceMismatchCount = ptr[int64](2) }, []string{"K9"}},
		{"K9 currency mismatch", func(s *Snapshot) { s.Integrity.CurrencyMismatchCount = ptr[int64](1) }, []string{"K9"}},
		{"K9 a failed run is never clean", func(s *Snapshot) { s.Integrity.Status = "FAILED" }, []string{"K9"}},

		{"K10 unhandled quarantine", func(s *Snapshot) { s.Quarantine = []Quarantined{{ID: 1, Reason: "UNHANDLED"}} }, []string{"K10"}},
		{"K10 handled quarantine is fine", func(s *Snapshot) { s.Quarantine = []Quarantined{{ID: 1, Handled: true}} }, nil},
		{"K10 dead webhook", func(s *Snapshot) { s.Integrity.DeadWebhookCount = ptr[int64](1) }, []string{"K10"}},
		{"K10 escalated refund counts as tracked", func(s *Snapshot) {
			s.Refunds[1].Status = "FAILED_ESCALATED"
			s.Payments[2].RefundedPaise, s.Payments[2].ReservedPaise = 0, 45000
			s.Ledger = append(s.Ledger[:4], s.Ledger[5])
		}, []string{"K10"}},
		{"K10 mismatched payment", func(s *Snapshot) {
			pending(s, "REFUNDED").PaymentSettled = true
			s.Payments = append(s.Payments, Payment{ID: "p9", BookingID: bNew, Status: "CAPTURED", AmountPaise: 45000,
				PostedPaise: ptr[int64](100), RefundedPaise: 100, EscalationReason: "MISMATCH", Escalated: true})
			s.Refunds = append(s.Refunds, Refund{ID: "rf9", PaymentID: "p9", BookingID: bNew, Status: "SETTLED",
				AmountPaise: 100, CreatedAt: t0})
			s.Ledger = append(s.Ledger, charge(bNew, 100), ledgerRefund(bNew, 100))
		}, []string{"K10"}},
		{"K10 escalated payment", func(s *Snapshot) { s.Payments[0].Escalated = true }, []string{"K10"}},

		// money given back while the seat stays sold
		{"C1 confirmed booking fully refunded on both sides", func(s *Snapshot) {
			s.Payments[0].RefundedPaise = 45000
			s.Refunds = append(s.Refunds, Refund{ID: "rf1", PaymentID: "p1", BookingID: bOK, Status: "SETTLED", AmountPaise: 45000, CreatedAt: t0})
			s.Ledger = append(s.Ledger, ledgerRefund(bOK, 45000))
		}, []string{"K1"}},
		{"C1 confirmed booking with a requested refund row", func(s *Snapshot) {
			s.Refunds = append(s.Refunds, Refund{ID: "rf1", PaymentID: "p1", BookingID: bOK, Status: "REQUESTED", AmountPaise: 45000, CreatedAt: t0})
		}, []string{"K1"}},
		{"C1 confirmed booking with a ledger refund only", func(s *Snapshot) {
			s.Ledger = append(s.Ledger, ledgerRefund(bOK, 100))
		}, []string{"K1", "K4"}},
		{"C1 confirmed booking with reserved refund money only", func(s *Snapshot) { s.Payments[0].ReservedPaise = 100 }, []string{"K1"}},
		{"C1 confirming booking with a refund", func(s *Snapshot) {
			dead(s, "CONFIRMING_SEATS")
			refunded(s, 45000)
		}, []string{"K1"}},

		// a refund must cover the charge
		{"I1 expired booking refunded in full is fine", func(s *Snapshot) { dead(s, "EXPIRED"); refunded(s, 45000) }, nil},
		{"I1 expired booking refunded 1 paise", func(s *Snapshot) { dead(s, "EXPIRED"); refunded(s, 1) }, []string{"K3"}},
		{"I1 failed payment with a zero refund row", func(s *Snapshot) { dead(s, "FAILED_PAYMENT"); refunded(s, 0) }, []string{"K3"}},
		{"I1 unavailable seats refunded in part", func(s *Snapshot) { dead(s, "FAILED_SEATS_UNAVAILABLE"); refunded(s, 44999) }, []string{"K3"}},
		{"I1 charge of no booking refunded in part", func(s *Snapshot) {
			paid(s, 45000)
			s.Ledger = append(s.Ledger, charge(bNew, 45000))
			refunded(s, 1)
		}, []string{"K3"}},
		{"I1 compensating with the refund in flight is fine", func(s *Snapshot) {
			dead(s, "COMPENSATING")
			paid := &s.Payments[len(s.Payments)-1]
			paid.ReservedPaise = 45000
			s.Refunds = append(s.Refunds, Refund{ID: "rf9", PaymentID: "p9", BookingID: bNew, Status: "PENDING", AmountPaise: 45000, CreatedAt: t0})
		}, nil},

		// Payment says the money moved, the ledger does not
		{"I2 settled payment of an expired booking without a charge", func(s *Snapshot) { pending(s, "EXPIRED"); paid(s, 45000) }, []string{"K4"}},
		{"I2 settled payment of a failed booking with another amount", func(s *Snapshot) {
			dead(s, "FAILED_PAYMENT")
			refunded(s, 45000)
			s.Payments[len(s.Payments)-1].AmountPaise = 46000
		}, []string{"K4"}},
		{"I2 settled payment of a confirming booking without a charge", func(s *Snapshot) { pending(s, "CONFIRMING_SEATS"); paid(s, 45000) }, []string{"K4"}},
		{"I2 zero percent cancel without a charge", func(s *Snapshot) { s.Ledger = s.Ledger[:len(s.Ledger)-1] }, []string{"K4"}},
		{"I2 mismatched posting missing from the ledger", func(s *Snapshot) {
			pending(s, "EXPIRED")
			p := paid(s, 45000)
			p.Status, p.PostedPaise = "CAPTURED", ptr[int64](100)
		}, []string{"K4"}},
		{"I2 charge of a payment neither settled nor posted", func(s *Snapshot) {
			dead(s, "EXPIRED")
			refunded(s, 45000)
			s.Payments[len(s.Payments)-1].Status = "FAILED"
		}, []string{"K4"}},

		// rows that stopped moving without a saga to show it
		{"M1 booking left unfinished", func(s *Snapshot) {
			pending(s, "AWAITING_PAYMENT").ReservedUntil = ptr(t0.Add(-hardCap - time.Second))
		}, []string{"K8"}},
		{"M1 booking that never reserved", func(s *Snapshot) {
			b := pending(s, "PENDING")
			b.ReservedUntil, b.ReserveDeadline = nil, ptr(t0.Add(-hardCap-time.Second))
		}, []string{"K8"}},
		{"M1 booking within its deadline is fine", func(s *Snapshot) { pending(s, "PAYMENT_UNKNOWN") }, nil},
		{"M1 payment left unfinished", func(s *Snapshot) {
			pending(s, "EXPIRED")
			p := paid(s, 45000)
			p.Status, p.PayBy = "UNKNOWN", ptr(t0.Add(-time.Hour-time.Second))
		}, []string{"K8"}},

		// Seat's cap is configuration
		{"M6 a larger hard cap is honoured", func(s *Snapshot) {
			s.HardCap = time.Hour
			pending(s, "CONFIRMING_SEATS").ReservedUntil = ptr(t0.Add(-30 * time.Minute))
			confirmedSeat(s, bNew)
		}, nil},

		// a posting made after the database snapshot cannot be compared with it
		{"M2 posting newer than the snapshot", func(s *Snapshot) {
			late := charge(bNew, 45000)
			late.CreatedAt = t0.Add(time.Second)
			s.Ledger = append(s.Ledger, late)
		}, nil},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			s := clean()
			tc.mutate(&s)
			got := checkMoney(s)
			want := tc.want
			if want == nil {
				want = []string{}
			}
			if !reflect.DeepEqual(checksOf(got), want) {
				t.Fatalf("findings %v, want checks %v", got, want)
			}
		})
	}
}

func TestFindingsPrintNoUnsafeText(t *testing.T) {
	s := clean()
	s.Quarantine = []Quarantined{{ID: 7, Reason: "bad reason\nRECONCILE OK: someone@example.com"}}
	var out bytes.Buffer
	printMoney(&out, s, checkMoney(s), 0)
	if strings.Contains(out.String(), "\nRECONCILE OK") || strings.Contains(out.String(), "@") {
		t.Fatalf("free text must be reduced to code characters:\n%s", out.String())
	}
	if !strings.Contains(out.String(), "RECONCILE FAILED: 1 discrepancies") {
		t.Fatalf("missing the verdict:\n%s", out.String())
	}
}

func fixtureBody(t *testing.T, name string) string {
	t.Helper()
	b, err := os.ReadFile("../../tests/contracts/provider/" + name + ".json")
	if err != nil {
		t.Fatal(err)
	}
	var f struct {
		Response struct {
			Body json.RawMessage `json:"body"`
		} `json:"response"`
	}
	if err := json.Unmarshal(b, &f); err != nil {
		t.Fatal(err)
	}
	return string(f.Response.Body)
}

const (
	testKey  = "sk_test_k1_do-not-print"
	lastPage = `{"items":[{"ledgerTransactionId":"7e000000-0000-4000-8000-000000000002","type":"REFUND","reference":"refund:b0000000-0000-4000-8000-000000000001","amountMinor":100,"currency":"INR","createdAt":"2026-12-07T10:00:01Z"}]}`
	healthy  = `{"status":"COMPLETED","entriesImbalanceCount":0,"accountBalanceMismatchCount":0,"currencyMismatchCount":0,"deadWebhookCount":0,"overdueObjectCount":0}`
)

func stub(t *testing.T, handler func(w http.ResponseWriter, r *http.Request)) *providerClient {
	t.Helper()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer "+testKey {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		handler(w, r)
	}))
	t.Cleanup(srv.Close)
	c := newProviderClient(srv.URL, testKey)
	c.busyWait = time.Millisecond
	return c
}

func TestTransactionsPagesToTheLastPage(t *testing.T) {
	first := fixtureBody(t, "report-transactions")
	var cursors []string
	c := stub(t, func(w http.ResponseWriter, r *http.Request) {
		cursors = append(cursors, r.URL.Query().Get("after"))
		if r.URL.Query().Get("after") == "" {
			_, _ = w.Write([]byte(first))
			return
		}
		_, _ = w.Write([]byte(lastPage))
	})
	got, err := c.Transactions(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	if len(got) != 2 || got[0].Type != TxnCharge || got[0].AmountMinor != 45000 || got[1].Type != TxnRefund {
		t.Fatalf("got %+v", got)
	}
	if len(cursors) != 2 || cursors[1] == "" {
		t.Fatalf("cursors %q", cursors)
	}
}

func TestProviderDoubtsAreErrors(t *testing.T) {
	answers := map[string]struct {
		status int
		body   string
	}{
		"server error":         {500, `{"code":"` + testKey + `"}`},
		"redirect":             {302, ``},
		"not json":             {200, `<html>`},
		"truncated":            {200, `{"items":[`},
		"no items":             {200, `{}`},
		"unknown posting type": {200, `{"items":[{"ledgerTransactionId":"1","type":"ADJUSTMENT","reference":"x","amountMinor":1,"currency":"INR"}]}`},
		"posting without time": {200, `{"items":[{"ledgerTransactionId":"1","type":"CHARGE","reference":"x","amountMinor":1,"currency":"INR"}]}`},
		"incomplete posting":   {200, `{"items":[{"ledgerTransactionId":"1","type":"CHARGE","reference":"x","currency":"INR"}]}`},
		"cursor stands still":  {200, `{"items":[{"ledgerTransactionId":"1","type":"CHARGE","reference":"x","amountMinor":1,"currency":"INR"}],"next":"abc"}`},
		"failed run":           {200, `{"status":"FAILED","deadWebhookCount":0,"overdueObjectCount":0}`},
		"running run":          {200, `{"status":"RUNNING","deadWebhookCount":0,"overdueObjectCount":0}`},
		"completed, no counts": {200, `{"status":"COMPLETED"}`},
	}
	for name, a := range answers {
		t.Run(name, func(t *testing.T) {
			c := stub(t, func(w http.ResponseWriter, _ *http.Request) {
				w.Header().Set("Location", "http://127.0.0.1:1/elsewhere")
				w.WriteHeader(a.status)
				_, _ = w.Write([]byte(a.body))
			})
			var err error
			if strings.Contains(name, "run") || strings.Contains(name, "counts") {
				_, err = c.Integrity(context.Background())
			} else {
				_, err = c.Transactions(context.Background())
			}
			if err == nil {
				t.Fatal("must be an error")
			}
			if strings.Contains(err.Error(), testKey) {
				t.Fatalf("the key must not be printed: %v", err)
			}
		})
	}
}

func TestIntegrityRetriesWhileAnotherRunIsInProgress(t *testing.T) {
	body := fixtureBody(t, "report-integrity")
	var calls atomic.Int32
	c := stub(t, func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Query().Get("fresh") != "true" {
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		if calls.Add(1) < 3 {
			w.WriteHeader(http.StatusTooManyRequests)
			_, _ = w.Write([]byte(`{"code":"RECONCILIATION_RUNNING"}`))
			return
		}
		_, _ = w.Write([]byte(body))
	})
	r, err := c.Integrity(context.Background())
	if err != nil || r.Status != "COMPLETED" || calls.Load() != 3 {
		t.Fatalf("r=%+v err=%v calls=%d", r, err, calls.Load())
	}
}

func TestIntegrityGivesUpWhenAlwaysBusy(t *testing.T) {
	var calls atomic.Int32
	c := stub(t, func(w http.ResponseWriter, _ *http.Request) {
		calls.Add(1)
		w.WriteHeader(http.StatusTooManyRequests)
	})
	if _, err := c.Integrity(context.Background()); err == nil || calls.Load() != busyAttempts {
		t.Fatalf("err=%v calls=%d", err, calls.Load())
	}
}

func TestMoneyCannotRunIsExitTwo(t *testing.T) {
	var out, errOut bytes.Buffer
	cfg := moneyConfig{dbURL: "postgres://reconcile_ro:s3cret-pw@127.0.0.1:1/seatflow?connect_timeout=2",
		providerURL: "http://127.0.0.1:1", providerKey: testKey, secrets: []string{"s3cret-pw", testKey}}
	if code := runMoney(cfg, &out, &errOut); code != 2 {
		t.Fatalf("exit %d, want 2", code)
	}
	if strings.Contains(out.String(), "RECONCILE OK") || strings.Contains(errOut.String(), "s3cret-pw") ||
		strings.Contains(errOut.String(), testKey) {
		t.Fatalf("out=%q err=%q", out.String(), errOut.String())
	}
}

func TestMoneyFlagAndSettings(t *testing.T) {
	var out, errOut bytes.Buffer
	for _, name := range []string{"RECONCILE_DB_URL", "RECONCILE_DB_PASSWORD", "PROVIDER_API_KEY", "PROVIDER_API_URL"} {
		t.Setenv(name, "")
	}
	empty := filepath.Join(t.TempDir(), "empty.env")
	if err := os.WriteFile(empty, nil, 0o600); err != nil {
		t.Fatal(err)
	}
	t.Setenv("SEATFLOW_ENV_FILE", empty)
	for _, name := range []string{"RESERVE_HARD_CAP", "RECONCILE_LEDGER_HOST_PORT", "POSTGRES_HOST_PORT"} {
		t.Setenv(name, "")
	}
	if code := run([]string{"-money"}, &out, &errOut); code != 2 {
		t.Fatalf("no settings: exit %d, want 2 (%s)", code, errOut.String())
	}
	if code := run([]string{"-money", "-show", "s1"}, &out, &errOut); code != 2 {
		t.Fatalf("-show with -money: exit %d, want 2", code)
	}
	if code := run([]string{"MONEY=1"}, &out, &errOut); code != 2 {
		t.Fatalf("stray argument: exit %d, want 2", code)
	}
	t.Setenv("RECONCILE_DB_PASSWORD", "pw")
	t.Setenv("PROVIDER_API_KEY", testKey)
	cfg, err := moneySettings()
	if err != nil || !strings.HasPrefix(cfg.dbURL, "postgres://reconcile_ro:pw@") || cfg.providerURL != "http://127.0.0.1:8097" || cfg.lag != reportLag {
		t.Fatalf("cfg=%+v err=%v", cfg.providerURL, err)
	}

	// a second stack: everything comes from its own env file
	second := filepath.Join(t.TempDir(), "second.env")
	if err := os.WriteFile(second, []byte("RECONCILE_LEDGER_HOST_PORT=8197\nRESERVE_HARD_CAP=1h\nPOSTGRES_HOST_PORT=5999\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	t.Setenv("SEATFLOW_ENV_FILE", second)
	cfg, err = moneySettings()
	if err != nil || cfg.providerURL != "http://127.0.0.1:8197" || cfg.hardCap != time.Hour || !strings.Contains(cfg.dbURL, ":5999/") {
		t.Fatalf("second stack: url=%q cap=%v err=%v", cfg.providerURL, cfg.hardCap, err)
	}
	t.Setenv("RESERVE_HARD_CAP", "soon")
	if _, err := moneySettings(); err == nil {
		t.Fatal("an unreadable RESERVE_HARD_CAP must not be replaced by the default")
	}
	t.Setenv("RESERVE_HARD_CAP", "")
	t.Setenv("SEATFLOW_ENV_FILE", filepath.Join(t.TempDir(), "missing.env"))
	if _, err := moneySettings(); err == nil {
		t.Fatal("a named env file that cannot be read must be an error")
	}
}
