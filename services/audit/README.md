# Audit

[Back to the main README](../../README.md)

A record of every business event that shows whether it was edited afterwards. Go, port `127.0.0.1:8096`.

```mermaid
flowchart TB
  K[("booking, seat, payment, catalog events and admin actions")] --> Cons["Consumer (group audit-service)"]
  Cons -->|"one transaction"| Buf[("processed_event, audit_received")]
  Buf --> Chain[("audit_event: insert only")]
  Sweep["Gap sweeper"] --> Chain
  Chain --> CP["Checkpoint writer, every 5 min"] --> File["signed file on its own volume"]
  Ver["Verifier, at start and every 60 s"] --> Chain
  Ver --> File
  Admin["Admin (JWT, role admin)"] --> API["Query API"] --> Chain
  API -->|"AuditSearched row first"| Chain
  Cons -. "only unstorable messages" .-> DLQ[("audit-service.dlq")]
```

## The chain

One chain per `(producer, aggregateId)`: `event_hash = SHA-256(previous_hash + canonical_event)`. The canonical form sorts
keys and masks card and contact fields before anything is stored.

```mermaid
sequenceDiagram
  participant K as Kafka
  participant A as Audit
  participant DB as Postgres
  K->>A: event with aggregateSeq 3
  A->>DB: buffer it (2 has not arrived)
  K->>A: event with aggregateSeq 2
  A->>DB: append 2, then 3
  Note over A,DB: if 2 never came, after 60 s: append a GAP row, then 3
  K->>A: 2 arrives after its GAP
  A->>DB: append it as LATE
```

Row kinds: `EVENT`, `GAP`, `LATE`, `CONFLICT` (a second, different event for a used sequence number).

## API (role `admin`)

| Method and path | Purpose |
|---|---|
| `GET /admin/v1/audit/events` | search by exactly one of `bookingId`, `showId`, `userId`, `correlationId`, `customerOfBooking` |
| `GET /admin/v1/audit/bookings/{bookingId}/timeline` | what happened to one booking, at most 500 rows |
| `GET /admin/v1/audit/recent?by=booking\|show\|customer\|request` | recent activity, so no id has to be known |

`limit` is 50 by default and at most 200. Customer ids are always masked, and there is no unmask. Every request with a
valid token, refused ones included, is written to the trail; results are returned only after that row committed
(else 503).

## Decisions

**Per-aggregate chains, not one global chain.** Events of different aggregates have no true total order. The booking
timeline is assembled at query time.

**Retry, do not dead-letter.** Only a message that can never be stored is dead-lettered. A database blip makes the
partition wait; dead-lettering would have created a false gap.

**Insert-only role.** `audit_app` has `SELECT` and `INSERT` only, so writers of one chain are serialised with an advisory
lock instead of `SELECT ... FOR UPDATE`.

**Checkpoints outside the database**, signed with Ed25519, so rewriting a whole chain including its hashes is detected.

## What it does not detect

Rows added since the last checkpoint and rewritten together with their hashes; lines cut from the end of the checkpoint
file, or the file removed; a rollback of database and file together. Keeping checkpoints on separate write-once storage is
[deferred](../../docs/deferred-scope.md). `recorded_at` and the row id are not hashed.

## Operate

```bash
make audit-demo                            # edits one row by hand, the verifier reports it, the row is restored
docker compose -f deploy/compose/docker-compose.yml --profile core exec audit /audit -verify      # 0 clean, 1 breaks, 2 could not run
docker compose -f deploy/compose/docker-compose.yml --profile core exec audit /audit -checkpoint
```

Metrics on `/metrics` include `audit_chain_breaks`, `audit_pending_events` and `audit_events_appended_total`. Probes:
`/healthz`, `/readyz`.

## Configuration and tests

`AUDIT_DB_URL`, `AUDIT_MIGRATE_DB_URL`, `AUDIT_RUN_MIGRATIONS`, `KAFKA_BROKERS`, `KEYCLOAK_ISSUER`,
`KEYCLOAK_JWKS_URL`, `AUDIT_CHECKPOINT_KEY_B64`, `AUDIT_CHECKPOINT_FILE`, `AUDIT_GAP_TIMEOUT`, `AUDIT_VERIFY_INTERVAL`,
`AUDIT_CHECKPOINT_INTERVAL`, `GRAFANA_BASE_URL`. See [config.go](internal/config/config.go). A new signing key makes older
checkpoint lines unverifiable.

`internal/chain` (canonical form and hashing), `internal/store`, `internal/verify`, `internal/api`, `internal/consume`.

```bash
go test ./...                  # in services/audit
bash tools/checks/audit.sh     # against a running stack
```
