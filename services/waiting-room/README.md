# Waiting Room

[Back to the main README](../../README.md)

Turns a surge on a hot show into a steady flow. Go, on port `127.0.0.1:8091`. All state is in Redis.

```mermaid
sequenceDiagram
  participant C as Customer
  participant W as Waiting Room
  participant R as Redis
  participant S as Seat

  C->>W: join the queue
  W->>R: join.lua, FIFO by Redis time
  loop until admitted
    C->>W: poll my position (also the heartbeat)
  end
  W->>R: scheduler admits a batch (admit.lua, leader only)
  W-->>C: signed admission token
  C->>S: hold seats with the token
  S->>S: verify signature, user, show, expiry
  S->>R: check the revoked key
```

## API

| Method and path | Caller | Purpose |
|---|---|---|
| `POST /v1/shows/{showId}/queue` | customer | join |
| `GET /v1/shows/{showId}/queue/me` | customer | position, or the admission token |
| `DELETE /v1/shows/{showId}/queue/me` | customer | leave |
| `DELETE /internal/v1/shows/{showId}/leases/{userId}` | service | revoke a lease (no service calls it yet) |

Also `/healthz`, `/readyz`, `/metrics`.

## Decisions

**The order is the server's.** The position comes from the Redis clock, strictly increasing, one entry per user per show.
No client value affects it.

**One scheduler leader per show, fenced inside the script.** Any number of replicas run the scheduler. Leadership is
checked in the same Lua script that removes users from the queue and writes their leases, so a deposed leader can admit
nobody and nobody is lost between the two steps.

**A lease, not a ticket for one try.** The admission token is valid about 10 minutes and can be used again, so a failed
hold or a retry does not send the user back. It is bound to user and show, so it cannot be passed to another account.

**Only this service can sign.** It holds the Ed25519 private key; Seat has the public key only.

**No burst after a stall.** The admission budget is capped at one second of admissions, and unused budget is dropped when
the queue runs dry.

## Defaults

| Setting | Default |
|---|---|
| `ADMIT_PER_SEC` | 50 per show |
| `ADMISSION_TTL` | 10 min |
| `HEARTBEAT_TTL` | 15 s; a silent entry is removed |
| `REJOIN_COOLDOWN` | 10 s |
| `QUEUE_MAX_AGE` | 2 h |
| `QUEUE_MAX_LEN` | 500,000 per show |
| `JOIN_RATE_PER_SEC` | 2 per user (fixed window, so up to twice that across a boundary) |

Also `REDIS_ADDR`, `REDIS_PASSWORD`, `KEYCLOAK_ISSUER`, `KEYCLOAK_JWKS_URL`, `ADMISSION_PRIVATE_KEY_B64`,
`WAITING_ROOM_REVOKE_CALLERS`. See [config.go](internal/config/config.go).

## Code and tests

`internal/queue` (queue and Lua scripts), `internal/admit` (scheduler), `internal/api`. The token format is in
[libs/platform/admission](../../libs/platform/admission/admission.go).

```bash
go test ./...                                   # in services/waiting-room
make loadtest SCRIPT=waiting-room.js VUS=50     # admission rate and FIFO check, see loadtest/README.md
bash tools/checks/waiting-room.sh
```

The website shows this as the [waiting room page](../../web/site/README.md). The load test has not been run at the
10,000-user target.
