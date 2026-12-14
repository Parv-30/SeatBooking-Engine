package events

import (
	"encoding/json"
	"os"
	"path/filepath"
	"testing"
)

// newContractTypes are the booking, payment and admin payloads of RFC 0002
// section 10 beyond the four that existed before it.
var newContractTypes = []string{
	"BookingCreated", "BookingAwaitingPayment", "PaymentRequested", "TicketsIssued", "BookingExpired",
	"BookingCompensating", "CancellationDecided", "RefundRequested", "BookingCancelled", "BookingRefunded",
	"PaymentInitiated", "PaymentCaptured", "PaymentOutcomeUnknown", "LedgerTransactionPosted", "PaymentSettled",
	"PaymentMismatched", "PaymentFailed", "RefundCreated", "RefundUnknown", "RefundRetried", "RefundSettled",
	"RefundFailedEscalated", "RefundRejected", "RefundPolicyPublished", "PaymentVoidRetried",
	"AdminActionDenied", "AdminActionFailed", "AdminViewed",
}

// openedTypes existed before these contracts and only gained optional fields.
// Their schemas are published and open, so no new `false` name can be added to
// them and they have no pii fixture.
var openedTypes = []string{"PaymentUnknown", "PaymentResolved", "BookingConfirmed", "BookingFailed"}

var forbiddenNames = []string{
	"cardNumber", "pan", "cvv", "cvc", "cardToken", "email", "name", "contactEmail", "contactName", "token",
}

func readObject(t *testing.T, path string) map[string]any {
	t.Helper()
	raw, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	var out map[string]any
	if err := json.Unmarshal(raw, &out); err != nil {
		t.Fatalf("%s: %v", path, err)
	}
	return out
}

func validateObject(t *testing.T, eventType string, doc map[string]any) error {
	t.Helper()
	raw, err := json.Marshal(doc)
	if err != nil {
		t.Fatal(err)
	}
	return ValidatePayload(eventType, raw)
}

func payloadFixture(dir, name string) string {
	return filepath.Join("fixtures", "payloads", dir, name+".json")
}

func TestContractCoverage(t *testing.T) {
	for _, typ := range append(append([]string{}, openedTypes...), newContractTypes...) {
		t.Run(typ, func(t *testing.T) {
			if _, ok := payloadSchemaFiles[typ]; !ok {
				t.Fatalf("no payload schema registered for %s", typ)
			}
			valid := readObject(t, payloadFixture("valid", typ))
			if err := validateObject(t, typ, valid); err != nil {
				t.Fatalf("valid fixture: %v", err)
			}
			missing := readObject(t, payloadFixture("invalid", typ+".missing-required"))
			if err := validateObject(t, typ, missing); err == nil {
				t.Fatal("missing-required fixture accepted")
			}
		})
	}
}

// The pii fixture must fail for the PII alone: it is the valid payload plus an
// email address. Every forbidden name is also refused by the schema itself.
func TestNewContractsRefuseCardDataAndPII(t *testing.T) {
	for _, typ := range newContractTypes {
		t.Run(typ, func(t *testing.T) {
			pii := readObject(t, payloadFixture("invalid", typ+".pii"))
			if err := validateObject(t, typ, pii); err == nil {
				t.Fatal("pii fixture accepted")
			}
			delete(pii, "email")
			if err := validateObject(t, typ, pii); err != nil {
				t.Fatalf("pii fixture is invalid without the email too: %v", err)
			}
			for _, name := range forbiddenNames {
				pii[name] = "x"
				if err := validateObject(t, typ, pii); err == nil {
					t.Errorf("%s accepted", name)
				}
				delete(pii, name)
			}
			schema := readObject(t, filepath.Join("schema", "payloads", payloadSchemaFiles[typ]))
			if schema["additionalProperties"] != true {
				t.Errorf("additionalProperties = %v, want true", schema["additionalProperties"])
			}
		})
	}
}

