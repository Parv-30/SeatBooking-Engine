# Ledger (SeatFlow's payment provider)

[Back to the main README](../../README.md)

A fork of Ledger Platform V6, cut down to what SeatFlow uses. It plays the part of a payment
provider and bank ("Razorpay plus bank"): SeatFlow calls its public API with a secret key and
receives signed webhooks. No database, queue or topic is shared. All money is simulated.

## Architecture

```mermaid
flowchart LR
  Payment["SeatFlow Payment"] -- "API key" --> API["Merchant API /v1"]
  Browser["Browser"] -- "card number" --> Tok["public tokenize route"]
  subgraph provider["Provider network"]
    API --> Obj["Payment, refund and void state, recovery sweeps"]
    Obj --> Post["Posting: double-entry, zero-sum, refund cap"]
    Obj -- "authorize, capture, void, refund" --> Sim["gateway-simulator"]
    Tok --- Sim
    Post --> DB[("ledger Postgres")]
    Obj --> DB
    DB --> WH["Webhook dispatcher (SKIP LOCKED)"]
  end
  WH -- "signed webhook, retried" --> Payment
```

A card payment authorizes and captures at the simulator, then posts to the ledger:

```mermaid
sequenceDiagram
  participant M as Merchant
  participant L as ledger-service
  participant G as gateway-simulator
  M->>L: POST /v1/payments (Idempotency-Key, reference)
  L->>G: authorize, capture
  alt answered
    L->>L: post the charge, double entry
    L-->>M: succeeded
  else no definitive answer
    L-->>M: processing
    Note over L,G: a sweep repeats the call with the same key
  end
  L-->>M: signed webhook
```

Why it is shaped this way (from [RFC 0002](../../docs/rfcs/0002-booking-and-payment-saga.md)): a
separate provider forces SeatFlow to handle what a real one does (timeouts, unknown outcomes, lost
and repeated webhooks). Webhooks with retries replaced a planned Kafka bridge, and delivery uses
`SKIP LOCKED` polling so any number of replicas can send. A captured payment that cannot be posted is
voided, tracked and escalated. The failure suite that kills containers on purpose and checks the
money is recorded in [provider-failure-tests.md](../../docs/ledger/provider-failure-tests.md).

## What is kept

| Part | Contents |
|---|---|
| `ledger-service` | double-entry accounts, transactions, reversals, reconciliation, the merchant payments API and webhooks |
| `gateway-simulator` | card tokenization and charges ([its README](gateway-simulator/README.md)), and the upstream bank rail (deposits, withdrawals) |

