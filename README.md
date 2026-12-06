# SeatFlow

High-contention movie/event booking platform. Design: `docs/design/2026-12-06-booking-engine-design.md`.
Project rules for contributors and agents: `docs/project-rules.md`.

## Prerequisites

Docker (with Compose v2), Git Bash, GNU Make, Go 1.25+, JDK 21, Maven 3.9+, Node 20+ (used by check scripts).

## Quickstart

```bash
make up            # Postgres, Redis, Kafka (+topics), Keycloak (+dev users), Seat and Waiting Room (images are built)
make smoke         # infrastructure, Seat and Waiting Room checks (incl. admission token accepted/revoked across services)
make test          # Go and Java unit tests (use RACE= if no C compiler on Windows)
make test-int      # Go integration tests against the running stack (pauses seat and waiting-room meanwhile, then restarts them)
make down          # stop, keep data
make reset         # stop and delete all data
```

Local endpoints: Postgres `localhost:5432` (db `seatflow`), Redis `localhost:6379`, Kafka `localhost:9092`,
Keycloak `http://localhost:8080` (realm `seatflow`), Seat Service `http://127.0.0.1:8090`, Waiting Room
`http://127.0.0.1:8091`. Dev users `customer1`, `customer2`, `admin1`, `support1`; passwords come from
`deploy/compose/.env` (copied from `.env.example` by `make env`, which also generates the admission key pair; never commit `.env`).
Host ports can be overridden in `.env` (`POSTGRES_HOST_PORT`, `KEYCLOAK_HOST_PORT`, `SEAT_HOST_PORT`, `WAITING_ROOM_HOST_PORT`).

Container healthchecks use the binary itself (`/seat -healthcheck`, `/waiting-room -healthcheck`): the distroless images
have no shell or curl.

Load testing: `deploy/compose/docker-compose.loadtest.yml` is an override (never part of `core`) that points Seat and Waiting Room
at a static JWKS served from `loadtest/.generated/jwks.json` (gitignored; written by the token minter added with the load-test
work), sets `SEAT_DEV_SEED=1` and raises `HOLD_CONCURRENCY_PER_SHOW`.

Memory (core profile, measured with `docker stats --no-stream`, idle after a clean `make up`): Keycloak 594 MiB,
Kafka 333 MiB, Postgres 60 MiB, Redis 5 MiB, Seat 7 MiB, Waiting Room 3 MiB; about 1.0 GiB combined
(budget for core: 3.5 GB).

## Layout

See `docs/project-rules.md` section 6. The `obs` and `ledger` Compose profiles arrive in sub-projects 4 and 3.

## Event contract

`libs/events/schema/envelope.v1.json` is the contract. Go and Java bindings are tested against the same fixtures in
`libs/events/fixtures`. Run `make schema-compat` before opening a PR; backward-incompatible changes need a new schema version.
