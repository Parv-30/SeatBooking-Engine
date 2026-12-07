# Gateway simulator

The card network and bank rail of SeatFlow's payment provider. It is a test double: use published
test card numbers only, never a real card.

## Two connectors

| Connector | Port | Serves |
|---|---|---|
| public | `SIM_PUBLIC_PORT` (8085, `-1` = none) | `POST /v1/card-tokens` and its preflight; everything else is 404 |
| internal | `server.port` (8084) | everything; `/v1/**` also needs `X-Sim-Service-Key` |

On the public port the path must be written exactly as `/v1/card-tokens` (no dot segments, `;`
parameters or percent-encoding). The one request Tomcat answers without asking the application is
`OPTIONS *` (200 with an `Allow` header).

Only the public port is meant to be reachable by browsers. The browser sends the card there
directly, so no SeatFlow service sees a card number.

## Tokenize

```
POST /v1/card-tokens
Authorization: Bearer pk_test_...
Content-Type: application/json

{"number":"4111111111111111","expiryMonth":12,"expiryYear":2030,"cvc":"123"}
```

`201 {"token":"tok_<32 hex>","last4":"1111","brand":"VISA","expiresAt":"..."}`. A token is single
use and lasts 15 minutes. Errors are `{"code","message"}`:

| Status | Code | When |
|---|---|---|
| 401 | `BAD_KEY` | missing or unknown publishable key |
| 413 | `BODY_TOO_LARGE` | body over 2 KB |
| 422 | `INVALID_CARD` | bad number, expiry, CVC or JSON, a query string, or a content type other than JSON |
| 429 | `RATE_LIMITED` | per client address: 30 a minute, burst 10 |

An origin that is not listed in `SIM_CORS_ALLOWED_ORIGINS` is answered 403. Behind Docker every
host client has the same address and so shares one rate-limit bucket.

## Charges (internal port)

All calls need `X-Sim-Service-Key`. Every mutating call needs
`Idempotency-Key: {objectId}:{operation}:{attemptNo}` (`objectId`: letters, digits, `-`, `_`).

| Call | Operation in the key | Success (200) | Refusals |
|---|---|---|---|
| `POST /v1/charges` `{token, amountMinor, currency, captureBy}` | `authorize` | `{chargeId, status:"AUTHORIZED"}` | 422 `INVALID_TOKEN` |
| `POST /v1/charges/{id}/capture` | `capture` | `{chargeId, status:"CAPTURED"}` | 409 `CAPTURE_DEADLINE_PASSED`, `NOT_AUTHORIZED` |
| `POST /v1/charges/{id}/void` | `void` | `{chargeId, status:"VOIDED"}` | 409 `NOT_VOIDABLE` |
| `POST /v1/charges/{id}/refunds` `{amountMinor}` | `refund`, `void-refund` | `{chargeId, refundedMinor}` (total so far) | 409 `REFUND_EXCEEDS_CHARGE`, `NOT_CAPTURED` |
| `GET /v1/operations/by-key/{key}` | any | `{key, status, httpStatus, response}` | 404 `NOT_FOUND` |
| `POST /v1/operations/by-key/{key}/resolve` | any | same shape | |

`status` is `SUCCEEDED`, `REFUSED` or `TOMBSTONED`.

- A repeated key gets its first answer again, before any token, deadline or state check.
- `{objectId}:{operation}` succeeds at most once: a later attempt number after a success gets that
  success again. A refused attempt may be followed by the next number.
- The same key (or operation) with another charge or amount is 409 `IDEMPOTENCY_CONFLICT`.
- `capture`, `void` and `void-refund` keys must carry the object id the charge was authorized under
  (422 `KEY_MISMATCH`). A `refund` key carries the refund's own id.
- `resolve` reports the success of any attempt of the operation first, then this key's own
  refusal, which covers that attempt only.
- `resolve` of an operation that never succeeded and has no row for this key tombstones
  `{objectId}:{operation}`: every attempt of it is then 409 `KEY_TOMBSTONED`.
- A timeout or 5xx says nothing about the outcome. A 404 from the `GET` is not final either (the
  request may still be on its way); `resolve` settles it.
- Requests refused as malformed (400, 404, 422 `KEY_MISMATCH` or `INVALID_REQUEST`, 409
  `IDEMPOTENCY_CONFLICT`) are not recorded under the key.

## Test cards

Any future expiry and any 3 or 4 digit CVC. The scenarios are not applied yet (Part B Task 5);
tokens and charges already record them, so every charge currently succeeds.

| Number | Behaviour |
|---|---|
| `4111111111111111` | success |
| `4000000000000002` | declined |
| `4000000000009995` | insufficient funds |
| `4000000000000119` | capture times out, but is applied |
| `4000000000000127` | capture times out and is not applied |
| `4000000000000259` | void answers 500 and is not applied |
| `4000000000000267` | refund declined |
| `4000000000000341` | capture outcome unknown, then success |

## Settings

| Variable | Default | Meaning |
|---|---|---|
| `SIM_SERVICE_KEY` | none, required | key for the internal card routes |
| `SIM_PUBLISHABLE_KEYS` | none, required | comma list of `pk_test_` keys |
| `SIM_CORS_ALLOWED_ORIGINS` | empty (no origin) | comma list; wildcards are refused |
| `SIM_TOKENIZE_PER_MINUTE`, `SIM_TOKENIZE_BURST` | 30, 10 | rate limit |
| `SIM_CARD_ENABLED` | true | the whole card surface |
| `SIM_LEGACY_ENABLED` | true | deposits, withdrawals and their RabbitMQ parts; `false` needs no broker |

## Card data

The number and CVC are never stored, logged or echoed. `application.yml` keeps the Tomcat log
categories quiet because they print raw requests; do not lower them, and do not enable an access
log with query strings. `NoPanInLogsTest` runs with everything else at TRACE.
