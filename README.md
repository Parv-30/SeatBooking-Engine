# SeatFlow

High-contention movie/event booking platform. Design: `docs/design/2026-12-06-booking-engine-design.md`.
Project rules for contributors and agents: `docs/project-rules.md`.

## Prerequisites

Docker (with Compose v2), Git Bash, GNU Make, Go 1.26+, JDK 21, Maven 3.9+, Node 20+ (used by check scripts).

## Quickstart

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
`http://127.0.0.1:8094` (skeletons: only `/actuator/health` so far). Dev users `customer1`, `customer2`, `admin1`, `support1`; passwords come from
`deploy/compose/.env` (copied from `.env.example` by `make env`, which also generates the admission key pair; never commit `.env`).
Each Java service has its own Keycloak client (`seatflow-booking`, `seatflow-payment`, `seatflow-notification`; role
`service`, client credentials only) with its secret in `.env` (`make env` adds missing ones); `seatflow-svc` is for smoke
checks and tests.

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
