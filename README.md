# SeatFlow

[![ci](https://github.com/Parv-30/SeatBooking-Engine/actions/workflows/ci.yml/badge.svg)](https://github.com/Parv-30/SeatBooking-Engine/actions/workflows/ci.yml)

A BookMyShow-style movie ticket platform, built around one hard moment: many people trying to buy the same few hundred
seats at once, while payments are slow, services crash and messages arrive twice or not at all.

Three promises shape every design decision:

1. **A seat is never sold twice.**
2. **A ticket exists only if the money really moved.**
3. **Money is never taken and then forgotten.** It ends as a ticket or as a refund, or an alert says why not yet.

This is a portfolio project that runs on one laptop with Docker Compose. Payments are simulated by a payment provider
that is part of this repository; no real money is involved, and it is not deployed anywhere.

## At a glance

| | |
|---|---|
| Services | 8 SeatFlow services plus a separate payment provider: Go for the contended path, Java/Spring Boot for transactions |
| Stack | Go 1.26, Java 21, Spring Boot 4.1, Spring Cloud Gateway, PostgreSQL 16, Redis 7.4, Kafka 3.8 (KRaft), Keycloak 26, React 19, TypeScript, Docker Compose |
| Concurrency | all-or-nothing seat holds in one Redis Lua script, generation fencing, Postgres primary key as the final authority |
| Money | idempotent card charges, signed webhooks, confirmation only from a matched ledger posting, capped refunds, money reconciliation |
| Events | transactional outbox for publishers, inbox deduplication for consumers, JSON Schema contracts, per-group dead-letter topics |
| Audit | append-only, hash-chained trail with signed checkpoints and a verifier |
| Web | customer site with a live seat map, and a separate admin console |
| Observability | OpenTelemetry traces, Prometheus metrics, Loki logs, one Grafana dashboard, three tested alerts |

**Measured so far** (one laptop running the whole stack and the load generator, one run each,
[full report](loadtest/results/2026-12-15-after-fixes.md)):

| Card checkout on one 500-seat show | 500 users, first run (12-13) | 500 users, after fixes | 1,000-user burst, after fixes |
|---|---|---|---|
| Seats sold twice, money discrepancies, 5xx | 0 | 0 | 0 |
| Hold p99 (target under 150 ms) | **170 ms, missed** | 18.6 ms | **1.07 s, missed** |
| Pay to confirmed, median | 28.2 s | 1.6 s | 18.7 s |

**10,000 concurrent users on one hot show** (seat holds, 2026-12-15, [full report](loadtest/results/2026-12-15-final-load-tests.md)):
the run finished with **0 server errors and 0 discrepancies, no seat sold twice**. Latency is high (hold p99 9.7 s),
and the evidence points at the single laptop running the load generator and the whole stack together, not at the
services: throughput stayed flat at about 1,100 requests a second from 1,000 users upward with the CPU at 93-100%, and
Seat's own timing had 99% of holds under 150 ms at 5,000 users. See [Results](#results) for the numbers and what was not
isolated.

**Services:** [Gateway](services/gateway/README.md) ·
[Catalog](services/catalog/README.md) ·
[Waiting Room](services/waiting-room/README.md) ·
[Seat](services/seat/README.md) ·
[Booking](services/booking/README.md) ·
[Payment](services/payment/README.md) ·
[Notification](services/notification/README.md) ·
[Audit](services/audit/README.md) ·
[Ledger (payment provider)](services/ledger/README.md)

**Also:** [website](web/site/README.md) · [admin console](web/site/admin/README.md) · [shared libraries](libs/README.md) ·
[load tests](loadtest/README.md) · [contract fixtures](tests/contracts/README.md)

---

## Contents

- [Architecture](#architecture)
- [Tech stack and why](#tech-stack-and-why)
- [Design decisions](#design-decisions)
  - [Seats: holds, fencing and ownership](#1-seats-holds-fencing-and-ownership)
  - [Surges: the waiting room](#2-surges-the-waiting-room)
  - [Money: the checkout saga](#3-money-the-checkout-saga)
  - [Cancellation and refunds](#4-cancellation-and-refunds)
  - [Events: outbox and inbox](#5-events-outbox-and-inbox)
  - [Audit trail](#6-audit-trail)
  - [Security](#7-security)
  - [Observability](#8-observability)
- [When things go wrong](#when-things-go-wrong)
- [Results](#results)
- [What is built and what is not](#what-is-built-and-what-is-not)
- [Running it](#running-it)
- [Repository layout and documents](#repository-layout-and-documents)

## Architecture

```mermaid
flowchart TB
  subgraph browser["Browser"]
    Site["Customer site (React)"]
    Admin["Admin console (React)"]
  end

  GW["Gateway: token check, routing, rate limit"]
  Site --> GW
  Admin --> GW
  Site -. "sign in (PKCE)" .-> KC["Keycloak"]
  Admin -. "sign in (PKCE)" .-> KC

  subgraph hot["Contended path (Go)"]
    WR["Waiting Room"]
    Seat["Seat"]
  end
  subgraph tx["Transactions (Java)"]
    Catalog
    Booking
    Payment
    Notification
  end
  Audit["Audit (Go)"]

  GW --> WR
  GW --> Seat
  GW --> Catalog
  GW --> Booking
  GW -- "admin routes" --> Payment
  GW -- "admin routes" --> Audit
  GW -- "admin routes" --> Catalog

  Booking -- "price lookup" --> Catalog
  Booking -- "reserve, confirm, release" --> Seat
  Booking -- "create payment, read status" --> Payment

  subgraph provider["Separate network, own database"]
    Ledger["Ledger service"]
    Sim["Card gateway simulator"]
  end
  Payment -- "HTTPS with API key" --> Ledger
  Ledger -- "signed webhook" --> Payment
  Ledger --> Sim
  Site -- "card number, direct" --> Sim

  WR --> Redis[("Redis")]
  Seat --> Redis
  GW --> Redis
  Seat <--> K[("Kafka")]
  Booking <--> K
  Payment <--> K
  Catalog --> K
  K --> Notification
  K --> Audit
  Notification --> Mail["MailHog or Gmail"]
```

All SeatFlow services share one PostgreSQL container, each with its own schema and database role, and none reads another's
tables. That is a memory compromise for one laptop, not a shared database. The Ledger has its own PostgreSQL and its own
network, and SeatFlow reaches it only through its public API, as it would a real provider. The browser sends the card
number straight to the card simulator, so no SeatFlow service ever sees it.

| Service | Language | Owns |
|---|---|---|
| [Gateway](services/gateway/README.md) | Java | the browser's single door: token check, routing, rate limit, correlation id, CORS |
| [Catalog](services/catalog/README.md) | Java | movies (TMDB), venues, shows, prices, public browse and search, admin add-show and cancel-show |
| [Waiting Room](services/waiting-room/README.md) | Go | the queue for hot shows and the signed admission tokens |
| [Seat](services/seat/README.md) | Go | holds, fencing, seat ownership in Postgres, the live seat feed |
| [Booking](services/booking/README.md) | Java | booking state machine, checkout and cancel sagas, signed tickets, recovery sweeps |
| [Payment](services/payment/README.md) | Java | payments, refunds, refund policy, provider client and webhook receiver |
| [Notification](services/notification/README.md) | Java | ticket and notice email |
| [Audit](services/audit/README.md) | Go | hash-chained record of every event, verifier, admin search |
| [Ledger](services/ledger/README.md) | Java | double-entry money records, card capture, refunds, webhooks |

## Tech stack and why

| Choice | Why |
|---|---|
| Go for Seat, Waiting Room and Audit | these sit on the contended path or consume every event; they are latency sensitive and small in memory (Seat peaked at 36 MiB in the 500-user run) |
| Java/Spring Boot for Catalog, Booking, Payment, Notification, Gateway | transactional services with state machines; Resilience4j for circuit breakers and bulkheads |
| PostgreSQL as the authority | durable, and a primary key is the simplest proof that a seat has one owner |
| Redis as the front gate | fast enough to turn away most contenders, but not durable enough to be trusted |
| Kafka in KRaft mode | events between services; ordering is never used as a lock or as business order |
| Keycloak (OIDC with PKCE) | sign-up, sign-in, roles and service tokens without writing password handling |
| Docker Compose | everything runs free on a 16 GB machine; Kubernetes was dropped to keep the project finishable |
| TMDB for film data | real titles and posters, cached locally; made-up films are used without a key |

This product uses the TMDB API but is not endorsed or certified by TMDB.

## Design decisions

Each part states the problem, what was chosen, what was not, and what happens when it fails. The authority is the
[design spec](docs/design/2026-12-06-booking-engine-design.md) and the RFCs listed
[at the end](#repository-layout-and-documents).

### 1. Seats: holds, fencing and ownership

**Problem.** Thousands of buyers want the same seats. Redis is fast but can lose data. Postgres is durable but too slow to
referee every racer. A customer must never be charged for a seat someone else can still win.

**Choice.** Two layers with a strict order of authority.

- A **hold** is one Lua script in Redis. It validates everything first (seats exist, no duplicates, at most 6, one active
  hold per user and show, all seats free) and only then writes, because Lua does not roll back. Holds last 5 minutes.
- **Ownership** is a row in `seat_booking`, primary key `(show_id, seat_id)`. The row is inserted as `PENDING_PAYMENT`
  **before any money moves** and becomes `CONFIRMED` after payment.
- **Fencing:** every hold carries `(generation, counter)`. The generation is a row in Postgres tied to the Redis `run_id`.
  A restart, restore or failover changes the `run_id`, the generation is bumped, and every older hold is void.

```mermaid
sequenceDiagram
  autonumber
  participant C as Customer
  participant S as Seat
  participant R as Redis
  participant P as Postgres
  participant B as Booking

  C->>S: hold seats A1 and A2
  S->>R: hold.lua, all seats or none
  R-->>S: ok, fencing token
  S-->>C: holdId, generation, counter
  C->>B: create booking
  B->>S: reserve the held seats
  S->>R: HELD to RESERVING
  S->>P: check generation and show version, insert PENDING_PAYMENT rows, outbox event
  P-->>S: committed, or unique violation
  S->>R: RESERVING to RESERVED
  S-->>B: ownership versions and deadline
```

**Rejected.** A Postgres fallback that skips Redis when Redis is down (correctness is preferred to availability, so holds
answer 503). Trying to prove that a restarted Redis kept its data (the generation is bumped whenever continuity cannot be
proven). A per-show sequence for ownership versions (it would force every reservation of one show to queue on one row; a
global sequence does not). Kafka ordering as a lock.

**When it fails.** A crash between the Redis and Postgres steps leaves a `RESERVING` key that expires after about 10
seconds. A release is always conditional on `(booking_id, ownership_version)`, so a late or duplicated cancel cannot free
a seat that now belongs to another booking. More in the [Seat README](services/seat/README.md) and
[RFC 0001](docs/rfcs/0001-seat-ownership-and-concurrency.md).

### 2. Surges: the waiting room

**Problem.** A hot show can receive far more requests than the seat service should serve.

**Choice.** Hot shows need an **admission token**. Users join a Redis sorted set (first in, first out, ordered by the Redis
clock), a scheduler admits a fixed number per second (50 by default), and each admitted user gets an Ed25519-signed lease
of about 10 minutes, bound to that user and show. Seat holds only the public key.

**Rejected.** Single-use tokens: the lease can be used for repeated hold attempts, so a failed hold or a network retry
never locks a user out. Any client-controlled priority.

**When it fails.** Scheduler leadership is checked inside the same Lua script that admits, so a deposed replica can admit
nobody. Abandoned queue entries expire on a heartbeat. See the [Waiting Room README](services/waiting-room/README.md).

### 3. Money: the checkout saga

**Problem.** A payment can time out, a webhook can be lost, forged or repeated, and any service can crash between two
steps.

**Choice.** A saga driven by the ledger's confirmation. Booking keeps the state machine and the saga steps in its own
database; steps run under leases, so another replica resumes them.

```mermaid
sequenceDiagram
  autonumber
  participant C as Customer
  participant B as Booking
  participant S as Seat
  participant P as Payment
  participant L as Ledger
  participant N as Notification

  C->>B: create booking (Idempotency-Key)
  B->>S: reserve seats, durable
  C->>L: card details go to the card simulator
  L-->>C: card token
  C->>B: pay with the token
  B->>P: create payment
  P->>L: charge, idempotent per booking
  L-->>P: signed webhook, money posted
  P->>P: match reference, amount, currency, transaction id
  P-->>B: PaymentSettled (Kafka)
  B->>S: confirm seats
  B->>B: CONFIRMED and signed tickets, one transaction
  B-->>N: BookingConfirmed (Kafka)
  N-->>C: email with one QR ticket per seat
```

**Booking states** (main paths; the full grid including late and out-of-order events is in
[RFC 0002](docs/rfcs/0002-booking-and-payment-saga.md) and tested cell by cell):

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

There is deliberately no generic `FAILED` state, and `UNKNOWN` (outcome uncertain) is always distinct from `FAILED`
(definitely no money moved).

**Rejected.** Confirming on a successful create response, a timeout or an unverified notification: only a matched, posted
ledger record confirms. A shared database, queue or Kafka topic between SeatFlow and the Ledger: the provider is used only
through its API key and signed webhooks. Retrying a timed-out charge as a new payment: the same idempotency key is reused.
Reserving seats after payment: the rows are inserted first.

**When it fails.** A lost webhook is replaced by reading the posted record through the authenticated status query. A
posted record with a wrong amount never confirms; exactly what was taken is refunded. Money that arrives for a dead
booking, or a reservation lost after payment, causes an automatic 100% refund.

### 4. Cancellation and refunds

| Time before the show | Refund |
|---|---|
| more than 48 h | 90% |
| 12 h to 48 h | 75% |
| 4 h to 12 h | 50% |
| under 4 h, or started | not cancellable |

Exactly 48 h or 12 h gives 75%, exactly 4 h gives 50%. Money is whole paise and the refund is rounded down. The full
policy is copied onto each booking when it is made, so a later policy change never alters what was promised.

```mermaid
sequenceDiagram
  autonumber
  participant C as Customer
  participant B as Booking
  participant S as Seat
  participant P as Payment
  participant L as Ledger

  C->>B: cancellation quote
  B-->>C: refund and fee, from the stored policy
  C->>B: cancel, expecting that refund
  B->>B: CANCELLATION_PENDING, tickets void, refund requested (one transaction)
  B->>S: release seats, conditional
  S-->>B: released
  B->>B: CANCELLED, seats are on sale again
  B-->>P: RefundRequested (Kafka)
  P->>L: refund to the card, key refund:bookingId
  L-->>P: signed webhook
  P-->>B: RefundSettled (Kafka)
```

**A cancelled show.** An admin can cancel a show until it starts. Catalog publishes `ShowCancelled`; Seat refuses new holds and
reserves, and Booking moves each live booking of that show down a path that already exists: an unpaid one expires, a
paid-but-unconfirmed one is compensated, a confirmed one is cancelled with a decision of 100% and no fee. The refund is the
ordinary one (key `refund:{bookingId}`). A customer who had already cancelled on the slabs keeps that decision.

**Choice and rejected.** "Save, then free": the decision is committed, the seat is released at once, and the refund runs as
its own tracked state machine. Making the release wait for the refund was rejected, because a stuck refund would keep a
seat off sale.

**When it fails.** A refund that cannot finish is escalated and listed for an admin. A sweep finds bookings still owed a
refund and sends the request again; one refund per booking means asking twice never pays twice. Total refunds can never
exceed the payment, checked in Payment and atomically in the Ledger.

### 5. Events: outbox and inbox

**Problem.** Writing to the database and publishing to Kafka are two operations; either can succeed alone.

**Choice.** A service writes its business change and the event row in one transaction. A relay publishes the row
(`FOR UPDATE SKIP LOCKED`, so any number of replicas work) and marks it only after the broker acknowledged. Delivery is at
least once, so every consumer records `eventId` in the same transaction as its work.

```mermaid
flowchart LR
  subgraph producer["Producing service"]
    H["Request handler"] -->|one transaction| DB[("business rows + outbox")]
    DB --> Relay["Outbox relay"]
  end
  Relay --> K[("Kafka topic")]
  K --> Cons["Consumer"]
  subgraph consumer["Consuming service"]
    Cons -->|one transaction| DB2[("processed_event + business rows + outbox")]
  end
  Cons -. "after retries" .-> DLQ[("group.dlq")]
```

| Topic | Key | Published by | Consumed by |
|---|---|---|---|
| `booking.events` | bookingId | Booking | Seat, Payment, Notification, Audit |
| `seat.events` | showId | Seat | Booking, Audit |
| `payment.events` | paymentId | Payment | Booking, Notification, Audit |
| `catalog.events` | showId | Catalog | Seat, Booking (`ShowCancelled`), Audit |
| `admin.actions` | target id | services with admin actions | Audit |

Every event uses one [envelope](libs/events/schema/envelope.v1.json) with `eventId`, `aggregateSeq`, `causationId`,
`correlationId` and `traceId`. Schemas are checked for backward compatibility in CI.

**Rejected.** Publishing to Kafka from a request handler, and relying on Kafka order. **When it fails:** with Kafka down,
reservations and confirmations still commit and events wait in the outbox. One deliberate exception to reliability: the
informational hold events (`SeatHeld`, `SeatHoldReleased`) may be dropped under load rather than slow the hold path, and
a metric counts them.

### 6. Audit trail

**Problem.** A business history is only useful if nobody can quietly edit it.

**Choice.** One hash chain per `(producer, aggregate)`, appended in the producer's sequence order:
`hash = SHA-256(previous hash + canonical event)`. The database role may only `SELECT` and `INSERT`. Chain heads are
signed (Ed25519) into a file outside the database, and a verifier re-checks everything every 60 seconds.

```mermaid
flowchart LR
  K[("five topics")] --> C["Consumer: deduplicate, buffer"]
  C --> Chain
  subgraph Chain["audit_event, one chain per producer and aggregate"]
    direction LR
    E1["row 1: hash of genesis + event"] --> E2["row 2: hash of row 1 + event"] --> G["GAP row: a number that never came"] --> E3["next row"]
  end
  Chain --> CP["signed checkpoint file"]
  V["Verifier, every 60 s"] --> Chain
  V --> CP
  Chain --> API["admin search and booking timeline"]
```

**Rejected.** One global order across all aggregates (arrival order is not business order). Dead-lettering an event because
the database blinked, which would show up later as a false gap: only a message that can never be stored is dead-lettered.

**When it fails.** A sequence number that does not arrive within 60 s becomes an explicit `GAP` row and an alert. What the
design does **not** detect: rows newer than the last checkpoint rewritten together with their hashes, lines cut from the
end of the checkpoint file, and a rollback of database and file together. `make audit-demo` edits one row by hand as the
schema owner and shows the verifier catching it. See the [Audit README](services/audit/README.md).

### 7. Security

- Keycloak OIDC with PKCE; roles `customer`, `admin`, `support`; one client-credentials client per calling service.
- The Gateway checks tokens, and **every service checks them again** along with object ownership. Someone else's booking
  is a 404.
- Internal routes accept only service tokens from the one intended caller. The Gateway routes nothing under `/internal`.
- Card numbers never reach SeatFlow. Customer ids are masked in the audit API. No card data in logs or events.
- Ledger webhooks are HMAC-signed with a 5 minute replay window.
- Sensitive admin actions need a sign-in from the last 5 minutes.
- CI scans with Trivy (repository and images), govulncheck and, when its API key is configured, OWASP dependency-check.

### 8. Observability

`make up-obs` adds Prometheus, Grafana, Loki, Tempo and an OpenTelemetry Collector. One trace id links a request's spans,
its log lines in every service and its audit rows. There is one dashboard,
[Seat contention](deploy/compose/obs/grafana/dashboards/seat-contention.json), and three alerts with
[promtool tests](deploy/compose/obs/alerts_test.yml):

| Alert | Fires when |
|---|---|
| `AuditChainBroken` | a chain does not verify, a gap or conflict was recorded, or nothing was verified for 15 minutes |
| `DoubleBookingAttempt` | the database refused a second owner for a seat, which the Redis holds should make impossible |
| `StuckBookings` | a checkout step has been past its recovery deadline for 5 minutes |

There is no Alertmanager, so alerts are visible in Prometheus and Grafana but sent nowhere. If the audit service is down,
its alert has nothing to scrape and stays silent.

## When things go wrong

| Failure | Result |
|---|---|
| Redis down | new holds answer 503; existing reservations and confirmations are unaffected (tested by `make test-chaos`) |
| Redis restarted or failed over | generation bump voids old holds; Postgres reservations are unaffected |
| Card declined | seats released, booking `FAILED_PAYMENT` |
| Payment outcome unknown | reconciled by the same idempotency key; after a hard cap the seats are released and late money is refunded |
| Money arrives for a dead booking | automatic 100% refund |
| Seat reservation lost after payment | automatic 100% refund |
| A payment or seat event is lost | a sweep asks the owning service and applies the answer |
| A refund request or event is lost | a sweep finds bookings still owed a refund and asks again |
| Kafka down | events wait in the outbox |
| Database down | `503`; consumers keep their place and retry |
| Catalog down | new bookings are refused with `503`; a price is never guessed |
| Mail server down | mail is retried without holding up anything else |

One case still needs a person: if seat confirmation stops permanently after payment, the booking stays in
`CONFIRMING_SEATS` and raises an alert. There is no endpoint for it; the manual steps are in
[RFC 0002](docs/rfcs/0002-booking-and-payment-saga.md), section 6.6.

## Results

### Load

Machine: a Windows 11 laptop (Intel i5-13500HX, 15.7 GB RAM, 2.9 GB free before the stack started, Docker with 20 CPUs
and 7.6 GiB). One replica of every service, with k6 on the same host. One run of each size, so the variance between runs is
unknown. Source: [the 2026-12-13 checkout report](loadtest/results/2026-12-13-checkout.md).

| 500-seat hot show, card checkout | 50 users | 500 users |
|---|---|---|
| Confirmed bookings (seats) | 50 (76) | 376 (498); 124 users found no free seat |
| Hold p95 / p99 | 17 / 22 ms | 103 / **170 ms** |
| Pay to confirmed, p95 / p99 | 7.7 / 8.2 s | 39.8 / 40.4 s |
| 5xx | 0 | 0 |
| Seat and money reconciliation discrepancies | 0 | 0 |

- **Hold p99 missed the 150 ms target at 500 users.** The miss was not profiled.
- **Confirmation is slow.** Payment captured about 6 payments per second: one replica, and its worker handles the payments
  it claims one after another. That is the likely limit, not a profiled one.
- The waiting room was not in the path; users had pre-minted admission tokens.
- A separate hold-and-reserve spike without payments, run while the audit service was being built (1,000 users, one run,
  no result file committed), measured hold p99 at 119.6 ms with no 5xx. All 1,119 events Seat wrote reached the audit
  trail with no gap.
- This table is the 2026-12-13 run. The payment worker has since been made parallel; the rerun is in the next section.

#### 10,000 users on one hot show (hold only, 2026-12-15)

Same laptop, one run of each size. Source: [the 2026-12-15 report](loadtest/results/2026-12-15-final-load-tests.md).

| Users | Requests/s | Hold p99 | 5xx |
|---|---|---|---|
| 500 | 234 | 13 ms | 0 |
| 1,000 | 1,030 (full stack), 1,092 (reduced stack) | 168 ms, 80 ms | 0 |
| 3,000 | 1,123 | 1.8 s | 0 (327 fail-closed 503s) |
| 5,000 | 1,172 | 3.1 s | 0 |
| 10,000 | 1,078 | 9.7 s | 0 |

`make reconcile` reported 0 discrepancies after every run, including 10,000 users.

**Why it slows down above 1,000 users: the machine, on the evidence we have.** Throughput does not rise with more
users; it stays at about 1,100 requests a second while the host CPU sits at 93-100% on all 20 threads, because k6 (4 GB at
10,000 users) and the whole stack share one laptop. Seat's own latency histogram has 99.35% of holds under 150 ms at
5,000 users while k6 sees a 2.6 s median: the rest is queueing on the host. Redis peaked at 52% of one core and Postgres
at 32%. A real deployment runs the load generator elsewhere. What was **not** isolated: which part of the host path is the
exact limit (that needs k6 inside the Docker network), and at 10,000 users Seat itself also degrades (504% CPU, 9% of
holds over 150 ms server-side). The 10,000-user run is therefore not a clean pass: 5 responses had an unexpected status
that the script does not record. The 150 ms target holds at 500 users, and at 1,000 only in one of two runs.

#### Checkout again, after three fixes (2026-12-15)

Source: [the after-fixes report](loadtest/results/2026-12-15-after-fixes.md). Each run was done once on freshly emptied
volumes; variance is unknown.

| Card checkout | 12-13, 500 users | **500 users** | **1,000 users** | **1,000-user burst** | **2,000 users** |
|---|---|---|---|---|---|
| Confirmed | 376 | 389 | 387 | 500 | 391 |
| Hold p99 (target 150 ms) | 170 ms | 18.6 ms | 64 ms | **1.07 s, missed** | **1.2 s, missed** |
| Pay to confirmed, p50 | 28.2 s | 1.6 s | 8.7 s | 18.7 s | 19.1 s |
| 5xx | 0 | 0 | 0 | 0 | 0 |
| Seat and money reconciliation | 0 | 0 | 0 | 0 | 0 |

Three fixes went in between the runs: the payment charge worker and Booking's saga sweep each run on a bounded pool, and
Seat now finishes a reservation when Booking hangs up on it. That last one was a real bug: in the first burst, 505 holds
were granted for 500 seats and 5 customers lost seats they held (the primary key stopped any double booking, nobody was
charged). After the fix the same burst gives 500 holds and 0 failed bookings, from one run. The slowest stage now is the
payment call to the Ledger (13.8 s median in the burst), and Booking's 20-connection database pool waited heavily in the
burst; neither was isolated. A repeat of the hold-only runs was not done.

### Tests

- **Unit:** refund slab boundaries, every cell of the booking transition grid, payment and refund state machines, the seat
  Lua scripts, webhook signatures.
- **Integration:** real PostgreSQL, Redis and Kafka, including crashes between saga steps, lease takeover, duplicate and
  reordered events, and database and broker outages.
- **Provider failure suite:** kills Ledger containers on purpose and checks the money afterwards
  ([record](docs/ledger/provider-failure-tests.md)).
- **End to end:** checkout, cancellation, payment scenarios, crashes and contract replay on a throwaway stack, followed by
  both reconciliations.
- **Failure tests (`make test-chaos`, [details](tests/chaos/README.md)):** Redis killed (data kept and wiped), Kafka killed
  and stopped, Booking, Payment and Seat killed in the middle of bookings, each under 60-90 concurrent bookings. After each
  scenario the audit chain, seat reconciliation and money reconciliation are checked. Three consecutive full passes on
  2026-12-15 (46 minutes in total). Not covered: duplicate delivery induced on purpose, a crash in the webhook window or a
  refund path, a full k6-sized spike during the failure. One finding it reports: after Redis restarts with its data kept, a
  customer whose booking confirmed during the outage cannot take a new hold on that show for about 7 minutes (seats are
  never given away).
- **Browser:** Playwright signs up, books two seats (checking that the card number went only to the card service) and
  cancels until the refund arrives.

Last recorded full local run (2026-12-13, before the audit, website and admin work), all passing:

| Check | Result |
|---|---|
| `mvn verify`, services and libraries | 1,078 tests |
| `mvn verify`, Ledger | 721 tests |
| `make smoke`, `make smoke-ledger` | 193 and 22 checks |
| `make test-e2e` | 14 scenarios, 50 contract fixtures, 0 reconciliation discrepancies |
| Provider failure suite | 9 scenarios, 191 checks |

CI ([workflow](.github/workflows/ci.yml)) runs Go vet, race tests and govulncheck, Java `mvn verify`, the Ledger build,
the website's lint, typecheck, unit tests and build, schema compatibility, alert rule tests, Trivy, and a smoke job that
starts the stack in Compose and runs the browser flows. The end-to-end suite is configured to run on pushes to `main`.

## What is built and what is not

| Part | State |
|---|---|
| Compose stack, Keycloak, event schemas, CI | built |
| Seat Service and Waiting Room | built |
| Ledger as a payment provider: merchant API, webhooks, capped refunds, failure suite | built |
| Booking, Payment, Notification: checkout, tickets, cancellation, recovery sweeps | built |
| Money reconciliation (`make reconcile MONEY=1`) | built |
| Audit: hash chains, checkpoints, admin search | built |
| Logs, traces, metrics, dashboard, alerts | built |
| Catalog and Gateway | built |
| Customer website, with sign-up, email verification and password reset | built |
| Admin console: audit search, booking trace, payment against ledger, stuck refunds, refund rules, adding and cancelling a show | built |
| Admin cancels a show, with full refunds ([plan](docs/plans/2026-12-14-cancel-show.md)) | built; its end-to-end case is written but has not run |
| Failure tests with Toxiproxy (Redis loss, Kafka outage, payment timeout, crash mid-checkout) | **next** |
| The 10,000-user load test with published results | hold-only run done, see Results; not run on a second machine |

**Dropped:** Kubernetes (Helm, autoscaling). Docker Compose is the only deployment.
**Never in scope:** real payments, cloud deployment, multiple regions, partial-seat cancellation, a service mesh.
**Postponed:** wallet, ticket scanning at the door, dead-letter replay from the console and more, each with its reason in
[docs/deferred-scope.md](docs/deferred-scope.md).

## Running it

For a short, plain-words guide see [RUN.md](RUN.md).

**You need:** Docker with Compose v2, Git Bash, GNU Make, Go 1.26+, JDK 21, Maven 3.9+ and Node 22.22+. Run `make` from
Git Bash. The full stack needs several GB of free memory.

The website, on `http://localhost:5173`:

```bash
make up-ledger     # the stack with the payment provider (builds the images)
make seed          # shows for the next 7 days
make web-env       # writes web/site/.env.local (the card simulator's publishable key)
make web-dev       # installs and starts the site
```

Sign in as `customer1` (password `DEV_USER_PASSWORD` in `deploy/compose/.env`) or create an account. A new account needs
the link in the verification mail, which arrives in MailHog (`127.0.0.1:8025`), as do password resets, tickets and
notices. Pay with the test card `4111 1111 1111 1111`; `4000 0000 0000 0002` is declined. If port 8080 is taken, set
`KEYCLOAK_HOST_PORT` in `.env` before the first start.

The admin console: `make admin-dev`, then `http://localhost:5174/admin/`, signed in as `admin1`. Stop `web-dev` first.

Other commands:

```bash
make up            # core stack without the payment provider
make smoke         # infrastructure and service checks
make smoke-ledger  # provider checks
make up-obs        # core plus observability, tracing on
make smoke-obs     # scrapes, logs, traces, dashboard and alert rules
make audit-demo    # a hand-edited audit row gets caught
make test-alerts   # promtool tests of the three alerts
make test          # unit tests (add RACE= on Windows without a C compiler)
make test-int      # integration tests (pauses the services meanwhile)
make test-e2e      # end-to-end tests on a throwaway stack
make web-check     # web lint, typecheck, unit tests, build
make web-e2e       # browser flows against the running stack
make reconcile     # seat invariants; MONEY=1 adds money against bookings
make down          # stop, keep data
make reset         # stop and delete all data
```

| What | Address |
|---|---|
| Website, admin console | `localhost:5173`, `localhost:5174/admin/` |
| Gateway | `127.0.0.1:8088` |
| Seat, Waiting Room | `127.0.0.1:8090`, `127.0.0.1:8091` |
| Booking, Payment, Notification | `127.0.0.1:8092`, `127.0.0.1:8093`, `127.0.0.1:8094` |
| Audit, Catalog | `127.0.0.1:8096`, `127.0.0.1:8098` |
| Keycloak (realm `seatflow`) | `localhost:8080` |
| Card tokenization (the only public provider route) | `127.0.0.1:8095` |
| Sent mail (MailHog) | `127.0.0.1:8025` |
| Grafana, Prometheus (`make up-obs`) | `127.0.0.1:3000`, `127.0.0.1:9090` |
| PostgreSQL, Redis, Kafka | `localhost:5432`, `localhost:6379`, `localhost:9092` |

Notes:

- `make env` (run for you by the targets that need it) creates `deploy/compose/.env` with generated development secrets and
  keys. Never commit it.
- Changes to the Keycloak realm or database roles need `make reset`, which deletes all local data.
- Host ports can be changed with the `*_HOST_PORT` variables.
- Grafana signs in as `admin` with `GRAFANA_ADMIN_PASSWORD` from `.env`. Do not run the observability stack during a load
  test; it needs about 1.2 GB more.
- Movie data: set `TMDB_API_KEY` in `.env` for real films, or leave it empty for made-up ones.

**Real email (optional).** By default every mail stays in MailHog. To send to real inboxes through Gmail: turn on 2-Step
Verification for the sending account, create an app password at `https://myaccount.google.com/apppasswords`, add
`GMAIL_ADDRESS` and `GMAIL_APP_PASSWORD` to `deploy/compose/.env`, then `make up-realmail`. `make up-ledger` switches back.
The mailed links point to `localhost`, and test targets refuse to run while real mail is on. Delivery through Gmail is not
covered by the automated checks.

## Repository layout and documents

```
services/   gateway, catalog, booking, payment, notification (Java), seat, waiting-room, audit (Go), ledger (provider)
web/        site (customer website and, in site/admin, the admin console), DESIGN.md
libs/       events (schemas, Go and Java bindings), platform (outbox, inbox, security, logging)
deploy/     Docker Compose and observability configuration
tools/      smoke checks, key generation, reconciliation, audit tamper demo
loadtest/   k6 scripts, invariant checks, results
tests/      shared HTTP contract fixtures, end-to-end module
docs/       design spec, RFCs, plans, deferred scope, ledger records
```

- [Design spec](docs/design/2026-12-06-booking-engine-design.md)
- [RFC 0001: seat ownership and concurrency](docs/rfcs/0001-seat-ownership-and-concurrency.md)
- [RFC 0002: booking and payment saga](docs/rfcs/0002-booking-and-payment-saga.md)
- [RFC 0003: failure and recovery](docs/rfcs/0003-failure-and-recovery.md)
- [ADR 0001: inbox key](docs/adr/0001-processed-event-key.md)
- [Deferred scope](docs/deferred-scope.md)
- [Website design direction](web/DESIGN.md)
