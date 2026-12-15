# Failure (chaos) tests

[Back to the main README](../../README.md)

`make test-chaos` kills things on purpose and checks the claims of project-rules.md sections 3 and 4 and of RFC 0001, 0002 and 0003.
It runs only on its own throwaway Compose project (`sf-chaos`, env file `.tmp/chaos.env`, override
`deploy/compose/docker-compose.chaos.yml`, host ports 3xxxx, image tags `sf-chaos/*:chaos`). The driver and the Java helper
both refuse any other project name, so the developer's `seatflow` stack is never touched.

```
make test-chaos                      # one pass of all three scenarios
make test-chaos CHAOS_PASSES=3       # three passes, each on a freshly wiped stack
make test-chaos ONLY=redis           # redis | kafka | crash
```

Needs Docker with about 8 GB, Maven and Go (for `make env`, reconcile). Real mail stays off (`make mail-guard` runs first).
The stack is left running afterwards; remove it with
`docker compose -p sf-chaos down -v` (use the same `-f` files) or run the suite again, which wipes it first.

## How it runs

`run.sh`: per pass, wipe the project, `make up-ledger`, then per scenario run the Java test (`mvn -Pchaos`, class in
`src/test/java`), then the cross-system checks: `/audit -verify`, `make reconcile` (seats, Redis against Postgres) and
`make reconcile MONEY=1` (K1-K10). A scenario passes only if its own claims and all three checks pass.

The Java side (`Chaos` = stack handle, `Traffic` = background customers, `Invariants` = SQL checks) kills with
`docker compose kill` (SIGKILL), freezes a stage with a row lock Seat's transaction waits on or `docker pause` on the
provider, so no kill depends on timing luck. Containers the tests kill have `restart: "no"` in the override: the test
decides when they return. Background customers retry like a browser would (same idempotency keys), so a journey that
ends badly after a crash is a finding.

## What is killed and asserted

| Scenario | Killed | Claims |
|---|---|---|
| `RedisChaosIT` (twice: restart with its AOF data, restart with the volume wiped) | `redis`, with a payment in flight and 60 journeys running | holds answer 503 and create nothing while down; existing PENDING_PAYMENT/CONFIRMED rows unchanged; a booking paying when Redis died and one paid during the outage both CONFIRM; after the return the generation is bumped, a pre-crash hold can never become a reservation, new holds work, owned seats stay refused (409 `SEAT_ALREADY_HELD`) even with Redis empty; every journey ends CONFIRMED, FAILED_SEATS_UNAVAILABLE or was refused 503 |
| `KafkaChaosIT` | `kafka`: SIGKILL under traffic, later a graceful stop, 90 journeys | outbox backlog grows during the outage and drains to 0 after; every journey CONFIRMED; one ticket per seat, one payment, no saga event published twice; every topic holds at least as many messages as published outbox rows (duplicates are reported, consumers absorb them); every event is in Audit, no GAP/LATE/CONFLICT |
| `CrashChaosIT` | `booking` (during create, reserving, payment settling, confirming), `payment` (mid-charge, down while paying), `seat` (reserving, confirming), then each of the three twice under traffic | no booking left transient; one booking per idempotency key, one payment, one provider charge, one ticket per seat, each saga event once; no seat sold twice or leaked; a payment that settled while Booking was down confirms after the restart |

Everything after the Java claims is the shared invariant set (`Invariants.all`): no leaked seat rows, CONFIRMED bookings have all
seats CONFIRMED, one live ticket per seat, a SETTLED payment, no STUCK saga, no audit GAP.

## Measured (Windows laptop, Docker 8 GB, three consecutive green passes, 2026-12-15)

| Part | Time |
|---|---|
| Stack up (images cached; a cold image build takes about 5.5 min) | 103 to 124 s |
| `RedisChaosIT` (both variants) | 101 to 110 s (checks add about 9 s) |
| `KafkaChaosIT` | 109 to 117 s |
| `CrashChaosIT` (11 cases) | 545 to 551 s |
| One whole pass | about 915 s (15 min) |
| `CHAOS_PASSES=3` | 2744 s (46 min) |

Reconcile (seats and K1-K10) and `/audit -verify` were clean after every scenario of every pass (27 checks).
Seen once in nine runs: Kafka's `seat.events` held 18 more messages than outbox rows (the relay re-published after the
SIGKILL); the consumers absorbed them and no business invariant moved.

## Not covered, and known limits

- Duplicate delivery is never induced on purpose; duplicates were observed only by chance (above).
- No crash is placed in the provider webhook window, and no refund path (cancel, compensation) is killed.
- Redis-kept variant, known limit (Seat, availability only, no safety impact): a user whose reservation straddled the crash can
  hold nothing on that show until the stale `uhold` key's TTL (about 5 to 10 min) runs out, because the hold script refuses on
  the key alone (`ACTIVE_HOLD_EXISTS`). The test only reports it (`FINDING-PROBE`); its owned-seat probes use users that hold
  nothing on the show.
- The Redis traffic starts about 4 s before the kill, so most of its 60 journeys meet the outage at the hold (HOLD_503=52, CONFIRMED=8).
  The in-flight states are covered by the arranged fixtures (paying, reserved, held), not by the traffic.
- Seat is killed only twice under traffic and only at the reserve and confirm freezes; the Kafka test kills only the one broker.
