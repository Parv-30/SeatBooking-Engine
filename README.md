# SeatFlow

[![ci](https://github.com/Parv-30/SeatBooking-Engine/actions/workflows/ci.yml/badge.svg)](https://github.com/Parv-30/SeatBooking-Engine/actions/workflows/ci.yml)

A BookMyShow-style ticket booking backend built around one hard moment: thousands of people trying to buy the same few
hundred seats at once, while payments are slow, services crash and messages arrive twice or not at all.

Three promises shape every design decision:

1. **A seat is never sold twice.**
2. **A ticket exists only if the money really moved.**
3. **Money is never taken and then forgotten.** It ends as a ticket or as a refund, or an alert says why not yet.

Go runs the hot path, Java/Spring Boot runs the transactional services, and a separate Ledger service plays the part of
the payment provider and bank. Everything runs free on one 16 GB machine with Docker Compose.

---

## Contents

- [The problems, and how they are solved](#the-problems-and-how-they-are-solved)
- [Architecture](#architecture)
- [How a booking works](#how-a-booking-works)
- [Booking states](#booking-states)
- [When things go wrong](#when-things-go-wrong)
- [Refund policy](#refund-policy)
- [Audit trail](#audit-trail)
- [Observability](#observability)
- [API](#api)
- [What is built and what is not](#what-is-built-and-what-is-not)
- [Testing](#testing)
- [Running it](#running-it)
- [Repository layout](#repository-layout)

## The problems, and how they are solved

| Problem | What SeatFlow does |
|---|---|
| 10,000 people click the same seat | A single Redis Lua script holds all requested seats or none, and says which ones were taken. Redis only makes this fast. Postgres (`seat_booking`, primary key `(show_id, seat_id)`) has the final word. |
| Redis restarts or loses data, and old holds look valid | Every hold carries a fencing token `(generation, counter)`. A changed Redis `run_id` bumps the generation in Postgres, which voids all older holds. While Redis is down, holds fail closed. |
| The hold expires while the customer is paying | Seats are written to Postgres as `PENDING_PAYMENT` **before** any money moves. |
| A surge flattens the seat service | Hot shows go through a waiting room that admits users at a fixed rate with a signed, short-lived admission token. |
| A payment call times out | The outcome is `UNKNOWN`, never `FAILED`. The same idempotency key is retried and the provider is asked, so a retry cannot charge twice. |
| A webhook is forged, duplicated or lost | Webhooks are signed and deduplicated. A lost one is recovered by reading the posted record from the provider. |
| A service crashes halfway through | Saga steps live in the database with leases and retry times. Another replica picks them up. |
| An event is published but the database change rolled back, or the reverse | Transactional outbox: the change and the event commit together. Consumers record each `eventId` in the same transaction as their work. |
| A customer double-clicks "Book" or "Pay" | Booking and paying take an idempotency key. One booking, one payment. |

## Architecture

```mermaid
flowchart LR
  Browser["Browser: website (React)"] --> GW["Gateway (Java)"]
  GW --> WR["Waiting Room (Go)"]
  GW --> Seat["Seat (Go)"]
  GW --> Booking["Booking (Java)"]
  GW --> Catalog["Catalog (Java)"]
  Booking --> Catalog
  Catalog <--> Kafka
  Booking --> Seat
  Booking --> Payment["Payment (Java)"]
  Payment -- "API key" --> Ledger["Ledger: payment provider"]
  Ledger -- "signed webhook" --> Payment
  Browser -- "card number, tokenized" --> Ledger
  Seat <--> Kafka[("Kafka")]
  Booking <--> Kafka
  Payment <--> Kafka
  Kafka --> Notification["Notification (Java)"]
  Kafka --> Audit["Audit (Go)"]
  Notification --> Mail["MailHog"]
```

| Service | Language | Owns |
|---|---|---|
| Gateway | Java | the browser's single door: token check, routing, rate limit, correlation id, CORS |
| Catalog | Java | movies (TMDB), venues, shows, prices, public browse and search |
| Waiting Room | Go | the queue for hot shows and the admission tokens |
| Seat | Go | holds, fencing, seat ownership in Postgres, the live seat feed (WebSocket) |
| Booking | Java | the booking state machine, checkout and cancel sagas, signed tickets, recovery sweeps |
| Payment | Java | payments, refunds, the refund policy, the provider client and webhook receiver |
| Notification | Java | ticket and notice email |
| Audit | Go | hash-chained, insert-only record of every event, chain verifier, admin search |
| Ledger | Java | double-entry money records, card capture, refunds, webhooks |

Each service has its own database schema and database role and never reads another's tables. The Ledger has its own
Postgres and its own network: SeatFlow reaches it only through its public API, as it would a real provider. No SeatFlow
service ever sees a card number.

### Website

`web/site` is the customer site (React, TypeScript, Vite; desktop only). A visitor can browse and search films, create
an account or sign in on Keycloak's pages, wait in the queue of a high-demand show, pick seats on a map that changes
live as others hold them, pay with a test card that goes straight to the Ledger's card simulator, get one QR ticket per
seat, and cancel a booking with the refund shown first. Running it is described in [Running it](#running-it). There is
no admin console yet.

### Movie data

This product uses the TMDB API but is not endorsed or certified by TMDB.

Catalog imports movies from [TMDB](https://www.themoviedb.org) when `TMDB_API_KEY` (the "API Read Access Token") is set
in `deploy/compose/.env`. Without it the movies are made up, so everything runs without an account. Venues, screens and
shows are always generated (`make seed` does it at once). A website that shows this data must show the sentence above
and the TMDB logo. The site shows the sentence; the logo is not added yet.

## How a booking works

```mermaid
sequenceDiagram
  autonumber
  participant C as Customer
  participant S as Seat
  participant B as Booking
  participant P as Payment
  participant L as Ledger
  participant N as Notification

  C->>S: hold seats
  S-->>C: holdId and fencing token
  C->>B: create booking
  B->>S: reserve seats (durable, before any charge)
  C->>L: card details
  L-->>C: card token
  C->>B: pay with token
  B->>P: create payment
  P->>L: charge, idempotent per booking
  L-->>P: signed webhook, money posted
  P->>B: PaymentSettled (matched on reference, amount, currency, transaction)
  B->>S: confirm seats
  B->>B: CONFIRMED and tickets, in one transaction
  B->>N: BookingConfirmed
  N-->>C: email with one QR ticket per seat
```

A booking is confirmed only after the Ledger's **posted** transaction matches it. A successful create response, a
timeout or an unverified notification confirms nothing.

Tickets are Ed25519-signed and voided on cancellation. Door scanning is out of scope.

## Booking states

```mermaid
stateDiagram-v2
  [*] --> PENDING
  PENDING --> RESERVING_SEATS
  RESERVING_SEATS --> AWAITING_PAYMENT
  RESERVING_SEATS --> FAILED_SEATS_UNAVAILABLE
  AWAITING_PAYMENT --> CONFIRMING_SEATS : money posted
  AWAITING_PAYMENT --> PAYMENT_UNKNOWN : outcome unclear
  AWAITING_PAYMENT --> FAILED_PAYMENT : declined
  AWAITING_PAYMENT --> EXPIRED : never paid
  PAYMENT_UNKNOWN --> CONFIRMING_SEATS
  PAYMENT_UNKNOWN --> FAILED_PAYMENT
  PAYMENT_UNKNOWN --> COMPENSATING
  CONFIRMING_SEATS --> CONFIRMED
  CONFIRMING_SEATS --> COMPENSATING : reservation lost
  CONFIRMED --> CANCELLATION_PENDING : customer cancels
  CANCELLATION_PENDING --> CANCELLED : seats freed
  COMPENSATING --> REFUND_PENDING
  REFUND_PENDING --> REFUNDED
```

The diagram shows the main paths. The full transition grid, including every late and out-of-order event, is in
[RFC 0002](docs/rfcs/0002-booking-and-payment-saga.md), and the code is tested against that grid cell by cell. There is
deliberately no generic `FAILED` state.

## When things go wrong

| Failure | Result |
|---|---|
| Card declined | seats released, booking `FAILED_PAYMENT` |
| Payment outcome unknown | reconciled by idempotency key; after a hard cap the seats are released and any money that arrives later is refunded |
| Money arrives for a dead booking | automatic 100% refund |
| Seat reservation lost after payment | automatic 100% refund |
| Payment or seat event lost | a sweep asks the owning service and applies the answer |
| Refund request or event lost | a sweep finds bookings still owed a refund and sends the request again |
| Kafka down | events wait in the outbox and are delivered later |
| Database down | `503`, and consumers keep their place and retry |
| Mail server down | mail is retried without holding up anything else |

One case still needs a person: if seat confirmation stops permanently after payment, the booking stays in
`CONFIRMING_SEATS` and raises an alert. There is no endpoint for it; the manual steps are in RFC 0002, section 6.6.

## Refund policy

| Time before the show | Refund |
|---|---|
| more than 48 h | 90% |
| 12 h to 48 h | 75% |
| 4 h to 12 h | 50% |
| under 4 h, or started | not cancellable |

Exactly 48 h or 12 h gives 75%, exactly 4 h gives 50%. Money is whole paise and the refund is rounded down. The full
policy is copied onto each booking when it is made, so a later policy change never alters what a customer was promised.
Cancellation saves the decision, frees the seats at once, and runs the refund on its own: a slow refund never keeps a
seat off sale.

## Audit trail

Every event of every service lands in one trail that shows whether it was edited afterwards.

- One hash chain per `(producer, aggregate)`: `hash = SHA-256(previous hash + canonical event)`, appended in the
  producer's sequence order, not arrival order. A sequence number that never arrives becomes an explicit `GAP` row.
- The service's database role can only `SELECT` and `INSERT`.
- A verifier re-checks every chain each minute. The chain heads are signed (Ed25519) into a file outside the database.
- Admins search by booking, show, user or correlation id, or read a booking's timeline. Customer ids are always masked,
  and every search is itself recorded in the trail before any result is returned.

`make audit-demo` shows it: it edits one row by hand as the schema owner, the verifier reports the broken hash, and the
row is restored. What it does not catch (rows newer than the last signed checkpoint rewritten with their hashes, a
rollback of database and checkpoint file together) is listed in [project rules](docs/project-rules.md).

Hold events (`SeatHeld`, `SeatHoldReleased`) are best effort: under load Seat may drop them rather than slow the hold
path, and `seat_hold_events_lost_total` counts them.

One hot-show spike was run with the audit service on (1,000 virtual users, one 500-seat show, about 90 seconds, one laptop,
observability off): all 1,119 events Seat wrote reached the trail, with no `GAP` row, no lost hold event and nothing left
buffered. That is a small event volume (most requests lose the race and write nothing), so it says little about the audit
service under heavy load.

## Observability

`make up-obs` adds Prometheus, Grafana, Loki, Tempo and an OpenTelemetry Collector to the core stack. One trace id links
the request's spans, its log lines in every service and its audit rows.

Grafana (`127.0.0.1:3000`, user `admin`, password `GRAFANA_ADMIN_PASSWORD` in `.env`) has one dashboard,
**Seat contention** ([source](deploy/compose/obs/grafana/dashboards/seat-contention.json)): hold rate by outcome,
conflict ratio, hold p50/p95/p99 against the 150 ms target, double bookings prevented, connection pools, waiting room,
and business counts taken from the audit trail.

Three alerts, visible in Prometheus and Grafana (there is no Alertmanager, so nothing is sent anywhere):

| Alert | Fires when |
|---|---|
| `AuditChainBroken` | a chain does not verify, a gap or conflict was recorded, or nothing has been verified for 15 minutes |
| `DoubleBookingAttempt` | the database refused a second owner for a seat, which the Redis holds should make impossible |
| `StuckBookings` | a checkout step has been past its recovery deadline for 5 minutes |

The rules have promtool tests (`make test-alerts`), and each alert was also made to fire once on a running stack. If the
audit service itself is down, `AuditChainBroken` stays silent, because there is nothing to scrape. The stack needs about
1.2 GB more memory; do not run it during a load test.

## API

Customer endpoints need a Keycloak access token. Booking, payment, cancel and admin calls take an `Idempotency-Key` header.
The browser uses one address, the Gateway (`:8088`), which routes the catalog, seat, queue and booking paths and nothing
under `/internal`, `/admin` or `/v1/provider`. The ports below are the services themselves, for local checks.

**Seat** (`:8090`)

| Method and path | Purpose |
|---|---|
| `POST /v1/shows/{id}/holds` | hold up to 6 seats for 5 minutes |
| `POST /v1/shows/{id}/holds/{holdId}/renew`, `DELETE .../holds/{holdId}` | renew or release a hold |
| `GET /v1/shows/{id}/seats` | seat snapshot |
| `GET /v1/shows/{id}/feed` | live seat changes over WebSocket |

**Waiting Room** (`:8091`)

| Method and path | Purpose |
|---|---|
| `POST /v1/shows/{id}/queue` | join the queue |
| `GET`, `DELETE /v1/shows/{id}/queue/me` | check your place or leave |

**Booking** (`:8092`)

| Method and path | Purpose |
|---|---|
| `POST /v1/bookings` | create from a hold; prices are computed by the server |
| `GET /v1/bookings`, `GET /v1/bookings/{id}` | your bookings (anyone else's is a `404`) |
| `POST /v1/bookings/{id}/pay` | pay with a card token |
| `GET /v1/bookings/{id}/tickets` | signed ticket tokens, once confirmed |
| `GET /v1/bookings/{id}/cancellation-quote` | what a cancellation would refund now |
| `POST /v1/bookings/{id}/cancel` | cancel at the quoted amount |

**Audit** (`:8096`, role `admin`)

| Method and path | Purpose |
|---|---|
| `GET /admin/v1/audit/events` | search by one of `bookingId`, `showId`, `userId`, `correlationId` |
| `GET /admin/v1/audit/bookings/{id}/timeline` | everything that happened to one booking |

Internal endpoints (`/internal/**`) accept only service tokens, and the reservation, payment, notification-context and
lease-revocation routes only the one client that is meant to call them. `/admin/**` needs the `admin` role. Every service
validates tokens and ownership itself.

## What is built and what is not

| Part | State |
|---|---|
| Foundation: Compose, Kafka, Redis, Postgres, Keycloak, event schemas, CI | built |
| Seat Service and Waiting Room | built |
| Ledger as payment provider: merchant API, webhooks, capped refunds | built; its failure suite passes ([record](docs/ledger/provider-failure-tests.md)) |
| Payment | built |
| Booking: checkout, tickets, cancellation, recovery sweeps | built |
| Notification: ticket and notice email | built |
| Reconciliation of money against bookings and seats | built (`make reconcile MONEY=1`) |
| End-to-end and failure tests of the whole checkout | built (`make test-e2e`); run in CI on `main` |
| Audit service: hash-chained trail, signed checkpoints, admin search | built |
| Logs, traces, metrics, one dashboard and three alerts | built (`make up-obs`) |
| Load test of the whole checkout | run at 50 and 500 VUs ([results](loadtest/results/2026-12-13-checkout.md)) |
| Catalog: movie import, generated shows, browse and search, prices for Booking | built |
| Gateway | built |
| Customer website: sign-up, browse, queue, live seat map, card payment, tickets, bookings, cancel | built; book and cancel run in a browser against the real stack (`make web-e2e`) |
| Admin console | planned |
| Kubernetes and the final 10,000-user load test | planned |

**Load results** (one run each, the whole stack and k6 on one laptop;
[details](loadtest/results/2026-12-13-checkout.md)):

| 500-seat hot show | 50 users | 500 users |
|---|---|---|
| Confirmed bookings (seats sold) | 50 (76) | 376 (498); 124 users found no free seat |
| Hold p95 / p99 | 17 / 22 ms | 103 / **170 ms** (target 150 ms missed) |
| Pay to confirmed, p95 / p99 | 7.7 / 8.2 s | 39.8 / 40.4 s |
| 5xx | 0 | 0 |
| Seat and money reconciliation discrepancies | 0 | 0 |

Confirmation slows under load most likely because one Payment replica charges cards one at a time (about 6 per second
here).

**What has been measured, and what has not.** The checkout was run at 50 and 500 virtual users on one laptop: no seat
was sold twice and both reconciliations were clean, but hold p99 was 170 ms at 500 users, over the 150 ms target. A later
hold-and-reserve spike without payments (1,000 users, one run) had hold p99 at 120 ms and no server errors. The
headline target, zero double-bookings under a 10,000-user spike on one 500-seat show, has not been measured.

## Testing

- **Unit:** refund slab boundaries, every cell of the booking transition grid, payment and refund state machines, the
  seat Lua script, webhook signatures.
- **Integration:** real Postgres, Redis and Kafka through Testcontainers, including crashes between saga steps, lease
  takeover, duplicate and reordered events, and database and broker outages.
- **Provider failure suite:** kills Ledger containers on purpose and checks the money afterwards.
- **End to end:** checkout, cancellation, payment scenarios, crashes and contract replay on a throwaway Compose
  stack, followed by both reconciliations. The booking timeline of the audit service is read back, and the whole trail is
  verified after the checkout cases.
- **Contracts:** event schemas are checked for backward compatibility, and Go and Java read the same fixtures.
- **Website:** unit tests of the seat feed, checkout, queue and cancel logic, and two Playwright flows on the running
  stack: book two seats (checking the card number went only to the card service) and cancel until the refund arrives.

CI runs on every push to `main` and on pull requests: Go vet, race tests and govulncheck, Java `mvn verify`, the Ledger
build and secret check, the website's lint, typecheck, tests and build, schema compatibility, the alert rule tests,
Trivy over the repository and all ten images, and a smoke job that starts the stack in Compose and runs the browser
flows (sign-up, book, cancel). Pushes to `main` also run the end-to-end suite. OWASP dependency-check runs when the `NVD_API_KEY` secret is set.

Last full local run (2026-12-13, Windows, throwaway Compose projects), before the audit work, all passing:

| Check | Result |
|---|---|
| `mvn verify` (services and libraries) | 1,078 tests |
| `mvn verify` (Ledger) | 721 tests |
| `make test`, `make test-int`, `make lint` | pass |
| `make smoke`, `make smoke-ledger` | 193 and 22 checks |
| `make test-e2e` | 14 scenarios, 50 contract fixtures, 0 reconciliation discrepancies |
| Provider failure suite | 9 scenarios, 191 checks |

## Running it

**You need:** Docker with Compose v2, Git Bash, GNU Make, Go 1.26+, JDK 21, Maven 3.9+ and Node 22.22+.

The website, on `http://localhost:5173`:

```bash
make up-ledger     # the stack with the payment provider
make seed          # shows for the next 7 days
make web-env       # writes web/site/.env.local (the card simulator's publishable key)
make web-dev       # installs and starts the site
```

Sign in as `customer1` (password `DEV_USER_PASSWORD` in `.env`) or create an account. Creating an account needs the link
in the verification mail, which arrives in MailHog (`127.0.0.1:8025`), as do password resets, tickets and notices. Pay
with the test card `4111 1111 1111 1111`; `4000 0000 0000 0002` is declined. `make web-check` runs lint, typecheck, unit
tests and the build; `make web-e2e` runs the sign-up, book and cancel flows in a browser against the running stack. If something else already uses port 8080, set `KEYCLOAK_HOST_PORT` in `.env` before the first start; `make web-env`
passes it to the site.

### Real email

By default every mail stays in MailHog. To send ticket, verification and reset mails to real inboxes through Gmail (a
Gmail or Google Workspace account):

1. Turn on 2-Step Verification for the sending account and create an app password at
   `https://myaccount.google.com/apppasswords`.
2. Add to `deploy/compose/.env`, the password without the spaces Google shows:
   `GMAIL_ADDRESS=...` and `GMAIL_APP_PASSWORD=...`.
3. `make up-realmail`, then `make seed` and `make web-dev`.
4. `make up-ledger` switches back to MailHog. So does any other `make up*` or `make seed-dev-users` for Keycloak's mails.

Limits: the mailed links point to `localhost`, so they work only on the machine that runs the stack; Gmail allows roughly
500 recipients a day for a free account; a mistyped recipient bounces to the sending inbox later; the sending account's
Sent folder keeps the mails, ticket codes included. Targets that generate traffic (`smoke`, `web-e2e`, `test-int`,
`loadtest`) refuse to run while real mail is on. The automated checks cover the MailHog path only; they do not exercise delivery through
Gmail.

Everything else:

```bash
make up            # infrastructure and the services (builds the images)
make up-ledger     # the same plus the payment provider
make smoke         # infrastructure and service checks
make smoke-ledger  # provider checks
make up-obs        # core plus observability, tracing on
make smoke-obs     # scrapes, logs, traces, dashboard and alert rules
make audit-demo    # a hand-edited audit row gets caught
make test-alerts   # promtool tests of the three alerts
make test          # unit tests (add RACE= on Windows without a C compiler)
make test-int      # integration tests (pauses the services meanwhile)
make seed          # create missing shows now and send them to Seat again
make test-e2e      # end-to-end tests on a throwaway stack (project sf-e2e, about 8 GB)
make reconcile     # seat invariants; MONEY=1 for money against bookings
make down          # stop and keep data
make reset         # stop and delete all data
```

| What | Address |
|---|---|
| Website (`make web-dev`) | `localhost:5173` |
| Gateway | `127.0.0.1:8088` |
| Seat, Waiting Room | `127.0.0.1:8090`, `:8091` |
| Booking, Payment, Notification | `127.0.0.1:8092`, `:8093`, `:8094` |
| Audit admin API | `127.0.0.1:8096` |
| Catalog (browse and search, no login) | `127.0.0.1:8098` |
| Grafana, Prometheus (`make up-obs`) | `127.0.0.1:3000`, `:9090` |
| Keycloak (realm `seatflow`) | `localhost:8080` |
| Card tokenization (the only public provider route) | `127.0.0.1:8095` |
| Sent mail (MailHog) | `127.0.0.1:8025` |
| Postgres (db `seatflow`), Redis, Kafka | `localhost:5432`, `:6379`, `:9092` |

Notes:

- `make env` creates `deploy/compose/.env` and generates the dev secrets and signing keys. Never commit it. Run it once
  after pulling changes that add a secret.
- Dev users are `customer1`, `customer2`, `admin1` and `support1`, with passwords in `.env`.
- **Realm and database role changes need `make reset`**, which deletes all local data.
- Host ports can be changed with the `*_HOST_PORT` variables in `.env`.
- For a second stack beside the first, set `SEATFLOW_PROJECT`, `SEATFLOW_ENV_FILE` and `SEATFLOW_COMPOSE_OVERRIDE`. The
  override must also change the image tags and the Redis and Kafka host ports.
- Idle memory for the core profile was about 1.8 GiB when measured; container limits add up to about 5 GiB.
- Load testing uses the separate `docker-compose.loadtest.yml` override; see [loadtest/README.md](loadtest/README.md).
- `make schema-compat` checks event schemas before a pull request. The envelope contract is
  `libs/events/schema/envelope.v1.json`.

## Repository layout

```
services/   gateway, booking, payment, notification, catalog (Java), seat, waiting-room, audit (Go), ledger (payment provider)
web/        site (customer website, React), admin (placeholder), DESIGN.md
libs/       events (schemas and Go/Java bindings), platform (outbox, inbox, security, logging)
deploy/     Docker Compose, observability configuration
tools/      smoke checks, key generation, reconciliation, audit tamper demo
loadtest/   k6 scripts and invariant checks
tests/      shared HTTP contract fixtures, end-to-end module
docs/       design spec, RFCs, plans, deferred scope
```

Start with the [design spec](docs/design/2026-12-06-booking-engine-design.md), then the RFCs:
[seat ownership and concurrency](docs/rfcs/0001-seat-ownership-and-concurrency.md),
[booking and payment saga](docs/rfcs/0002-booking-and-payment-saga.md),
[failure and recovery](docs/rfcs/0003-failure-and-recovery.md).

Deliberately left out: real payments, cloud deployment, multi-region, partial cancellation and a service mesh. Items
postponed rather than dropped are listed in [docs/deferred-scope.md](docs/deferred-scope.md).
