# Shared contract fixtures

[Back to the main README](../../README.md)

One set of HTTP examples for the two neighbours SeatFlow's Java services call. Stubs in module tests load them (`StubSeat`, `StubProvider`); `tests/e2e-checkout` (`ContractParityIT`) replays the same files against the real services and compares status, `code` and field names (D8).

| Folder | Contract | Source of truth |
|---|---|---|
| `seat/` | Seat internal reservation API | `services/seat/internal/reserve` (as built) |
| `provider/` | Ledger provider merchant API | RFC 0002 section 9.2; the provider is built to match these files |

## Format

```json
{ "name": "...",
  "request":  { "method": "...", "path": "...", "headers": {}, "body": {} },
  "response": { "status": 200, "headers": {}, "body": {} } }
```

- `name` equals the file name without `.json`.
- The string `"<any>"` matches any value (of any JSON type). In a response it stands for text the contract does not fix, such as provider error messages.
- `body` is `null` when there is no body.
- Header names are case-insensitive. Only headers that matter to the contract are listed.
- Fields listed as optional by the contract (`ledgerTransactionId`, `failureCode`) are left out when absent, not sent as `null`.
- Ids are fixed examples. A replay against a real service substitutes the ids, ownership versions, hold and fencing values it obtained.
- Several fixtures share one request and differ in the state of the service (for example `create-succeeded` and `create-failed`), so a stub is told which fixture to serve; it cannot choose by the request alone.

## Stubs

A stub does not serve a response blindly:

- `reservedUntil` is a fixed example time; the stub replaces it with a time in the future, or Booking treats the reservation as already over.
- The stub echoes the caller's `bookingId` and seat ids.

## State a replay has to arrange

Most answers follow from ordinary calls. The rest need the state below; a replay may set it with SQL. A fixture is never skipped silently: it is replayed, or it is on the stub-only list.

Stub-only (not replayed against the real service):

| Fixture | Why |
|---|---|
| `seat/reserve-internal` | an unexpected error cannot be produced on purpose |
| `seat/reserve-redis-unavailable` | with Redis down Seat settles on `GENERATION_RECOVERING` within seconds; this answer exists only in the short window before that |
| `provider/webhook-signature` | a test vector, not an HTTP exchange, and its secrets must never be configured; checked by Payment's `WebhookSignatureTest` |

Seat:

| Fixture | Needed state |
|---|---|
| `reserve-seat-conflict` | a Postgres row of another booking for a seat the caller still holds in Redis |
| `reserve-not-bookable` | the show is closed after the hold was taken |
| `reserve-version-mismatch` | `show_state.show_version` moves on after the hold was taken |
| `reserve-show-not-found` | a hold exists but the `show_state` row does not; an unknown `showId` alone answers `HOLD_INVALID` |
| `reserve-expired` | a replay of a reservation past `reservedUntil` that the sweeper has not removed yet |
| `reserve-in-progress` | lock the `show_state` row `FOR UPDATE` in psql, send a first reserve (it blocks, for at most 5 s), send the second, then release the lock |
| `reserve-db-unavailable` | `REVOKE SELECT ON seat.seat_booking FROM seat_app`, then grant it back. Do not stop Postgres: the generation check then fails and the answer becomes `GENERATION_RECOVERING` |
| `reserve-generation-recovering` | Redis stopped for a few seconds |

Provider:

| Fixture | Needed state |
|---|---|
| `create-failed` | a decline test card |
| `create-processing`, `refund-create`, `refund-replay` | a gateway scenario that leaves the card step unknown |
| `create-reference-tombstoned` | `resolve` the reference before creating |
| `resolve-tombstoned` | `resolve` a reference that has no payment |
| `resolve-failed` | a payment still `PROCESSING` whose capture was not applied |
| `retry-void-accepted`, `status-attention` | payment status `VOID_ESCALATED` (set by SQL; through ordinary calls it takes about an hour) |
| `refund-not-succeeded` | a payment that is not `SUCCEEDED` |
| `refund-retry`, `refund-status-failed` | a `FAILED` refund (card refund refused) |
| `refund-status-attention` | refund status `ESCALATED` (set by SQL) |
| `report-transactions` | two postings older than 5 s; younger rows are withheld. It asks for `limit=1` because `next` is present only when more rows follow; the cursor is base64url (no padding) of `<createdAt>\|<ledgerTransactionId>` of the last item |
| `webhook-redeliver` | the id of an existing webhook event |

## `provider/webhook-signature.json`

Not an HTTP exchange: a test vector for `X-Ledger-Signature: t=<t>,v1=<hex HMAC-SHA256(secret, t + "." + body)>`. `body` is the exact bytes to sign. The secrets are fixture values only and must never be configured anywhere.
