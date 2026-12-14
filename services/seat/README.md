# Seat Service

[Back to the main README](../../README.md)

Who holds which seat, and who owns it. Go, on port `127.0.0.1:8090`. This is the contended path: every buyer of a hot show
arrives here at once.

```mermaid
flowchart TB
  C["Customer (JWT, admission token on hot shows)"] --> H["Hold API"]
  B["Booking (service token)"] --> R["Reserve, confirm, release"]
  H --> Lua["Lua scripts"]
  R --> Lua
  Lua --> Redis[("Redis: holds, generation, feed versions")]
  R --> PG[("Postgres: seat_booking, show_state, history, outbox")]
  H -. "show_state read, own small pool" .-> PG
  Gen["Generation manager"] --> PG
  Gen --> Redis
  Sweep["Expiry and repair sweeper"] --> PG
  Sweep --> Redis
  In["Consumers: catalog.events, booking.events"] --> PG
  PG --> Relay["Outbox relay"] --> K[("Kafka seat.events")]
  Redis -- "pub/sub" --> Feed["WebSocket feed"] --> C
```

## API

| Method and path | Caller | Purpose |
|---|---|---|
| `POST /v1/shows/{showId}/holds` | customer | hold up to 6 seats for 5 minutes (`Idempotency-Key`, `X-Admission-Token` on hot shows) |
| `POST /v1/shows/{showId}/holds/{holdId}/renew` | owner | one renewal |
| `DELETE /v1/shows/{showId}/holds/{holdId}` | owner | release |
| `GET /v1/shows/{showId}/seats` | customer | seat snapshot with `feedVersion` |
| `GET /v1/shows/{showId}/feed` | customer | live changes over WebSocket |
| `POST /internal/v1/reservations` | Booking | make a hold durable |
| `POST /internal/v1/reservations/{bookingId}/confirm` | Booking | `PENDING_PAYMENT` to `CONFIRMED` |
| `DELETE /internal/v1/reservations/{bookingId}` | Booking | conditional release |

Also `/healthz`, `/readyz`, `/metrics`.

## Two layers of ownership

| Layer | States | Authority | Lifetime |
|---|---|---|---|
| Redis hold | `HELD`, `RESERVING`, `RESERVED` | advisory | 5 min, about 10 s, reservation deadline |
| Postgres `seat_booking` | `PENDING_PAYMENT`, `CONFIRMED` | **final** | until release |

```mermaid
stateDiagram-v2
  [*] --> HELD : hold.lua
  HELD --> RESERVING : to_reserving.lua
  RESERVING --> RESERVED : rows committed
  RESERVING --> HELD : transient failure, original expiry kept
  RESERVING --> [*] : definitive failure
  HELD --> [*] : release or 5 min TTL
  RESERVED --> [*] : release or expiry
```

## Fencing

```mermaid
sequenceDiagram
  participant M as Generation manager
  participant R as Redis
  participant P as Postgres
  loop every 2 s on every replica
    M->>R: INFO server (run_id), GET sf:gen
    M->>P: read redis_generation
    alt run_id or value does not match
      M->>R: DEL sf:gen, holds fail closed at once
      M->>P: advisory lock, bump generation, store run_id
      M->>R: publish the new generation
    end
  end
```

The token of a hold is `(generation, counter)`. A hold made under an older generation can never be reserved.

## Decisions

**Validate everything, then write.** Lua cannot roll back, so `hold.lua` checks generation, layout, seat count,
duplicates, the one-hold-per-user rule and every seat key before its first write. A conflict returns the exact seats taken.

**Reserve before charging.** Rows exist before payment starts, so no one pays for a seat another insert can still win.

**Every mutation is conditional** on `(booking_id, ownership_version)`. There is no unconditional delete. Versions come
from one global sequence; a per-show counter would have serialised all reservations of a show.

**A failed reserve keeps the hold** when nothing was committed and the failure was transient, so a retry can succeed.

**The expiry sweeper skips bookings with an unknown payment** until a hard cap (15 minutes). It learns this from
`booking.events`, not by calling Booking.

**The live feed is only a display.** Each change has a per-show version; a gap or decrease makes the client fetch a new
snapshot. No booking decision reads the feed.

**Fail closed.** Redis down means holds answer 503. There is no Postgres-only path. Over 512 in-flight hold calls per show
per replica also answer 503 immediately, and each user is limited to 5 hold requests a second.

## When it fails

| Event | Outcome |
|---|---|
| Redis down | holds 503; existing reservations and confirms continue |
| Redis restarted, restored or failed over | generation bump, old holds dead |
| Crash between the two reserve steps | `RESERVING` keys expire; the user holds again |
| Crash after commit, before Redis is updated | rows exist; Redis is repaired from Postgres; a retry returns the same answer |
| Duplicate confirm | no-op success |
| Late release after the seat was resold | version mismatch, nothing changes |
| Kafka down | events wait in the outbox |

The full matrix with the test that proves each row is [RFC 0003](../../docs/rfcs/0003-failure-and-recovery.md); the design
is [RFC 0001](../../docs/rfcs/0001-seat-ownership-and-concurrency.md).

## Measured

In the 500-user checkout run, hold p99 was 170 ms against a 150 ms target (22 ms at 50 users), with no 5xx and no seat sold
twice. See [the report](../../loadtest/results/2026-12-13-checkout.md).

## Configuration

`SEAT_DB_URL`, `SEAT_MIGRATE_DB_URL`, `SEAT_RUN_MIGRATIONS`, `REDIS_ADDR`, `REDIS_PASSWORD`, `KAFKA_BROKERS`,
`KEYCLOAK_ISSUER`, `KEYCLOAK_JWKS_URL`, `ADMISSION_PUBLIC_KEY_B64`, `SEAT_RESERVATION_CALLERS`, pool sizes
(`SEAT_DB_MAX_CONNS`, `SEAT_DB_HOLD_MAX_CONNS`, `REDIS_POOL_SIZE`) and feed limits (`FEED_MAX_SOCKETS`,
`FEED_MAX_SOCKETS_PER_USER`, `FEED_ALLOWED_ORIGINS`). See [config.go](internal/config/config.go).

## Code and tests

| Path | Contents |
|---|---|
| `internal/redisgate/scripts` | hold, renew, release and reserve Lua scripts |
| `internal/generation` | fencing generation |
| `internal/hold`, `internal/reserve` | hold API; reserve, confirm, release, sweeper, recovery |
| `internal/feed`, `internal/inbox`, `internal/outbox` | live feed, consumers, relay |
| `cmd/seat-cli` | development seeding of a show |
| `migrations` | Postgres schema |

```bash
go test ./...          # in services/seat; add -race where a C compiler is available
make test-int          # integration tests against the running stack, from the root
bash tools/checks/seat.sh
```
