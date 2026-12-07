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

## Test cards

Any future expiry and any 3 or 4 digit CVC. The scenarios take effect once charges are built
(Part B Tasks 4 and 5); tokenization already records them.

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