The standalone Compose stack is these two services, their Postgres databases and RabbitMQ (used by
the legacy flows; SeatFlow's deployment turns those off). The Holds, FX and Transaction Processor
integrations stay in the code, switched off by `HOLDS_ENABLED`, `FX_ENABLED`,
`FX_TRANSFER_SWEEP_ENABLED` and `LEDGER_OUTBOX_ENABLED`.

## Merchant API and legacy API

| Variable | Default | Meaning |
|---|---|---|
| `LEDGER_MERCHANT_ENABLED` | `false` | serves the provider API under `/v1/**`, which requires `Authorization: Bearer sk_test_...` |
| `LEDGER_API_LEGACY_ENABLED` | `true` | `false` answers 404 on `/transactions`, `/accounts`, `/wallets`, `/transfers`, `/reconciliation` |
| `LEDGER_MERCHANT_SECRET_KEYS` | none | one or two keys, `sk_test_<keyId>_<64 hex>` |
| `LEDGER_WEBHOOK_SECRETS` | none | one or two webhook signing secrets |
| `LEDGER_WEBHOOK_URL` | none | where the merchant receives webhooks |

The last three are required when the merchant API is on. The legacy API has no real
authentication, so SeatFlow runs with it off (a start with both on logs a warning). The standalone
stack keeps the defaults.

### Payments

`POST /v1/payments`, `GET /v1/payments/{paymentId}`, `GET /v1/payments/by-reference/{reference}` and
`POST /v1/payments/by-reference/{reference}/resolve`; shapes in RFC 0002 section 9.2 and
`tests/contracts/provider`. Create and resolve need an `Idempotency-Key` of at most 255 characters.
`reference` is 1 to 255 of `A-Z a-z 0-9 . _ : -`, starting with a letter or digit; `amountMinor` is a
positive whole number of at most 10000000000; `currency` is `INR`; `metadata` is an object of text
values, at most 4 KB as JSON, and never holds customer data. A request that breaks these shapes or
repeats a JSON key is `400 INVALID_REQUEST`.

### Card payments

Create authorizes and captures at the card gateway and posts the charge, for up to about 5 seconds,
and answers with the payment as it then is. What is left over (`processing`) is finished by a sweep
that every replica runs each second. A gateway call that is not answered definitively is repeated
under the same key and never fails a payment; `resolve` settles it at the gateway and forces the
payment to an end (`processing` with the capture in doubt afterwards means a void is owed).

| Setting | Default |
|---|---|
| `LEDGER_GATEWAY_URL` | `http://localhost:8084` (the simulator's internal connector) |
| `LEDGER_GATEWAY_SERVICE_KEY` | none; the simulator's `SIM_SERVICE_KEY` |
| `LEDGER_GATEWAY_CONNECT_TIMEOUT_MS`, `LEDGER_GATEWAY_READ_TIMEOUT_MS` | 500, 3000 |
| `LEDGER_PROVIDER_SWEEP_ENABLED`, `LEDGER_PROVIDER_SWEEP_INTERVAL_MS` | true, 1000 |

Failure codes of a `failed` card payment: `DECLINED`, `INSUFFICIENT_FUNDS`, `INVALID_TOKEN`,
`CAPTURE_DEADLINE_PASSED`, `NEVER_CAPTURED` (ruled out by `resolve`) and `LEDGER_UNRECOVERABLE`
(ended by a void). Alerts (`seatflow_alert_total{code}`): `GATEWAY_REQUEST_REJECTED`,
`CAPTURED_AFTER_FAILED`, `CAPTURE_GIVEN_UP`, `LEDGER_KEY_CONFLICT`, `VOID_ESCALATED`.

### Voids

A captured payment that cannot be posted is voided by the same sweep and then `failed`; so is the
authorization left behind by a refused capture (the payment is `failed` already). A definitively
refused void is tried again under a new gateway key, an unanswered one under the same key, with a
back-off up to 5 minutes. After 20 tries the payment shows `attention: true` and a
`payment.attention` webhook is sent. For a payment that is still `processing`,
`POST /v1/payments/{paymentId}/retry-void {"mode":"VOID"|"REFUND"}` (`Idempotency-Key` required, not
replayed: `409 NOT_ESCALATED`) starts again; `REFUND` returns the money by a full card refund, with no
ledger posting. A left-over authorization of a `failed` payment has no API: after it is escalated the
sweep goes on trying about once an hour, and clears `attention` when it is released (a release made by
hand at the card gateway is noticed if made under a `{paymentId}:void:{n}` key).

### Refunds

`POST /v1/payments/{paymentId}/refunds {reference, amountMinor, metadata}`, `GET /v1/refunds/{id}`,
`GET /v1/refunds/by-reference/{reference}` and `POST /v1/refunds/{id}/retry`. Create and retry need
an `Idempotency-Key`; the shapes of `reference`, `amountMinor` and `metadata` are those of a payment.
Refunds are partial or full, of a `succeeded` payment only (`422 PAYMENT_NOT_SUCCEEDED`), and together
never exceed it (`422 REFUND_EXCEEDS_PAYMENT {remainingMinor}`). One refund per reference
(`409 REFERENCE_ALREADY_USED`).

The card network is asked first, then the refund is posted as the mirror of the payment's charge
(revenue to external clearing). An unanswered card call is repeated under the same key. A refused one
makes the refund `failed` and frees its amount; `retry` then uses a new gateway key. A refund that
cannot be posted, or got 20 tries with no result, shows `processing` with `attention: true`, keeps its
amount reserved and sends `refund.attention`; `retry` starts it again. `retry` of a `processing` or
`succeeded` refund changes nothing (`202`). Alerts: `REFUND_ESCALATED`, `CARD_REFUNDED_AFTER_FAILED`,
`LEDGER_KEY_CONFLICT`.

### Reports

`GET /v1/reports/transactions?after=<cursor>&limit=<1..500, default 200>` lists the merchant's ledger
postings, oldest first: `{items: [{ledgerTransactionId, type, reference, amountMinor, currency,
createdAt, objectId, paymentId}], next}`. `type` is `CHARGE` or `REFUND`, `objectId` the payment or
refund. Pass `next` back as `after`; the last page has no `next`. A posting appears once it is 5 seconds
old.

`GET /v1/reports/integrity?fresh=true|false` returns the last finished reconciliation run, or runs one
first with `fresh=true`: `{runId, finishedAt, status, entriesImbalanceCount, accountBalanceMismatchCount,
currencyMismatchCount, deadWebhookCount, overdueObjectCount}`. The first three counts cover the whole
ledger and are present only when `status` is `COMPLETED`; read `status` before the counts. The last two
are the merchant's own: webhooks in `DEAD`, and payments and refunds unfinished 30 minutes after they were
created. `404 NOT_FOUND` if no run has finished yet. A malformed parameter is `400 INVALID_REQUEST`.
Only one `fresh=true` run is in flight per instance: another caller meanwhile gets `429 RECONCILIATION_RUNNING`
at once (nothing is run or waited for, and no stale result is passed off as fresh); retry later.

### Webhooks

Results are posted to `LEDGER_WEBHOOK_URL` with `X-Ledger-Signature: t=<unix>,v1=<hex HMAC-SHA256(secret, t + "." + body)>`
(two `v1` values while two secrets are listed). Delivery is at least once and in no order; only a 2xx
acknowledges. Failures back off from 1 s to 5 min (less up to 25% jitter); after 24 hours the event is `DEAD`
(`seatflow_alert_total{code="WEBHOOK_DEAD"}`) until `POST /v1/webhook-events/{id}/redeliver`.
Every replica delivers. To rotate a secret, add the new one at the receiver first, then here, then
remove the old one on both sides.

### Rotating an API key

A new value needs a new key id. An id that is no longer listed is revoked for good, and a known id
with another value stops the start. In this order:

1. Add the new key here, next to the old one, and roll that list out to every replica.
2. Switch the merchant (SeatFlow Payment) to the new key.
3. Remove the old key here and roll out.

Finish one key-list rollout before starting the next, and never roll back past an added key: a
replica starting with an older list revokes the newer id. A start whose list has no active id
fails and revokes nothing; give it a key with a new id.

## Run

Inside SeatFlow, `make up-ledger` from the repository root starts it with the rest of the stack.
On its own, from Git Bash, in this directory:

```
make env up smoke-test
make down          # also deletes the data volumes
```

`make env` copies the placeholders in `.env.example` to `.env`; credentials are read from there
only. Host ports (all on 127.0.0.1) can be overridden with `LEDGER_HOST_PORT` (8090),
`GATEWAY_SIM_HOST_PORT` (8084), `SIM_PUBLIC_HOST_PORT` (8085, card tokenization),
`LEDGER_DB_HOST_PORT` (5433), `RABBITMQ_HOST_PORT` (5672) and
`RABBITMQ_UI_HOST_PORT` (15672). SeatFlow's Seat service also defaults to 8090.

Tests: `mvn -B verify` (needs Docker).
`bash check-no-literal-secrets.sh` fails if a credential is written into the repository.

## Not working yet

- The simulator's withdrawal flow relied on the removed Transaction Processor's events. The plan
  does not revive it; SeatFlow's deployment will switch the legacy flows off.
`BUG_REPORT.md` is the upstream audit of the previous version and still names removed parts.
Task numbers refer to `docs/plans/2026-12-07-booking-payment-ledger-part-b.md`.
