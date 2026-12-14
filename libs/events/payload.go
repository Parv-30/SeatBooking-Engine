package events

import (
	"bytes"
	"embed"
	"encoding/json"
	"fmt"
	"sync"

	"github.com/santhosh-tekuri/jsonschema/v5"
)

//go:embed schema/payloads/*.json
var payloadFS embed.FS

// payloadSchemaFiles maps an event type to its payload schema file.
var payloadSchemaFiles = map[string]string{
	"ShowUpserted":            "catalog.show-upserted.v1.json",
	"ShowCancelled":           "catalog.show-cancelled.v1.json",
	"SeatHeld":                "seat.seat-held.v1.json",
	"SeatHoldReleased":        "seat.seat-hold-released.v1.json",
	"SeatsReserved":           "seat.seats-reserved.v1.json",
	"SeatsConfirmed":          "seat.seats-confirmed.v1.json",
	"SeatsReleased":           "seat.seats-released.v1.json",
	"SeatsExpired":            "seat.seats-expired.v1.json",
	"PaymentUnknown":          "booking.payment-unknown.v1.json",
	"PaymentResolved":         "booking.payment-resolved.v1.json",
	"BookingConfirmed":        "booking.booking-confirmed.v1.json",
	"BookingFailed":           "booking.booking-failed.v1.json",
	"BookingCreated":          "booking.booking-created.v1.json",
	"BookingAwaitingPayment":  "booking.booking-awaiting-payment.v1.json",
	"PaymentRequested":        "booking.payment-requested.v1.json",
	"TicketsIssued":           "booking.tickets-issued.v1.json",
	"BookingExpired":          "booking.booking-expired.v1.json",
	"BookingCompensating":     "booking.booking-compensating.v1.json",
	"CancellationDecided":     "booking.cancellation-decided.v1.json",
	"RefundRequested":         "booking.refund-requested.v1.json",
	"BookingCancelled":        "booking.booking-cancelled.v1.json",
	"BookingRefunded":         "booking.booking-refunded.v1.json",
	"PaymentInitiated":        "payment.payment-initiated.v1.json",
	"PaymentCaptured":         "payment.payment-captured.v1.json",
	"PaymentOutcomeUnknown":   "payment.payment-outcome-unknown.v1.json",
	"LedgerTransactionPosted": "payment.ledger-transaction-posted.v1.json",
	"PaymentSettled":          "payment.payment-settled.v1.json",
	"PaymentMismatched":       "payment.payment-mismatched.v1.json",
	"PaymentFailed":           "payment.payment-failed.v1.json",
	"RefundCreated":           "payment.refund-created.v1.json",
	"RefundUnknown":           "payment.refund-unknown.v1.json",
	"RefundRetried":           "payment.refund-retried.v1.json",
	"RefundSettled":           "payment.refund-settled.v1.json",
	"RefundFailedEscalated":   "payment.refund-failed-escalated.v1.json",
	"RefundRejected":          "payment.refund-rejected.v1.json",
	"RefundPolicyPublished":   "payment.refund-policy-published.v1.json",
	"PaymentVoidRetried":      "payment.payment-void-retried.v1.json",
	"AdminActionDenied":       "admin.admin-action-denied.v1.json",
	"AdminActionFailed":       "admin.admin-action-failed.v1.json",
	"AdminViewed":             "admin.admin-viewed.v1.json",
}

var (
	payloadMu       sync.Mutex
	payloadCompiled = map[string]*jsonschema.Schema{}
)

func payloadSchema(eventType string) (*jsonschema.Schema, error) {
	file, ok := payloadSchemaFiles[eventType]
	if !ok {
		return nil, fmt.Errorf("no payload schema registered for event type %q", eventType)
	}
	payloadMu.Lock()
	defer payloadMu.Unlock()
	if s, ok := payloadCompiled[eventType]; ok {
		return s, nil
	}
	raw, err := payloadFS.ReadFile("schema/payloads/" + file)
	if err != nil {
		return nil, err
	}
	url := "https://seatflow.dev/schemas/payloads/" + file
	c := jsonschema.NewCompiler()
	c.Draft = jsonschema.Draft2020
	if err := c.AddResource(url, bytes.NewReader(raw)); err != nil {
		return nil, err
	}
	s, err := c.Compile(url)
	if err != nil {
		return nil, err
	}
	payloadCompiled[eventType] = s
	return s, nil
}

// ValidatePayload checks an event payload against the payload schema
// registered for eventType. Unknown event types are an error.
func ValidatePayload(eventType string, payload []byte) error {
	sch, err := payloadSchema(eventType)
	if err != nil {
		return fmt.Errorf("payload schema: %w", err)
	}
	dec := json.NewDecoder(bytes.NewReader(payload))
	dec.UseNumber()
	var doc any
	if err := dec.Decode(&doc); err != nil {
		return fmt.Errorf("invalid payload JSON: %w", err)
	}
	if err := sch.Validate(doc); err != nil {
		return fmt.Errorf("payload invalid: %w", err)
	}
	return nil
}
