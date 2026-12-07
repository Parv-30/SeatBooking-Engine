package inbox

import (
	"context"
	"encoding/json"
	"fmt"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"

	"seatflow/libs/events"
)

// BookingConsumerName is the consumer-group / inbox consumer name.
const BookingConsumerName = "seat-service-booking"

// Extender keeps the Redis side of a payment-unknown reservation alive
// (reserve.Service implements it).
type Extender interface {
	ExtendReservation(ctx context.Context, bookingID string) error
}

// BookingConsumer applies booking.events to booking_hold_flag, the table the
// expiry sweeper consults before releasing a reservation:
//
//	PaymentUnknown                                   row upserted with payment_unknown = true
//	PaymentResolved, BookingConfirmed, BookingFailed row deleted
//
// Every other event type is ignored. The flag change commits in the same
// transaction as the processed_event row (inbox.Do, per consumer). Only the
// bookingId of the payload is used. The booking payload schemas are open, so
// fields added by a newer producer are accepted and ignored; card fields are
// forbidden by name and make the event invalid.
type BookingConsumer struct {
	pool *pgxpool.Pool
	ext  Extender
}

// NewBookingConsumer wires the consumer. ext may be nil (no Redis TTL extension).
func NewBookingConsumer(pool *pgxpool.Pool, ext Extender) *BookingConsumer {
	return &BookingConsumer{pool: pool, ext: ext}
}

// exactBookingID reads the key "bookingId" and nothing else. Decoding into a
// struct would also match "BookingID" and the like, which the open schemas let
// through unvalidated, and the last such key would win.
func exactBookingID(payload []byte) (string, error) {
	var fields map[string]json.RawMessage
	if err := json.Unmarshal(payload, &fields); err != nil {
		return "", err
	}
	var id string
	if err := json.Unmarshal(fields["bookingId"], &id); err != nil {
		return "", err
	}
	return id, nil
}

// Handle processes one raw booking event. Invalid envelopes/payloads return an
// error and write nothing (the Kafka wrapper routes them to the DLQ).
//
// For PaymentUnknown the Redis seat keys are extended after the commit, also
// for a duplicate delivery (idempotent), so a Redis outage at the first
// delivery heals on redelivery; the failure is reported as ErrPostCommit.
func (c *BookingConsumer) Handle(ctx context.Context, msg []byte) error {
	env, err := events.Parse(msg)
	if err != nil {
		return fmt.Errorf("booking consumer: %w", err)
	}
	var unknown bool
	switch env.Type {
	case "PaymentUnknown":
		unknown = true
	case "PaymentResolved", "BookingConfirmed", "BookingFailed":
	default:
		return nil
	}
	if env.Version != 1 {
		return fmt.Errorf("booking consumer: unsupported %s version %d", env.Type, env.Version)
	}
	if err := events.ValidatePayload(env.Type, env.Payload); err != nil {
		return fmt.Errorf("booking consumer: %w", err)
	}
	eventID, err := uuid.Parse(env.EventID)
	if err != nil {
		return fmt.Errorf("booking consumer: eventId: %w", err)
	}
	bookingID, err := exactBookingID(env.Payload)
	if err != nil {
		return fmt.Errorf("booking consumer: decode: %w", err)
	}

	if _, err := Do(ctx, c.pool, BookingConsumerName, eventID, func(tx pgx.Tx) error {
		if !unknown {
			// Resolved: delete the row (idempotent) instead of storing a false
			// one, so the table only ever holds currently-unknown bookings.
			_, e := tx.Exec(ctx, `DELETE FROM booking_hold_flag WHERE booking_id = $1`, bookingID)
			return e
		}
		_, e := tx.Exec(ctx,
			`INSERT INTO booking_hold_flag (booking_id, payment_unknown) VALUES ($1, true)
			 ON CONFLICT (booking_id) DO UPDATE SET payment_unknown = true, updated_at = now()`, bookingID)
		return e
	}); err != nil {
		return fmt.Errorf("booking consumer: %w", err)
	}
	if unknown && c.ext != nil {
		// The method itself checks the current flag, so a late duplicate after
		// PaymentResolved extends nothing.
		c2, cancel := context.WithTimeout(context.WithoutCancel(ctx), 10*time.Second)
		defer cancel()
		if err := c.ext.ExtendReservation(c2, bookingID); err != nil {
			return fmt.Errorf("%w: %v", ErrPostCommit, err)
		}
	}
	return nil
}
