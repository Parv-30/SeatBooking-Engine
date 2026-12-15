# Booking

[Back to the main README](../../README.md)

Owns the life of a booking: create, pay, confirm, ticket, cancel. Java 21 and Spring Boot, port `127.0.0.1:8092`. It is the
orchestrator of the checkout saga and never calls the payment provider itself.

```mermaid
flowchart TB
  C["Customer"] --> API["REST API"]
  API --> M["BookingMachine (pure) and BookingStore (only writer of status)"]
  Cons["Consumers: payment.events, seat.events, catalog.events (ShowCancelled)"] --> M
  Sweeps["Sweeps: saga, deadline, missing event, refund obligation"] --> M
  M --> PG[("booking, booking_seat, saga_state, ticket, outbox, processed_event")]
  Sweeps --> Seat["Seat: reserve, confirm, release"]
  Sweeps --> Pay["Payment: create, read"]
  API --> Cat["Catalog: prices"]
  PG --> Relay["Outbox relay"] --> K[("booking.events")]
```

## API

| Method and path | Purpose |
|---|---|
| `POST /v1/bookings` | create from a hold (`Idempotency-Key`); prices come from the server |
| `GET /v1/bookings`, `GET /v1/bookings/{bookingId}` | your bookings; another user's is a 404 |
| `POST /v1/bookings/{bookingId}/pay` | pay with a card token (`Idempotency-Key`), answers 202 |
| `GET /v1/bookings/{bookingId}/tickets` | signed ticket tokens once confirmed |
| `GET /v1/bookings/{bookingId}/cancellation-quote` | what cancelling would refund now |
| `POST /v1/bookings/{bookingId}/cancel` | cancel at the quoted amount (`Idempotency-Key`), answers 202 |
| `GET /internal/v1/bookings/{id}/notification-context` | Notification only: contact data and ticket tokens |

The [state diagram](../../README.md#3-money-the-checkout-saga) is in the main README.

## How a step survives a crash

```mermaid
sequenceDiagram
  participant A as Replica A
  participant DB as saga_state
  participant Seat
  participant B as Replica B

  A->>DB: claim the step with a lease
  A->>Seat: reserve (idempotent by bookingId)
  Note over A: crashes before recording the answer
  B->>DB: 5 s sweep claims it after the lease expires
  B->>Seat: reserve again, same answer
  B->>DB: apply the result under the row lock
```

A worker that lost its lease can write nothing: the lease owner is checked on every write.

## The sweeps (every 5 s on every replica)

| Sweep | Covers |
|---|---|
| saga | due steps: reserve, start payment, confirm, release. Claims up to 16 steps and runs them on 8 threads; a full batch is followed at once by the next pass, and scheduling a confirm step wakes the sweep after the commit. A step that waited more than half its lease for a thread is handed back unrun |
| deadlines | seat flag 45 s before the reservation ends, unknown-payment deadline, unpaid expiry, reserve deadline |
| missing events | asks Payment 60 s after a payment request with no outcome; re-drives a confirm older than 10 s |
| show cancelled | bookings of a show in `cancelled_show`: unpaid expires, paid is compensated, confirmed is cancelled at 100% with no fee (trigger `SHOW_CANCELLED`) |
| refund obligation | bookings owed a refund and untouched for 60 s: reads Payment and writes the request again if it has none |

## Decisions

**One machine, one writer.** Transitions are a pure table (`BookingMachine`) and only `BookingStore` writes `status`, with
optimistic locking on `version`. The table is tested cell by cell against the grid in
[RFC 0002](../../docs/rfcs/0002-booking-and-payment-saga.md).

**Uncertainty never compensates.** Only a definitive answer or a passed hard deadline moves a booking to failure. A confirm
that must be retried is retried without limit, because Seat may already have committed.

**Price and policy are snapshotted** on the booking. If Catalog is unreachable the booking is refused
(`503 PRICING_UNAVAILABLE`); if Payment is unreachable a policy copy up to 24 h old is used, else
`503 POLICY_UNAVAILABLE`.

**Tickets** are Ed25519-signed tokens computed on demand, never stored, logged or put in an event. One live ticket per
`(show, seat)` is enforced by a database index. Nothing scans them yet.

**Idempotent create.** `(user, Idempotency-Key)` is unique and the request body is hashed: the same key replays, a
different body is a 409.

## When it fails

A confirm that cannot succeed (ticket conflict, missing ownership versions, Seat rejecting the request) leaves the step
`STUCK` and alerted, with the booking in `CONFIRMING_SEATS`. Nothing is refunded automatically and there is no endpoint for
it; the manual steps are in RFC 0002 section 6.6.

## Configuration

`BOOKING_DB_URL`, `BOOKING_DB_PASSWORD` and the migration pair, `KAFKA_BROKERS`, `KEYCLOAK_ISSUER`, `KEYCLOAK_JWKS_URL`,
`TICKET_KEYS_JSON_B64` (required), `SEAT_BASE_URL`, `PAYMENT_BASE_URL`, `CATALOG_BASE_URL`. Saga sweep: `BOOKING_SAGA_THREADS` (8), `BOOKING_SAGA_BATCH` (16, at most 3 times the threads), `BOOKING_SAGA_WAKE` (true); `BOOKING_PAYMENT_BULKHEAD` (24). See
[application.yml](src/main/resources/application.yml). Health: `/actuator/health/readiness` (Postgres only).

## Test

```bash
mvn -B verify -pl services/booking -am    # from the repository root; integration tests need Docker
bash tools/checks/booking.sh              # against a running stack
make test-e2e                             # whole checkout on a throwaway stack
```
