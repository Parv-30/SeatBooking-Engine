# Shared contract fixtures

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

## Seat states a replay has to arrange

Most answers follow from ordinary calls. These do not:

| Fixture | Needed state |
|---|---|
| `reserve-seat-conflict` | a Postgres row of another booking for a seat the caller still holds in Redis |
| `reserve-not-bookable` | the show is closed after the hold was taken |
| `reserve-show-not-found` | a hold exists but the `show_state` row does not; an unknown `showId` alone answers `HOLD_INVALID` |
| `reserve-expired` | a replay of a reservation past `reservedUntil` that the sweeper has not removed yet |
| `reserve-in-progress` | a second reserve while the first is still running |
| `reserve-db-unavailable` | Seat's Postgres unreachable |

## `provider/webhook-signature.json`

Not an HTTP exchange: a test vector for `X-Ledger-Signature: t=<t>,v1=<hex HMAC-SHA256(secret, t + "." + body)>`. `body` is the exact bytes to sign. The secrets are fixture values only and must never be configured anywhere.
