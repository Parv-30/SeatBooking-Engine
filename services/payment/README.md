# Payment

[Back to the main README](../../README.md)

SeatFlow's side of the money: payments, refunds, the refund policy, the client of the payment provider and its webhook
receiver. Java 21 and Spring Boot, port `127.0.0.1:8093`.

```mermaid
flowchart TB
  Booking["Booking"] -- "create payment, read policy" --> API["Internal API"]
  K[("booking.events")] --> Cons["Consumer: refunds, closed bookings"]
  API --> Store["PaymentMachine, RefundMachine and their stores"]
  Cons --> Store
  W["Charge worker and refund worker, 1 s tick, leases"] --> Store
  W -- "API key" --> Ledger["Ledger"]
  Ledger -- "signed webhook" --> Hook["/v1/provider/webhooks"]
  Hook --> Match["Matcher: reference, payment id, transaction id, amount, currency"]
  Match --> Store
  Store --> PG[("payment, refund, refund_policy, booking_flag, outbox")]
  PG --> Out[("payment.events, admin.actions")]
  Admin["Admin console"] --> AdminAPI["/admin/v1"] --> Store
```

## Payment states

```mermaid
stateDiagram-v2
  [*] --> INITIATED
  INITIATED --> CAPTURE_PENDING
  INITIATED --> FAILED : closed or too late
  CAPTURE_PENDING --> CAPTURED
  CAPTURE_PENDING --> UNKNOWN : timeout or unexpected answer
  CAPTURE_PENDING --> SETTLED : matched posting
  CAPTURE_PENDING --> FAILED : no money moved
  UNKNOWN --> CAPTURED
  UNKNOWN --> SETTLED
  UNKNOWN --> FAILED
  CAPTURED --> SETTLED
  FAILED --> SETTLED : late money, refunded in full
```

## Refund states

```mermaid
stateDiagram-v2
  [*] --> REQUESTED
  REQUESTED --> PENDING
  PENDING --> UNKNOWN
  UNKNOWN --> PENDING : resend, same key
  PENDING --> SETTLED
  UNKNOWN --> SETTLED
  PENDING --> FAILED_ESCALATED : permanent answer or 20 answered attempts
  FAILED_ESCALATED --> PENDING : admin retry
  FAILED_ESCALATED --> SETTLED
```

The diagrams show the main paths; every transition is in
[RFC 0002](../../docs/rfcs/0002-booking-and-payment-saga.md), section 5.

## API

| Method and path | Caller |
|---|---|
| `POST /internal/v1/payments`, `GET /internal/v1/payments/by-booking/{bookingId}` | Booking |
| `GET /internal/v1/refund-policies/active` | Booking |
| `POST /v1/provider/webhooks` | the Ledger (signature, no JWT) |
| `GET /admin/v1/refunds`, `GET /admin/v1/refunds/escalated` | admin |
| `POST /admin/v1/refunds/{id}/retry`, `POST /admin/v1/payments/{id}/retry-void` | admin, sign-in under 5 min old for retries |
| `GET /admin/v1/payments/by-booking/{id}` | admin: SeatFlow's record beside the Ledger's |
| `GET /admin/v1/refund-policies/active`, `POST /admin/v1/refund-policies` | admin, sign-in under 5 min old to publish |

## Decisions

**A booking is confirmed only from a matched posted record.** It arrives by signed webhook, or, if that is lost, through
the authenticated status query. Both end in one code path.

**UNKNOWN is not FAILED.** Anything outside the closed list of "no money moved" answers is unknown. The charge is queried
and resent with the same idempotency key; after the pay-by time it is resolved at the provider so it cannot capture later.

**No network call inside a transaction.** Workers claim rows with a lease (`SKIP LOCKED`), call the provider, then apply the
answer under the row lock.

**Refunds are capped.** Payment reserves the amount under the payment row lock and the Ledger enforces the same cap
atomically. Amounts are recomputed here, not trusted from the event.

**One refund per booking**, so duplicate requests are harmless.

**Admin reads are audited** (`AdminViewed`) before they are answered. The money view asks the provider only until the first
answer that is not clean, and reports that side as unavailable instead of guessing.

## Charge worker

The worker claims due payments with a lease and charges them on a bounded pool (`PAYMENT_WORKER_THREADS`, default 8;
`PAYMENT_WORKER_BATCH`, default 16, at most 3 times the threads). The pool is capped at the provider bulkhead
(`max-concurrent-calls` 16) minus 2, so a refused call can never turn an unsent charge into an `UNKNOWN` payment. The
lease, the idempotency key and the `UNKNOWN` reconciliation are the same as before; on shutdown, rows not yet started get
their lease back. A full batch is followed at once by the next pass.

The first load run (500 users, one thread, about 6 captures a second) took 25 s median from payment row to captured.
In the rerun it takes 0.7 s at 500 users; at 1,000 users and in a burst it is 14 to 15 s, with provider calls of 0.2 to
0.4 s each. Whether the thread count or the Ledger's latency is then the limit was not isolated. See
[the 2026-12-15 report](../../loadtest/results/2026-12-15-after-fixes.md).

## Configuration

`PAYMENT_DB_URL` and passwords, `KAFKA_BROKERS`, Keycloak URLs, `PROVIDER_BASE_URL`, `PROVIDER_API_KEY` (the service does
not start without both), `PROVIDER_WEBHOOK_SECRETS`. See [application.yml](src/main/resources/application.yml).

## Test

```bash
mvn -B verify -pl services/payment -am    # from the repository root; integration tests need Docker
make up-ledger && bash tools/checks/payment.sh
make reconcile MONEY=1                    # money and booking invariants K1-K10
```
