# SeatFlow

[![ci](https://github.com/Parv-30/SeatBooking-Engine/actions/workflows/ci.yml/badge.svg)](https://github.com/Parv-30/SeatBooking-Engine/actions/workflows/ci.yml)

A BookMyShow-style movie and event ticket booking backend, built to show production-grade design under extreme
contention: no seat is ever sold twice, a ticket exists only if the money really moved, and every business action is
auditable. It runs entirely free and locally (Docker Compose, 16 GB machine).

## What it demonstrates

- **Correctness under contention.** Redis Lua holds are an optimisation; Postgres (`seat_booking`, primary key
  `(show_id, seat_id)`) is the final authority. Fencing tokens, a two-stage reserve handoff and conditional release keep
  the system correct through restarts, Redis loss and retries. Target: zero double-bookings under a 10,000-user k6 spike
  on one 500-seat show, checked by a reconciliation job.
- **Money through a real provider boundary.** Payments go to a separate Ledger service (a fork of the author's Ledger
  Platform, acting as "Razorpay + bank"): API key in, signed webhook out, its own database. A booking is confirmed only
  after the Ledger's posted transaction matches it. Refunds follow a time-based slab policy and can never exceed the payment.
- **Event-driven with sagas.** Transactional outbox, idempotent inbox consumers, Kafka, checkout and cancel sagas with
  recovery sweeps and an explicit `UNKNOWN` (uncertain) state that is never treated as `FAILED`.
- **Auditability.** Hash-chained, append-only audit trail with signed checkpoints; `traceId` links audit records to logs
  and traces.

## Architecture

```
Browser -> Gateway (Java) -> Catalog (Java) | Waiting Room (Go) | Seat (Go) | Booking (Java) | Payment (Java)
Kafka <- every service publishes through a transactional outbox -> Audit (Go), Notification (Java)
Ledger (separate payment provider, own Postgres and network): Payment -> API, Ledger -> signed webhook
```

Go for the hot path (Seat, Waiting Room, Audit), Java/Spring Boot for transactional services. Details:
`docs/design/2026-12-06-booking-engine-design.md` (design), `docs/rfcs/` (seat ownership, booking and payment
saga, failure and recovery), `docs/project-rules.md` (rules and invariants).

## Status

| Area | State |
|---|---|
| Foundation (Compose, Kafka, Redis, Postgres, Keycloak, event envelope, CI) | done |
| Seat Service and Waiting Room (Go) | done; the large k6 load run is still to do |
| Ledger payment provider (merchant API, webhooks, refunds, failure tests) | done; provider failure suite passes (`docs/ledger/provider-failure-tests.md`) |
| Payment service (create payment, Ledger client and worker, signed webhooks, matching and settlement, refunds, admin retries) | done and tested against a stub of the Ledger; the first run against the real Ledger in Compose is CI's smoke job |
| Booking (state machine, checkout and cancel sagas) and Notification (tickets) | in progress: checkout confirms seats and issues tickets, customer cancel refunds by slab, tested against stubs of Seat and Payment; Notification mails tickets (QR) and notices, tested with MailHog against a stub of Booking |
| Audit, Catalog and TMDB seeding, customer site, admin console, Kubernetes and the final load test | planned |

## Tests and CI

GitHub Actions runs on every push to `main` and on pull requests: Go vet, gofmt, race tests and govulncheck per module;
Java `mvn -B verify` with Testcontainers; the Ledger's own build and secret check; schema compatibility; Trivy over the
repository and all seven images; OWASP dependency-check; and a Compose smoke job that starts the stack with the ledger
profile and runs the infrastructure, service and provider checks plus the integration tests.

Locally: `make lint`, `make test`, `make test-int`, `make smoke`, `make smoke-ledger`. The provider failure suite
(`make -C services/ledger failure-test`, about 16 minutes) kills containers on purpose and uses its own Compose project.

## Running locally

### Prerequisites

Docker (with Compose v2), Git Bash, GNU Make, Go 1.26+, JDK 21, Maven 3.9+, Node 20+ (used by check scripts).

### Quickstart

```bash
make up            # Postgres, Redis, Kafka (+topics), Keycloak (+dev users) and the five services (images are built)
make smoke         # infrastructure and service checks (incl. admission token accepted/revoked across services)
make test          # Go and Java unit tests (use RACE= if no C compiler on Windows)
make test-int      # Go integration tests against the running stack (pauses the service containers meanwhile, then restarts them), then the Java tests
make up-ledger     # core plus the payment provider (ledger profile)
make smoke-ledger  # payment provider checks (after make up-ledger)
make down          # stop, keep data
make reset         # stop and delete all data
```

Local endpoints: Postgres `localhost:5432` (db `seatflow`), Redis `localhost:6379`, Kafka `localhost:9092`,
Keycloak `http://localhost:8080` (realm `seatflow`), Seat Service `http://127.0.0.1:8090`, Waiting Room
`http://127.0.0.1:8091`, Booking `http://127.0.0.1:8092`, Payment `http://127.0.0.1:8093`, Notification
`http://127.0.0.1:8094` (Payment serves `/internal/v1/payments`, `/internal/v1/refund-policies/active`, the signed `/v1/provider/webhooks` and `/admin/**`; Booking serves `POST|GET /v1/bookings` and `POST /v1/bookings/{id}/pay`, payment and seat events confirm the seats and issue tickets (`GET /v1/bookings/{id}/tickets`), deadline, missing-event and refund obligation sweeps cover lost events and timeouts, the owner cancels with `GET /v1/bookings/{id}/cancellation-quote` and `POST /v1/bookings/{id}/cancel`; Notification has no business API: it consumes booking and refund events and mails the ticket QR codes and notices, readable in MailHog at `http://127.0.0.1:8025`). Dev users `customer1`, `customer2`, `admin1`, `support1`; passwords come from
`deploy/compose/.env` (copied from `.env.example` by `make env`, which also generates the admission key pair and the ticket signing key; never commit `.env`).
Each Java service has its own Keycloak client (`seatflow-booking`, `seatflow-payment`, `seatflow-notification`; role
`service`, client credentials only) with its secret in `.env` (`make env` adds missing ones); `seatflow-svc` is for smoke
checks and tests.
Payment gets `PROVIDER_BASE_URL` (`http://ledger-service:8080`), `PROVIDER_API_KEY` and `PROVIDER_WEBHOOK_SECRETS` from Compose (`make env`
generates the key and the webhook secret together with the Ledger's `LEDGER_MERCHANT_SECRET_KEYS` / `LEDGER_WEBHOOK_SECRETS`). With the
core profile alone Payment still starts, but its provider calls fail as unavailable until `make up-ledger`; `tools/checks/payment.sh`
does the provider round trip (decline test card, no money moves) and so needs the ledger profile.

**Realm changes need `make reset`:** Keycloak imports the realm only into an empty database, so after pulling a change to
`deploy/compose/keycloak/realm/` run `make reset && make up` (this deletes all local data).

Host ports can be overridden in `.env` (`POSTGRES_HOST_PORT`, `KEYCLOAK_HOST_PORT`, `SEAT_HOST_PORT`, `WAITING_ROOM_HOST_PORT`,
`BOOKING_HOST_PORT`, `PAYMENT_HOST_PORT`, `NOTIFICATION_HOST_PORT`).

Payment provider (`make up-ledger`): the only provider port on the host is the card simulator's public connector,
`http://127.0.0.1:8095` (`SIM_PUBLIC_HOST_PORT`), which tokenizes cards with the publishable key and serves nothing else.
`ledger-service` has no host port; Payment reaches it on the `provider-edge` network. `make env` generates the Ledger's random
dev secrets in `.env`; an `.env` from before the ledger profile needs one `make env` before any `make down|ps|logs`.

A second stack beside the default one (for example to test a branch): `tools/lib.sh` honours `SEATFLOW_ENV_FILE`,
`SEATFLOW_PROJECT` and `SEATFLOW_COMPOSE_OVERRIDE` (an extra Compose file), so `tools/checks/*.sh` can run against it. The Compose
file hard-codes the `seatflow/<service>:dev` image tags and the Redis (6379) and Kafka (9092) host ports, so the override must
change those too (`image:` per service, `ports: !override` for redis and kafka); the other host ports have `*_HOST_PORT` variables.

Container healthchecks use the binary itself (`/seat -healthcheck`, `/waiting-room -healthcheck`): the distroless images
have no shell or curl. The Java images (booking, payment, notification) use `wget` on `/actuator/health/readiness`.

Load testing: `deploy/compose/docker-compose.loadtest.yml` is an override (never part of `core`) that points Seat and Waiting Room
at a static JWKS served from `loadtest/.generated/jwks.json` (gitignored; written by the token minter added with the load-test
work), sets `SEAT_DEV_SEED=1` and raises `HOLD_CONCURRENCY_PER_SHOW`.

Memory (core profile, measured with `docker stats --no-stream`, idle after `make up`, tests and smoke on existing
volumes): Keycloak 557 MiB, Kafka 532 MiB, Booking 222 MiB, Payment 208 MiB, Notification 199 MiB, Postgres 125 MiB,
Redis 14 MiB, Seat 12 MiB, Waiting Room 7 MiB; about 1.8 GiB combined. The container limits add up to about 5.1 GiB
(stop and look if core ever exceeds 6 GB).

## Layout

See `docs/project-rules.md` section 6. The `obs` Compose profile arrives in sub-project 4; the `ledger` profile is described above.

## Event contract

`libs/events/schema/envelope.v1.json` is the contract. Go and Java bindings are tested against the same fixtures in
`libs/events/fixtures`. Run `make schema-compat` before opening a PR; backward-incompatible changes need a new schema version.