// Each required field is required on its own, not only the one a fixture drops.
func TestContractRequiredFields(t *testing.T) {
	common := []string{"paymentId", "bookingId"}
	refund := append([]string{"refundId", "amountPaise"}, common...)
	required := map[string][]string{
		"BookingCreated":          {"bookingId", "showId", "showVersion", "seatIds", "amountPaise", "currency"},
		"BookingAwaitingPayment":  {"bookingId", "showId", "reservedUntil", "payBy"},
		"PaymentRequested":        {"bookingId", "amountPaise"},
		"PaymentUnknown":          {"bookingId"},
		"PaymentResolved":         {"bookingId"},
		"BookingConfirmed":        {"bookingId"},
		"TicketsIssued":           {"bookingId", "showId", "ticketIds"},
		"BookingFailed":           {"bookingId"},
		"BookingExpired":          {"bookingId", "showId", "reason"},
		"BookingCompensating":     {"bookingId", "showId", "reason", "amountPaise", "currency"},
		"CancellationDecided":     {"bookingId", "slabPercent", "refundPaise", "feePaise", "trigger", "policyId"},
		"RefundRequested":         {"bookingId", "amountPaise", "slabPercent", "feePaise", "policyId", "trigger"},
		"BookingCancelled":        {"bookingId", "showId"},
		"BookingRefunded":         {"bookingId", "refundedPaise"},
		"PaymentInitiated":        append([]string{"amountPaise", "currency"}, common...),
		"PaymentCaptured":         append([]string{"amountPaise"}, common...),
		"PaymentOutcomeUnknown":   common,
		"LedgerTransactionPosted": {"ledgerTransactionId", "reference", "transactionType", "amountPaise", "currency", "via"},
		"PaymentSettled":          append([]string{"amountPaise", "currency", "ledgerTransactionId", "refundForced"}, common...),
		"PaymentMismatched": append([]string{"expectedPaise", "expectedCurrency", "postedPaise", "postedCurrency",
			"ledgerTransactionId"}, common...),
		"PaymentFailed":         append([]string{"failureCode"}, common...),
		"RefundCreated":         refund,
		"RefundUnknown":         refund,
		"RefundRetried":         refund,
		"RefundSettled":         append([]string{"ledgerTransactionId"}, refund...),
		"RefundFailedEscalated": append([]string{"refundId", "reason"}, common...),
		"RefundRejected":        append([]string{"reason"}, refund...),
		"RefundPolicyPublished": {"policyId", "policyVersion"},
		"PaymentVoidRetried":    {"paymentId", "bookingId", "mode"},
		"AdminActionDenied":     {"action", "targetId", "resultCode"},
		"AdminActionFailed":     {"action", "targetId", "resultCode"},
		"AdminViewed":           {"action", "targetId"},
	}
	if want := len(openedTypes) + len(newContractTypes); len(required) != want {
		t.Fatalf("required table has %d types, want %d", len(required), want)
	}
	for typ, fields := range required {
		for _, field := range fields {
			doc := readObject(t, payloadFixture("valid", typ))
			if _, ok := doc[field]; !ok {
				t.Errorf("%s: valid fixture lacks %s", typ, field)
				continue
			}
			delete(doc, field)
			if err := validateObject(t, typ, doc); err == nil {
				t.Errorf("%s: accepted without %s", typ, field)
			}
		}
	}
}

// Value rules shared by the contracts: ids, integer paise, currencies, times,
// closed value lists and array bounds.
func TestContractValueRules(t *testing.T) {
	cases := []struct {
		typ, field string
		value      any
		valid      bool
	}{
		{"PaymentSettled", "bookingId", "bk 1", false},
		{"PaymentSettled", "paymentId", "", false},
		{"PaymentSettled", "amountPaise", -1, false},
		{"PaymentSettled", "amountPaise", 450.5, false},
		{"PaymentSettled", "amountPaise", "45000", false},
		{"PaymentSettled", "amountPaise", 0, true},
		{"PaymentSettled", "currency", "USD", false},
		{"PaymentSettled", "refundForced", "false", false},
		{"PaymentMismatched", "postedCurrency", "USD", true},
		{"PaymentMismatched", "postedCurrency", "usd", false},
		{"PaymentMismatched", "expectedCurrency", "USD", false},
		{"BookingAwaitingPayment", "payBy", "tomorrow", false},
		{"BookingAwaitingPayment", "reservedUntil", "2026-12-07T10:00:00+05:30", true},
		{"BookingCreated", "seatIds", []string{}, false},
		{"BookingCreated", "seatIds", []string{"A1", "A2", "A3", "A4", "A5", "A6", "A7"}, false},
		{"BookingCreated", "seatIds", []string{"A1", "A1"}, false},
		{"TicketsIssued", "ticketIds", []string{}, false},
		{"TicketsIssued", "ticketIds", []string{"1", "2", "3", "4", "5", "6", "7"}, false},
		{"TicketsIssued", "ticketIds", []string{"eyJh.bGci.sig/+="}, false},
		{"PaymentResolved", "resolution", "ABANDONED", true},
		{"PaymentResolved", "resolution", "SETTLED", false},
		{"LedgerTransactionPosted", "transactionType", "VOID", false},
		{"LedgerTransactionPosted", "reference", "refund:b0000000-0000-4000-8000-000000000001", true},
		{"LedgerTransactionPosted", "via", "CREATE_RESPONSE", false},
		{"RefundRequested", "trigger", "ADMIN", false},
		{"RefundRejected", "reason", "REJECTED_CAP", true},
		{"RefundRejected", "reason", "OTHER", false},
		{"PaymentVoidRetried", "mode", "REFUND", true},
		{"PaymentVoidRetried", "mode", "CANCEL", false},
		{"CancellationDecided", "slabPercent", 101, false},
		{"BookingExpired", "reason", "free text about someone", false},
		{"AdminActionDenied", "targetId", "/admin/v1/refund-policies", true},
		{"AdminActionDenied", "action", "POST /admin/v1/refunds/{id}/retry", true},
	}
	for _, tc := range cases {
		doc := readObject(t, payloadFixture("valid", tc.typ))
		doc[tc.field] = tc.value
		if err := validateObject(t, tc.typ, doc); (err == nil) != tc.valid {
			t.Errorf("%s %s=%v: valid=%v, got %v", tc.typ, tc.field, tc.value, tc.valid, err)
		}
	}
}
