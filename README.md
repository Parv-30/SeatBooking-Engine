# SeatFlow

High-contention movie/event booking platform. Design: `docs/design/2026-12-06-booking-engine-design.md`.
Project rules for contributors and agents: `docs/project-rules.md`.

## Prerequisites

Docker (with Compose v2), Git Bash, GNU Make, Go 1.23+, JDK 21, Maven 3.9+, Node 20+ (used by check scripts).

## Quickstart

```bash
make up            # Postgres, Redis, Kafka (+topics), Keycloak (+dev users)
make smoke         # infrastructure checks
make test          # Go and Java unit tests (use RACE= if no C compiler on Windows)
make down          # stop, keep data
make reset         # stop and delete all data
```

Local endpoints: Postgres `localhost:5432` (db `seatflow`), Redis `localhost:6379`, Kafka `localhost:9092`,
Keycloak `http://localhost:8080` (realm `seatflow`). Dev users `customer1`, `admin1`, `support1`; passwords come from
`deploy/compose/.env` (copied from `.env.example` by `make env`; never commit `.env`).
Host ports can be overridden in `.env` (`POSTGRES_HOST_PORT`, `KEYCLOAK_HOST_PORT`).

Memory (core profile, measured with `docker stats --no-stream`, idle after a clean `make up`): Keycloak 579 MiB,
Kafka 321 MiB, Postgres 53 MiB, Redis 4 MiB; about 957 MiB combined.

## Layout

See `docs/project-rules.md` section 6. The `obs` and `ledger` Compose profiles arrive in sub-projects 4 and 3.

## Event contract

`libs/events/schema/envelope.v1.json` is the contract. Go and Java bindings are tested against the same fixtures in
`libs/events/fixtures`. Run `make schema-compat` before opening a PR; backward-incompatible changes need a new schema version.
