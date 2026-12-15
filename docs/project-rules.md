# Project rules: SeatFlow

Rules for working in this repository. Read this fully before making changes. The design spec (`docs/design/2026-12-06-booking-engine-design.md`, revision 4) is the source of truth; if this file and the spec disagree, stop and ask.

## 1. What this project is

SeatFlow is a BookMyShow-style movie/event ticket booking platform. Its purpose is to demonstrate production-grade backend design: correctness under extreme contention, event-driven integration, sagas, full auditability, and horizontal scalability. It reuses and extends the owner's existing **Ledger Platform (V6)** as the system of record for money.

**Success criteria (these decide whether work is "done"):**

1. Zero double-booked seats under a k6 spike of 10,000 VUs on one hot show (~500 seats), verified by the post-test reconciliation job reporting zero discrepancies.
2. Published k6 results: throughput and p95/p99 hold latency on Docker Compose.
3. Every business action is in a tamper-evident audit trail, searchable by admin, traceable to logs/traces via `traceId`.
4. A ticket exists only if the ledger recorded the payment. Refunds follow the time-based slab policy.
5. Runs entirely free and locally on a 16 GB machine (Docker Compose).

**Non-goals:** real payments, real cloud deployment, Kubernetes (dropped 2026-12-14, `docs/deferred-scope.md` row 26), multi-region, recommendation engine, seat-map editor UI beyond generated layouts, partial-seat cancellation, schema registry, service mesh, chaos dashboard UI, two-person approval. Do not build these.

## 2. Architecture at a glance

```
Browser (React site + hidden /admin)
   -> API Gateway (Java, Spring Cloud Gateway: JWT, rate limit, correlation ID)
      -> Catalog (Java)       movies, venues, shows, search, TMDB importer
      -> Waiting Room (Go)    Redis sorted-set queue, admission tokens
      -> Seat Service (Go)    Redis Lua holds, fencing counter, seat_booking, WebSocket feed
      -> Booking (Java)       state machine, sagas (checkout, cancel)
      -> Payment (Java)       card payments via the Ledger provider API, signed webhooks, refunds
   Kafka (KRaft; Redpanda fallback) <- every service publishes via transactional outbox
   -> Audit (Go)              hash-chained append-only audit store
   -> Notification (Java)     ticket QR + notices via MailHog (Gmail opt-in)

Ledger (services/ledger) = separate payment provider: API key in, signed webhook out,
own Postgres and network, no shared database, queue or topic. The browser tokenizes
cards directly at its gateway-simulator; no SeatFlow service sees a card number.
```

| Service | Language | Owns |
|---|---|---|
| Gateway | Java | JWT validation, Redis token-bucket rate limiting, routing, correlation-ID injection |
| Catalog | Java | movie, venue, screen, show, seat_template, search read model (Postgres FTS first) |
| Waiting Room | Go | Hot-show queue, N users/sec admission, signed short-lived admission tokens |
| Seat | Go | Redis holds, `redis_generation`, `show_state`, `seat_booking` (current ownership only: PENDING_PAYMENT/CONFIRMED), `seat_hold_history`, inbox, outbox, versioned live seat WebSocket feed (Redis pub/sub across replicas) |
| Booking | Java | `booking`, `booking_seat`, `saga_state`, `ticket`, outbox, recovery sweeps |
| Payment | Java | `payment`, `refund`, `refund_policy`, outbox, provider client and webhook receiver |
| Audit | Go | `audit_event` (append-only, per-aggregate chains), `audit_checkpoint`, chain verifier, admin query API |
| Notification | Java | Ticket and notice delivery |

**Gateway (built, `services/gateway`, Spring Cloud Gateway 5.0 on WebFlux, `spring-cloud-dependencies` 2025.1.5):** the browser's single origin, `127.0.0.1:8088` (`GATEWAY_HOST_PORT`). It does not use `libs/platform/java` (servlet, JDBC, Kafka) and has no database or Kafka. Routes, with tokens/s and burst per caller (the JWT `sub`, else the socket address; forwarded headers are not trusted): `catalog` GET/HEAD `/v1/movies/**`, `/v1/shows`, `/v1/shows/{showId}`, `/v1/cities` (20, 40; public); `seat-hold` `/v1/shows/{showId}/holds/**` (5, 10); `seat-map` GET `/v1/shows/{showId}/seats|feed` (10, 20); `queue` `/v1/shows/{showId}/queue/**` (5, 10); `checkout` `/v1/bookings/**` (10, 20); for the admin console (10, 20 each) `admin-audit` `/admin/v1/audit/**`, `admin-payment` `/admin/v1/refunds/**`, `/admin/v1/refund-policies/**`, `/admin/v1/payments/**`, and `admin-catalog` `/admin/v1/catalog/**` (the gateway only authenticates these; each service checks the `admin` role). Nothing under `/internal` or `/v1/provider`, and nothing else under `/admin`, is routed. Everything but the public reads needs a JWT (RS256/ES256, issuer, `aud=seatflow-api`), else 401 `{code,message}`; the token is passed on and each service validates it again. The live feed's token is also taken from the `bearer.<jwt>` subprotocol (that route only). Over the limit is 429 with an empty body; if Redis does not answer, requests pass (the limiter fails open and logs an error each time). CORS and the WebSocket Origin check (Gateway's own, `...webflux.websocket.allowed-origins`) both use `GATEWAY_ALLOWED_ORIGINS` (default `http://localhost:5173,http://localhost:5174`, the site and the admin console); Seat checks the forwarded Origin too (`FEED_ALLOWED_ORIGINS`, Compose default `localhost:5173`). A feed upgrade that Seat refuses (401, 403, 404, 429) still upgrades at the gateway and is then closed, and close codes above 1011 (Seat's 1013) arrive as 1002: the client reconnects on any close. One JSON log line per request (`correlationId`, `traceId`, method, route id, status, duration). `/actuator/health` and `/actuator/prometheus` need no token. Smoke: `tools/checks/gateway.sh`.

**Website (built, `web/site`):** React, TypeScript, Vite; desktop only; design in `web/DESIGN.md`. Every SeatFlow call goes through the gateway; the card number goes only to the simulator's tokenize route. Sign-in and registration are Keycloak's pages (PKCE); registration uses the `/protocol/openid-connect/registrations` endpoint, because Keycloak 26.0 ignores `prompt=create`. Pages: home, browse/search, film, live seat picker (hold, extend once, release, WebSocket with resync), waiting room, checkout (create, tokenize, pay, wait), tickets with QR, my bookings (finish payment, cancel quote and confirm, refund state), profile. The flows derive `Idempotency-Key`s from what they act on (`create-{holdId}`, `pay-{bookingId}`, `cancel-{bookingId}`). Load every TMDB poster with `crossorigin="anonymous"` (never as a CSS background): the CDN sends the CORS header only to requests with an `Origin`, without `Vary`, so a no-CORS load poisons the cache and later `<img>`s fail. The TMDB attribution sentence is shown; the TMDB logo is not yet.

**Admin console (partly built, `web/site/admin`):** a second Vite entry in `web/site` (`vite.admin.config.ts`, base `/admin/`, port 5174, build in `dist-admin`, its own Vite cache), not linked from the site and no part of its bundle; same design, dependencies and lockfile. Signs in as the Keycloak client `seatflow-admin` (PKCE, session in `sessionStorage`) and calls the gateway; the role gate on screen is cosmetic. Built: audit search (every tab opens on a recent list to pick from: bookings, shows, masked customers, requests; shows are found by movie name through Catalog's public reads; a pasted id still works), the booking trace (`/admin/bookings/{bookingId}`), Payment and Ledger records for one booking (`/admin/bookings/{bookingId}/money`, linked from the trace), stuck refunds (`/admin/refunds`) and the refund rules (`/admin/policy`). Shows (`/admin/shows`) adds a show (film and screen are picked from lists) and lists the shows of one day that have not started (Catalog's admin list, cancelled ones marked); "Cancel show" opens an inline confirm that names the show and says every buyer is refunded in full with no fee and that it cannot be undone, needs the recent sign-in (`confirmed`) and posts `{"reasonCode":"VENUE_CANCELLED"}` with a fresh `Idempotency-Key`; a cancelled row offers "Send again" (the same call, which publishes the event again). A show cannot be edited.

**Audit (built: consumer, chains, verifier, signed checkpoints and the admin read API):** consumer group `audit-service` on the five topics appends to insert-only hash chains (schema `audit`: `processed_event`, `audit_received` (buffer), `audit_event`; role `audit_app` has SELECT and INSERT only). Only a message that can never be stored (invalid envelope, NUL byte or oversized identifier) goes to `audit-service.dlq`; every other failure is retried until it succeeds (30 s cap, `Error` log every 10th try), so its partition waits rather than leaving a `GAP`. A sweeper records a `GAP` (log `alert=audit_gap`) for a sequence number missing for `AUDIT_GAP_TIMEOUT` (60 s). HTTP: `/healthz`, `/readyz` (Postgres), `/metrics` (`audit_events_appended_total{kind}`, `audit_business_events_total{type}` (one per appended `EVENT` row; the dashboard's business panels), `audit_pending_events`, `audit_consumer_dlq_total`, `audit_chain_breaks`, `audit_last_verify_success_timestamp_seconds`). Pool of 10. The verifier (at start and every `AUDIT_VERIFY_INTERVAL`, 60 s; log `alert=audit_chain_broken`) checks each chain's indexes, links and hashes, every column derivable from the hashed content (kind, sequence and search columns included; not `recorded_at`, the row id or a GAP's `occurred_at`) and the checkpoint file. Checkpoints (chain heads, Ed25519-signed, one JSON line each) are appended to `AUDIT_CHECKPOINT_FILE` on the `auditdata` volume every `AUDIT_CHECKPOINT_INTERVAL` (5 m) and at shutdown; the key is `AUDIT_CHECKPOINT_KEY_B64` (`tools/devkeys -audit`, generated by `make env`; the service stops without a valid one, and a new key makes older lines unverifiable). Not detected: edits to rows added since the last checkpoint that recompute the hashes, lines cut from the end of the checkpoint file (or the file removed), and a rollback of database and file together. `/audit -verify` (exit 0 clean, 1 breaks as JSON lines, 2 could not run) and `/audit -checkpoint` run inside the container. Admin API (role `admin` only; the service validates the JWT itself): `GET /admin/v1/audit/events` with exactly one of `bookingId|showId|userId|correlationId|customerOfBooking` (`customerOfBooking` is a booking id and searches as that booking's customer, so a caller never holds the user id; value `[A-Za-z0-9._-]{1,128}`), `limit` (50, at most 200) and `afterId` (`nextAfterId` is returned while a page is full; rows in recording order; a `userId` search includes the whole of that user's bookings), `GET /admin/v1/audit/bookings/{bookingId}/timeline` (by time, at most 500 rows, follows the booking's payments, refunds and holds), and `GET /admin/v1/audit/recent?by=booking|show|customer|request` (`limit` 50, at most 200; newest activity first, over the newest 5000 matching rows; one row per booking or show with its latest event, per customer with a booking (masked, with their latest active booking), or per correlation id with its first event, `AdminViewed` and the API's own rows left out; no payloads). Customer identifiers are always masked (first 8 characters; there is no unmask). Every request with a valid token, refused and failed ones included, appends an `AuditSearched` row to the chain `(audit-service, admin-api)` (never published to Kafka; the consumer refuses that producer from Kafka; a user id searched for is not stored), and results are returned only after it committed (else 503 `AUDIT_UNAVAILABLE`).

**Seat and Waiting Room HTTP surface (implemented):** Seat: `POST /v1/shows/{id}/holds` (+ `/renew`, `DELETE .../holds/{holdId}`), `GET /v1/shows/{id}/seats` (snapshot), `GET /v1/shows/{id}/feed` (WebSocket, JWT validated before upgrade), service-only `/internal/v1/reservations` (reserve, `/{bookingId}/confirm`, `DELETE`; role `service` and `azp` in `SEAT_RESERVATION_CALLERS`, comma-separated, default `seatflow-booking`), `/healthz`, `/readyz`. Waiting Room: `POST /v1/shows/{id}/queue`, `GET|DELETE .../queue/me`, service-only `DELETE /internal/v1/shows/{id}/leases/{userId}` (revocation; role `service` and `azp` in `WAITING_ROOM_REVOKE_CALLERS`, default `seatflow-booking`; no service calls it yet), `/healthz`, `/readyz`. Seat and the Waiting Room serve `GET /metrics` (Prometheus, unauthenticated, loopback port): `seat_hold_requests_total{outcome}`, `seat_hold_duration_seconds`, `seat_reserve_requests_total{outcome}`, `seat_double_booking_prevented_total` (also logged with `alert=double_booking_prevented`), `seat_hold_events_lost_total`, `seat_feed_dropped_total`, `seat_pg_pool_acquired{pool}`, `waiting_room_joins_total`, `waiting_room_admitted_total`. Tracing (Seat, Waiting Room, Audit): the W3C parent travels in the `traceparent` HTTP header, `seat.outbox.traceparent` and the Kafka header, never in the envelope; spans are exported only when `OTEL_EXPORTER_OTLP_ENDPOINT` is set (Compose: `OTEL_ENDPOINT`, `OTEL_SAMPLE_RATIO`). Seat holds the admission PUBLIC key only; the Waiting Room alone holds the private key. Seat feed limits are per replica: `FEED_MAX_SOCKETS` (20000), `FEED_MAX_SOCKETS_PER_USER` (5), `FEED_ALLOWED_ORIGINS` (comma-separated Origin host patterns, empty = same host only). Seat pools (per replica): `SEAT_DB_MAX_CONNS` (40, main Postgres pool, >= 2), `SEAT_DB_HOLD_MAX_CONNS` (20, separate pool for the hold path's `show_state` read), `REDIS_POOL_SIZE` (200; Waiting Room default 100); Compose Postgres runs with `max_connections=200` (197 for non-superusers), and 85 are reserved by Keycloak (20), Booking (20), Payment (20), Notification (5), Audit (10) and Catalog (10) (RFC 0002 section 14.2), so keep (main + hold) x Seat replicas + 85 below 197. Pool counters: expvar `seat_pg_pool_main|hold` and an info log every 30 s.

**Payment (built, sub-project 3 Part B tasks 22-28):** `payment`, `refund`, `refund_policy`, `booking_flag`, `admin_request` tables (migrations V3-V5), pure `PaymentMachine`/`RefundMachine` (status changes only inside `*Store` classes), internal create-payment and policy endpoints (`azp=seatflow-booking`), a charge worker (a bounded pool: `PAYMENT_WORKER_THREADS` 8, `PAYMENT_WORKER_BATCH` 16, provider bulkhead 16; gauge `payment_worker_in_flight`) and a refund worker against the Ledger provider (same idempotency key on retry, UNKNOWN reconciled by query or `resolve`), signed webhook receiver `/v1/provider/webhooks` (`PROVIDER_WEBHOOK_SECRETS`), matching and settlement, refund creation under the cap, admin retry endpoints (audited; they need a sign-in of the last 5 minutes, the token's `auth_time` from Keycloak's built-in `basic` scope, else 403 `REAUTH_REQUIRED`, `RecentLogin` in `libs/platform/java`), `GET /admin/v1/refunds` (every refund, `page` and `limit` (50, at most 100), answering `{items,page,hasMore}`, stuck ones first then newest; action `ListRefunds`; the console's Refunds screen), `GET /admin/v1/refunds/escalated` (oldest first, at most 100) and `GET /admin/v1/refund-policies/active`; publishing a policy (`POST /admin/v1/refund-policies`) needs the recent sign-in too. Admin reads are recorded as `AdminViewed` on `admin.actions` before they are answered (`AdminGuard.viewed`). `GET /admin/v1/payments/by-booking/{bookingId}` (action `ViewBookingMoney`) answers one booking's money as two systems record it: SeatFlow's payment and refund rows (no user id, no card token), the provider's payment and refund by reference and its postings from `/v1/reports/transactions` (walked from the start, at most 20 pages of 500, no new call after 5 s, then `PARTIAL`), and a `MATCH|MISMATCH|PENDING|UNKNOWN` check per charge and refund; after the first unclean provider answer (429 included) nothing more is asked and that side is `UNAVAILABLE`. The reports give one amount per posting, not per-account debit and credit lines. It refuses to start without `PROVIDER_BASE_URL` and `PROVIDER_API_KEY`. **Booking (built so far: checkout up to tickets, and customer cancel):** schema V3-V7 (`booking`, `booking_seat`, `saga_state`, `ticket`; V4 names the policy version, V5 forbids two live tickets for one seat, V6 `sweep_state` for the sweep claims, V7 the refund obligation claim), pure `BookingMachine` and `BookingStore` (the only writer of booking status; B1 insert is `BookingStore.create` with `BookingMachine.created()`), `SagaStore`, and `POST /v1/bookings` (idempotent per user and `Idempotency-Key`, request hash, server-side prices from the `ShowPricingPort`, full refund-policy snapshot via `PolicyCache`/`PaymentClient`, `BookingCreated` through the outbox) with owner-only `GET /v1/bookings`, `/{id}` and `/{id}/tickets` (role `customer`; a non-owner gets 404; a booking carries `paymentRequested`, true once `POST .../pay` was accepted, never the card token). Pricing comes from Catalog (`CatalogShowPricing`, `CATALOG_BASE_URL`, default `http://catalog:8080`; Catalog unreachable is `503 PRICING_UNAVAILABLE`, never a guessed price); `FixtureShowPricing` is used only when `BOOKING_PRICING_FIXTURE` names a file (tests, e2e, load test). Payment is reached at `PAYMENT_BASE_URL` (default `http://payment:8080`) with the service token, and when it is down the last policy copy is served for up to 24 h, otherwise 503 `POLICY_UNAVAILABLE`. The saga runner (leases in `saga_state`; a 5 s sweep claims up to `BOOKING_SAGA_BATCH` (16) steps and runs them on `BOOKING_SAGA_THREADS` (8) threads, is woken at once when a confirm step is scheduled (`BOOKING_SAGA_WAKE`), hands back unrun any step that waited more than half its lease; the Payment client's bulkhead is `BOOKING_PAYMENT_BULKHEAD` (24)) runs the reserve, release, payment-start and confirm steps: `POST /v1/bookings/{id}/pay` (`Idempotency-Key`, `{cardToken}` starting `tok_`, 202) stores the token until Payment accepts the create (`booking:{bookingId}:charge`); only `409 BOOKING_CLOSED|PAY_BY_EXPIRED` fail the booking, every other answer is retried. Consumer groups `booking-service-payment` and `booking-service-seat` apply payment, refund and seat events through `BookingTransitions` (the one entry for consumers, sweeps and steps): a matched `PaymentSettled` schedules the confirm step, and Booking, signed tickets, `BookingConfirmed` and `TicketsIssued` commit together; one live ticket per (show, seat) (V5). Two more 5 s sweeps run on every replica: deadlines (seat flag 45 s before `reservedUntil`, unknown deadline, unpaid expiry, reserve deadline) and missing events (asks Payment 60 s after the request, re-drives a confirm older than 10 s). A database outage is answered 503 `DB_UNAVAILABLE` (platform error handler). Cancel: owner-only `GET /v1/bookings/{id}/cancellation-quote` (`{percent,refundPaise,feePaise,cancellable,reason}`) and `POST /v1/bookings/{id}/cancel` (`Idempotency-Key`, `{expectedRefundPaise}`, 202; 409 `QUOTE_CHANGED`, `NOT_CANCELLABLE`), computed by `RefundCalculator` from the booking's policy snapshot and the database clock; one transaction voids the tickets, stores `cancellation`, moves to `CANCELLATION_PENDING`, schedules the release and writes `CancellationDecided` and `RefundRequested`. **Show cancelled:** consumer group `booking-service-catalog` (dead letters `booking-service-catalog.dlq`) records `ShowCancelled` in `cancelled_show` (V10), and the deadline sweep moves each booking of that show down an existing path (RFC 0002 section 7.3): `AWAITING_PAYMENT` unpaid is `EXPIRED` (reason `SHOW_CANCELLED`), paid or `PAYMENT_UNKNOWN` is `COMPENSATING`, `CONFIRMED` takes B17 through `CancelDecision` with trigger `SHOW_CANCELLED`, 100%, fee 0, actor `booking`/`system`; a customer's own earlier cancel keeps its slab. Pay, quote and cancel then answer `409 SHOW_CANCELLED`; `BookingView` and the notification context carry `showCancelled`. `booking.refund-requested.v1` `trigger` gained `SHOW_CANCELLED`, so Payment must be rebuilt with or before Booking. A third sweep, the refund obligation sweep, reads Payment for bookings still owed a refund (untouched 60 s, backing off to 5 min), applies what it shows and writes a lost `BookingCompensating` or `RefundRequested` again with `reissue`. **Notification (built):** consumer group `notification-service` on `booking.events` and `payment.events` only inserts into `notification` (V3; one row per booking and kind: `CONFIRMED, FAILED, EXPIRED, COMPENSATING, CANCELLED, REFUNDED, REFUND_SETTLED`); a 5 s send worker (leases) reads Booking's `GET /internal/v1/bookings/{id}/notification-context` (`azp=seatflow-notification` only; contact data, and signed ticket tokens while `CONFIRMED`), mails over SMTP as plain text plus HTML (`MailTemplate`: website design, tables and inline styles, no remote resources; sender name always `SeatFlow`; a confirmation carries one inline QR PNG per ticket), and backs off and alerts on failure (at least once). The movie, venue and screen names on a mail are a snapshot Booking takes from Catalog's pricing answer at creation (booking V9, nullable; a mail without them still goes out). A `CONFIRMED` mail for a booking no longer confirmed, or whose show was cancelled, is closed unsent, a `CANCELLED` mail of a show cancel (fee 0) says the show was cancelled and names no fee (as do `FAILED`, `EXPIRED` and `COMPENSATING` mails of a cancelled show), and so is `REFUND_SETTLED` unless the customer cancelled (`CANCELLATION_PENDING`/`CANCELLED`; a compensation's refund is announced by `REFUNDED`). A booking without a usable address, or a recipient the SMTP server refuses with 550/551/553, becomes `UNDELIVERABLE` (alerted; requeueing is a manual `UPDATE`). No name, address or token is stored or logged by Notification. It has no business endpoints. Booking, Payment and Notification are Spring Boot on `libs/platform/java`, and each serves `/actuator/health`, `/actuator/health/liveness` and `/actuator/health/readiness` (Postgres only, never Kafka, Keycloak or the Ledger); everything else needs a JWT, `/internal/**` the `service` role, `/admin/**` the `admin` role. Own schema `booking|payment|notification` with the outbox, `aggregate_seq` and `processed_event` tables (`V1__messaging.sql`). Hikari pools per replica: Booking 20, Payment 20, Notification 5; Keycloak is capped at 20 (RFC 0002 section 14.2).

**Catalog (built):** `movie`, `import_state`, `venue`, `screen`, `seat_template`, `show`, `show_price` in schema `catalog` (V3). An hourly tick (`catalog.tick.interval`) imports movies from TMDB when `TMDB_API_KEY` is set (otherwise, or when TMDB fails on an empty table, 8 made-up movies) and creates missing shows from `seed-plan.json` (3 venues, 6 screens, one 500-seat hot screen, 7 days ahead), writing `ShowUpserted` through the outbox to `catalog.events`; `CATALOG_SEED_REPUBLISH=true` sends every upcoming show again. Shows are insert-only (`show_version` 1) apart from the cancel (V4 `show.cancelled_at`, `show_version` 2). An admin adds one with `POST /admin/v1/catalog/shows` (`Idempotency-Key`, a UUID that becomes the `showId`; `{movieId,screenId,startsAt,hot,prices:{TIER:paise}}`; recent sign-in; refused: 400 `START_OUT_OF_RANGE` (cutoff passed or over 60 days), `INVALID_PRICES` (every tier of the screen, 100 to 10,000,000 paise), 404 `MOVIE_NOT_FOUND|SCREEN_NOT_FOUND`, 409 `SCREEN_BUSY` (a show of the screen starts within 3 h), `IDEMPOTENCY_KEY_REUSED`) and picks screens from `GET /admin/v1/catalog/screens`. The seeder keeps the same 3 h gap, under the same per-screen advisory lock (a cancelled show still counts, so its slot is not reused within 3 h). An admin cancels one with `POST /admin/v1/catalog/shows/{showId}/cancel` (`Idempotency-Key`, `{reasonCode}` matching `[A-Za-z0-9_.:-]{1,64}`, recent sign-in; 404 `SHOW_NOT_FOUND`, 409 `SHOW_STARTED` once it has started): it sets `cancelled_at`, bumps `show_version` and writes `ShowCancelled` (actor the admin) through the outbox; a repeat changes nothing and writes the event again with the same version (an operator's way to resend a lost one; republish also sends cancelled shows as `ShowCancelled`, never `OPEN`). `GET /admin/v1/catalog/shows?date=YYYY-MM-DD` lists the day's shows that have not started (venue time, at most 200, cancelled ones included; action `ListShows`). Public lists drop a cancelled show, `GET /v1/shows/{showId}` carries `cancelled`, and internal pricing answers status `CANCELLED`. Movies and shows carry `posterUrl` (TMDB image URL, null for made-up movies). Public without a token (GET and HEAD only, `PublicRead`): `/v1/movies/**`, `/v1/shows/**`, `/v1/cities`; `GET /internal/v1/shows/{showId}/pricing` is for `azp=seatflow-booking` only (besides prices it carries `movieTitle`, `venueName`, `screenName` for the ticket mail). It calls no other SeatFlow service.

**Language rule:** Go for the hot path (Seat, Waiting Room, Audit). Java/Spring Boot for transactional services (Catalog, Booking, Payment, Notification, Gateway). Do not introduce a third language into a service.

## 3. Non-negotiable invariants

Treat these as hard constraints. Any change that weakens one needs explicit user approval.

1. **Postgres is the final authority on seats.** `seat_booking` has primary key `(show_id, seat_id)` covering both `PENDING_PAYMENT` and `CONFIRMED` rows. Redis holds are an optimization, never the source of truth. Seat release and cancel are conditional on `booking_id` and `ownership_version`; never an unconditional delete.
2. **A booking is CONFIRMED only after the Ledger's confirmation that the money transaction is posted (`LedgerTransactionPosted`) is matched to it.** The Ledger sends it as a signed webhook, which Payment verifies, deduplicates and republishes as `LedgerTransactionPosted`; if the webhook is missing, only the same posted record read back through the authenticated status query counts. Match on booking reference, amount, currency and ledger transaction id. A create response, an unverified or unmatched notification, or a timeout never confirms. The ledger is the authority on money moved.
3. **Seat holds are atomic and all-or-nothing** (single Lua script): validate everything first (layout, duplicates, cap, per-user hold limit, all keys free), then set each key to `{holdId,userId}` with a 5-minute TTL, write the hold record, increment the per-show counter. `holdId` is a random UUID. Max 6 seats per hold, one active hold per user per show. On conflict, return which seats failed.
4. **Fencing token = `(generation, counter)`.** `generation` is one durable Postgres row (`redis_generation`) tied to the Redis `run_id`; any mismatch (restart, restored snapshot, failover) bumps it under an advisory lock and holds fail closed until that finishes. `ReserveSeats` uses a two-stage handoff (Redis `HELD -> RESERVING`, Postgres transaction with `FOR SHARE` on the generation and `show_state` rows checking generation, `holdId`, `userId` and `showVersion`, then Redis `RESERVED`) and inserts `PENDING_PAYMENT` rows **before payment starts**. `ConfirmSeats` is idempotent: a conditional `PENDING_PAYMENT -> CONFIRMED` update on `booking_id` and `ownership_version` plus a `SeatsConfirmed` outbox event. Reservation lost or expired with payment taken means automatic 100% refund.
5. **Redis down means Seat Service fails closed for holds.** Correctness over availability. Do not add a Postgres fallback that skips the lock.
6. **Every mutating endpoint is idempotent** (client-supplied idempotency key).
7. **Every event is published through the transactional outbox.** Never publish to Kafka directly from request handlers.
8. **Every consumer deduplicates on `eventId` through a `processed_event` inbox row written in the same transaction as the business change.**
9. **Total refunds never exceed the original payment** (enforced in Payment and atomically in the Ledger). Money is integer paise; `refund = floor(paise * slab% / 100)`, remainder is the fee. Refund amount is computed server-side, shown to the user before confirm, and idempotent via key `refund:{bookingId}`. Refunds return to the payment source (the card).
10. **Audit is append-only and hash-chained per `(producer, aggregateId)`, appended in `aggregateSeq` order with explicit, alerting `GAP` records; arrival order is never business order:** `hash = SHA-256(previous_hash + canonical_event)`, with signed checkpoints stored outside the database. The audit DB role has INSERT and SELECT only. Never add UPDATE/DELETE grants.
11. **No card data in logs, events, or audit records.** PII is masked by default; unmasking requires the admin role and is itself audited.
12. **Services re-validate JWTs and ownership themselves.** Never rely on the gateway alone.

## 4. Core flows (reference)

**Hold:** waiting room admission token (hot shows only) -> Seat Service Lua script -> `SeatHeld` event -> WebSocket feed.

**Checkout (choreography driven by ledger event):**
`CreateBooking` (idempotency key, unique per user) snapshots seats and prices -> `PENDING` -> `ReserveSeats` (Seat Service inserts `PENDING_PAYMENT` rows in Postgres, durable, before any charge) -> `AWAITING_PAYMENT` -> Payment creates a card payment through the Ledger's API (idempotency key per booking, `bookingId` + `correlationId` in metadata) -> the Ledger captures (card) and posts -> signed webhook -> Payment matches it, republishes `LedgerTransactionPosted` and publishes `PaymentSettled` -> Booking triggers `ConfirmSeats` (conditional `PENDING_PAYMENT -> CONFIRMED`) -> `CONFIRMED` -> `BookingConfirmed` via outbox -> Notification sends signed QR ticket.

**State machines:** booking states include `PAYMENT_UNKNOWN`, `CONFIRMING_SEATS`, `COMPENSATING`, `REFUND_PENDING`, `REFUNDED` (no generic `FAILED`); payment states are `INITIATED`, `CAPTURE_PENDING`, `CAPTURED` (gateway), `SETTLED` (only after the matched ledger event), `FAILED`, `UNKNOWN`; refunds have their own states (`REQUESTED`, `PENDING`, `UNKNOWN`, `SETTLED`, `FAILED_ESCALATED`); `UNKNOWN` (uncertain) is always distinct from `FAILED` (definitive). A gateway timeout is retried with the same idempotency key, never a new payment. Full tables: spec section 4.4 and RFC 0002 section 5.

**Failure handling:**
- Payment fails definitively: conditional release of the reservation, booking `FAILED_PAYMENT`.
- Payment outcome unknown: reconcile by idempotency key; the expiry sweeper skips the reservation until resolved or the hard cap passes.
- Reservation expired/lost and payment settles: automatic 100% refund, notify user.
- Ledger webhook never arrives: timeout sweep queries the Ledger by booking reference, then confirms or cancels.
- Transient `ReserveSeats` failure before commit: Seat keeps the hold with its original TTL (RFC 0001 amendment 1). A commit whose outcome is unknown also puts the hold back to `HELD` at its original expiry, and Seat repairs Redis at once if the rows are visible (RFC 0001 erratum 7); Seat also finishes the reserve handoff when the caller hangs up (erratum 6).
- Crash mid-saga: recovery sweep resumes from persisted `saga_state` (lease owner, retry count, next retry time).
- Redis data loss, restart or failover: generation bump invalidates old holds; Postgres reservations are unaffected.
- Show changes: reschedule is deferred (`docs/deferred-scope.md`); a show on sale is not changed except that an admin may cancel it before it starts: every live booking is then refunded 100% with no fee (`ShowCancelled`, Booking section above); Seat refuses holds and reserves (`SHOW_NOT_BOOKABLE`). Seat still applies `show_version` to `show_state` and rejects an outdated `showVersion` in `ReserveSeats`.
- Booking crashes after Seat confirmed: recover by re-calling idempotent `ConfirmSeats` or consuming `SeatsConfirmed`.
- A confirm that cannot succeed (ticket conflict, missing ownership versions, Seat rejecting the request): the step is `STUCK` and alerted, the booking stays `CONFIRMING_SEATS`, nothing is refunded automatically, and there is no endpoint for it: an operator fixes the cause and requeues (RFC 0002 section 6.6).
- Booking still owed a refund (lost event): the refund obligation sweep reads Payment and writes the request again; it covers `COMPENSATING`, `REFUND_PENDING` and unsettled cancellations (RFC 0002 section 6.7).
- Admission is a lease (about 10 minutes, bound to user and show, not single-use); a failed hold or retry never consumes it.

**Tickets:** issued as signed QR codes by email on confirmation; nothing scans or redeems them. Wallet, the Ledger's own admin screens (SeatFlow's console shows a booking's provider records instead), door scanning, admin single-booking cancel, the top-up refund, show reschedule and the standalone Ledger load test are deferred (`docs/deferred-scope.md`).

**Refund slabs** (versioned data, admin-editable; a full policy snapshot, not just a version number, is stored on the booking; whole-booking cancellation only):

| Time before show | Refund |
|---|---|
| > 48 h | 90% |
| 12–48 h | 75% |
| 4–12 h | 50% |
| < 4 h or started | 0%, not cancellable |

At exactly 48 h or 12 h the refund is 75%; at exactly 4 h it is 50%. 100% automatic refund for payment taken but seats not confirmable, and for every live booking of a show an admin cancelled (fee 0). Cancel flow ("save, then free"): Booking commits the cancel decision in one transaction (booking `CANCELLATION_PENDING`, ticket voided, refund request queued through the outbox), then immediately releases the seat through Seat (idempotent conditional delete on `booking_id` + `ownership_version`, history row written; retried and alerted while `CANCELLATION_PENDING`), then marks the booking `CANCELLED`. The refund never gates the release. The refund then runs as its own tracked state machine (ledger refund transaction platform revenue account -> user, retries, `UNKNOWN` reconciliation, escalation); the ledger settlement event moves it to `SETTLED` and notifies. A stuck refund never blocks inventory. Audit record stores slab, refund amount, fee, trigger.

## 5. Events

Topics and partition keys: `booking.events` (bookingId), `seat.events` (showId), `payment.events` (paymentId), `catalog.events` (showId), `admin.actions` (target aggregate id), plus a dead-letter topic per consumer group. Kafka ordering is never a seat-locking mechanism.

Every event uses this envelope (do not deviate, do not add events without it):

```json
{ "eventId": "UUID", "type": "...", "version": 1, "producer": "...", "occurredAt": "...",
  "aggregateId": "...", "aggregateSeq": 0,
  "actor": {"id": "...", "role": "..."},
  "correlationId": "...", "causationId": "...", "traceId": "...", "payload": {} }
```

- Schemas are JSON Schema, versioned and compatibility-checked in CI. Make backward-compatible changes only; bump `version` for anything else.
- Failed messages retry with backoff, then go to the DLQ. The admin console replays with the original `eventId` (never bypassing the inbox), records who replayed and the result.
- Propagate `correlationId` and `traceId` on every hop (HTTP headers, event envelope, logs, ledger metadata).

## 6. Repository layout (monorepo)

Proposed layout; follow what actually exists in the repo if it differs and update this section.

```
/services
  /gateway          (Java; Dockerfile; API gateway)
  /catalog          (Java)
  /booking          (Java)
  /payment          (Java)
  /notification     (Java)
  /ledger           (Java; SeatFlow's fork of Ledger Platform V6, the payment provider; own Maven build)
  /seat             (Go; Dockerfile, builds seat and seat-cli)
  /waiting-room     (Go; Dockerfile)
  /audit            (Go; Dockerfile)
/web
  DESIGN.md         design direction of the customer site
  /site             (React customer site: src/{app,api,auth,components,data,lib,pages,styles}; lib/ is pure and unit-tested; own package-lock.json, exact versions)
    /admin          (React admin console: second Vite entry and separate bundle, src/{lib,pages})
/tests
  /contracts        shared HTTP fixtures for the Seat and provider APIs (stubs load them, e2e replays them); README.md
  /chaos            Maven module (profile `chaos`): Redis killed (data kept and wiped), Kafka killed and stopped, Booking, Payment and Seat killed mid-booking, on its own project `sf-chaos`; `run.sh` runs `/audit -verify` and both reconciliations after each scenario; README.md says what is not covered
  /e2e-checkout     Maven module (profile `e2e`): checkout, cancel, failure and contract-replay cases on the whole stack; pricing-e2e.json
pom.xml             Maven parent and reactor (Spring Boot 4.1.3, Java 21) for libs/events/java and libs/platform/java; services/ledger is not part of it
/libs
  /events           JSON Schema envelope, fixtures, Go module (seatflow/libs/events), Java module (libs/events/java, Maven), schema compat checker
  /platform         java/ (Maven artifact dev.seatflow:seatflow-platform, Spring Boot auto-configurations): web (correlation filter, request log, {code,message} errors), security (JWT resource server, AccessRule, SignedEndpoint, service tokens), PublicRead (anonymous GET/HEAD, opt-in per service), outbox (writer, relay), inbox (InboxGuard, EventReader, retry/DLQ error handler); src/test/resources/db/messaging.sql is each service's V1__messaging.sql
                    Go module (seatflow/libs/platform): logx (JSON logs), httpx (correlation/recover/request-log middleware), envx (envelope builder), authn (JWT/JWKS), admission (signed admission tokens), healthcheck (`-healthcheck` probe for distroless images), tracing (OpenTelemetry setup, `traceparent` helpers)
/deploy
  /compose          docker-compose.yml with profiles; docker-compose.loadtest.yml (override: static JWKS for Seat, Waiting Room and Booking, SEAT_DEV_SEED=1, higher hold concurrency, the load-test pricing file, a high tokenize limit; never part of core), docker-compose.realmail.yml (opt-in Gmail, only `make up-realmail`), docker-compose.e2e.yml (throwaway test stack: own ports and image tags), docker-compose.reconcile.yml (publishes ledger-service on loopback)
    obs/            collector, Tempo, Prometheus (alerts.yml and its promtool tests), Grafana provisioning and the dashboard
/loadtest           k6 scripts (hot-show.js, waiting-room.js, checkout.js), pricing-loadtest.json, invariants.sql, tokens/ (Go module: JWT + admission token minter), README.md, results/ (real runs only)
/tools              seed.sh (make seed), reconcile/ (Go module: post-load-test invariants + Redis-vs-Postgres check; -money: K1-K10; its integration test runs its own Postgres container)
                    checks/ (infrastructure + per-service smoke checks), demo/ (audit tamper demo), keycloak/ (dev user seeding), devkeys/ (admission key pair), ci/trivycoverage (CI: the offline Trivy listing covers Maven's dependencies), schema-compat.sh
/docs               spec, plans, ADRs, rfcs/, ledger/ (Ledger verification records, `provider-failure-tests.md`), deferred-scope.md
```

## 7. Local environment

- **Docker Compose profiles:** `core` (Postgres, Redis, Kafka + topics, Keycloak, MailHog, seat, waiting-room, booking, payment, notification, audit, catalog, gateway), `obs` (Prometheus, Grafana, Loki, Tempo, OTel collector; see below), `ledger` (the payment provider: ledger-service, gateway-simulator, its own Postgres `ledger-postgres` and networks `provider` and `provider-edge`; start with `make up-ledger`, which runs core plus ledger; the simulator's public tokenize connector is on `127.0.0.1:8095`, its internal port is never published). k6 runs outside Compose.
- **Memory budget is 16 GB total.** Do not start `obs` and `ledger` together with everything else unless needed. One Postgres container with a separate schema per service (the Ledger provider has its own Postgres container). If Kafka is too heavy, switch to Redpanda rather than trimming other services.
- **Database per service** means separate schemas and separate DB roles. Services must never query another service's schema.
- **Service images:** multi-stage Dockerfiles (`services/<svc>/Dockerfile`, build context = repo root because of the `replace` directives and the Maven reactor into `libs/`). Go: `CGO_ENABLED=0 -trimpath -ldflags "-s -w"`, `golang:1.26-bookworm` and `gcr.io/distroless/static-debian12:nonroot`, both pinned by digest. Distroless has no shell or curl, so each binary has a `-healthcheck` flag (GET `/readyz` on `LISTEN_ADDR`) used by the Compose healthcheck. Seat migrates as `seat_owner` on start (`SEAT_RUN_MIGRATIONS=1`, `SEAT_MIGRATE_DB_URL`) and then runs as `seat_app`. Host ports (bound to 127.0.0.1): `SEAT_HOST_PORT` 8090, `WAITING_ROOM_HOST_PORT` 8091; the Ledger's standalone stack publishes 8090 by default, which clashes with Seat: set `LEDGER_HOST_PORT` or do not run both (Keycloak/Postgres overrides: `KEYCLOAK_HOST_PORT`, `POSTGRES_HOST_PORT`). Services get explicit `environment:` entries, never the whole `.env`.
- **Audit container:** migrates as `audit_owner` on start (`AUDIT_RUN_MIGRATIONS=1`, `AUDIT_MIGRATE_DB_URL`) and runs as `audit_app` (`AUDIT_DB_URL`); host port `AUDIT_HOST_PORT` 8096 (127.0.0.1); volume `auditdata` at `/var/lib/audit` (checkpoint file); `AUDIT_CHECKPOINT_KEY_B64` from `.env`; 128 MB.
- **Observability (profile `obs`, `deploy/compose/obs/`):** `make up-obs` is core plus `obs` with tracing on (`OTEL_ENDPOINT`, `OTEL_JAVA_ENABLED`, `GRAFANA_BASE_URL`); add the ledger with `make up-ledger` first (a later `make up` or `up-ledger` recreates the services with tracing off, so run `up-obs` last). `make smoke-obs` checks scrapes, one request's log and its trace. Grafana `127.0.0.1:3000` (`GRAFANA_HOST_PORT`, user `admin`, random `GRAFANA_ADMIN_PASSWORD` added by `make env`), Prometheus `127.0.0.1:9090` (`PROMETHEUS_HOST_PORT`); Tempo, Loki and the collector publish nothing. Datasource uids `prometheus`, `loki`, `tempo`. Logs come from Docker's JSON log files (the eight SeatFlow services set the `json-file` driver, rotated at 20 MB x 3; the collector runs as root with `/var/lib/docker/containers` mounted read-only), only JSON lines with a `service` field. The collector drops database spans without a parent (outbox polls, sweeps) and probe and scrape spans. Audit API items carry `links.trace` and `links.logs` while `GRAFANA_BASE_URL` is set. 24 h retention; 1.2 GB of `mem_limit`; never run it during a load test. One provisioned dashboard, "Seat contention" (`obs/grafana/dashboards/seat-contention.json`, contention row, business row, alert list), and three alerts (`obs/alerts.yml`: `AuditChainBroken`, `DoubleBookingAttempt`, `StuckBookings`), shown in Prometheus and Grafana; there is no Alertmanager or notification channel. `make test-alerts` runs their promtool tests (`obs/alerts_test.yml`); `make lint` runs it when Docker is available.
- **Java service images:** build `maven:3.9-eclipse-temurin-21`, run `eclipse-temurin:21-jre-alpine` (both pinned by digest), uid 10001, healthcheck `wget` on `/actuator/health/readiness`, `JAVA_TOOL_OPTIONS=-XX:MaxRAMPercentage=60 -XX:+UseSerialGC -Xss512k`, `stop_grace_period` 45s (graceful shutdown). A new Java module's POM must be added to every Java Dockerfile, and a module excluded in `.dockerignore` cannot be copied. The gateway takes `KEYCLOAK_ISSUER`, `KEYCLOAK_JWKS_URL`, `REDIS_PASSWORD` (`REDIS_HOST`, `REDIS_PORT`), `GATEWAY_ALLOWED_ORIGINS` and `CATALOG_URL`, `SEAT_URL`, `WAITING_ROOM_URL`, `BOOKING_URL` (Compose service names by default); 512 MB. Catalog takes the same `CATALOG_DB_*` variables, `KAFKA_BROKERS`, Keycloak URLs, `TMDB_API_KEY` (optional, only in `.env`) and `CATALOG_SEED_REPUBLISH`; host port `CATALOG_HOST_PORT` 8098. Variables per service (`<SVC>` = `BOOKING`, `PAYMENT`, `NOTIFICATION`): `<SVC>_DB_URL` and `<SVC>_MIGRATE_DB_URL` (JDBC URLs without credentials), `<SVC>_DB_PASSWORD` and `<SVC>_MIGRATE_DB_PASSWORD` (users default to `<svc>_app` and `<svc>_owner`; override with `<SVC>_DB_USER`, `<SVC>_MIGRATE_DB_USER`), `KEYCLOAK_ISSUER`, `KEYCLOAK_JWKS_URL`, `KAFKA_BROKERS`; Booking also needs `TICKET_KEYS_JSON_B64` (ticket signing key ring, Ed25519, base64 JSON; `make env` generates it via `tools/devkeys -ticket`, never committed; the service stops at startup without a valid ring); Booking also `SEAT_BASE_URL` (Seat's internal reservation API, default `http://seat:8080`) and `PAYMENT_BASE_URL`. Notification also `BOOKING_BASE_URL` (default `http://booking:8080`), `SMTP_HOST`, `SMTP_PORT` (default `mailhog:1025`) and `MAIL_FROM`. MailHog (pinned by digest, 64 MB) keeps mail in memory with no cap (many mails get it killed and restarted empty); only its web UI is published, `127.0.0.1:8025` (`MAILHOG_HOST_PORT`). MailHog is the default everywhere. Real delivery is opt-in only: `make up-realmail` adds `docker-compose.realmail.yml` (Notification to `smtp.gmail.com:587`, STARTTLS, `SMTP_USERNAME`/`SMTP_PASSWORD`/`SMTP_AUTH`/`SMTP_STARTTLS`, from `GMAIL_ADDRESS`/`GMAIL_APP_PASSWORD` in `.env`) and runs the seed script with `real` for Keycloak's mails; with SMTP login on, Notification refuses reserved test domains (`UNDELIVERABLE`). `make mail-guard` (run by `smoke`, `web-e2e`, `test-int`, `loadtest`) fails on a stack that sends real mail. Seat and Waiting Room also take `SEAT_RESERVATION_CALLERS` and `WAITING_ROOM_REVOKE_CALLERS` (comma-separated client ids for their internal routes, default `seatflow-booking`). Flyway migrates as the owner on start. Host ports (127.0.0.1): `BOOKING_HOST_PORT` 8092, `PAYMENT_HOST_PORT` 8093, `NOTIFICATION_HOST_PORT` 8094. Payment additionally gets `PROVIDER_BASE_URL` (`http://ledger-service:8080`), `PROVIDER_API_KEY` (= the Ledger's first `LEDGER_MERCHANT_SECRET_KEYS` entry) and `PROVIDER_WEBHOOK_SECRETS` (= `LEDGER_WEBHOOK_SECRETS`), always set because Payment refuses to start without them; `make env` generates each pair from one value. With `core` alone Payment starts (readiness is Postgres only) and its provider calls fail as unavailable until the `ledger` profile is up; `tools/checks/payment.sh` needs `make up-ledger`.
- **Java tracing and metrics:** the images carry the OpenTelemetry Java agent (`/app/otel.jar`, `OTEL_AGENT_VERSION` in each Java Dockerfile; keep it at least as new as the `opentelemetry-api` of the Boot BOM). Compose adds `-javaagent:/app/otel.jar` to their `JAVA_TOOL_OPTIONS`; it does nothing unless `OTEL_JAVA_ENABLED=true` (then traces go to `OTEL_ENDPOINT`, OTLP http). `GET /actuator/prometheus` needs no token (counts only, loopback ports). The relay sends the `traceparent` stored in the outbox row as a Kafka header. The agent replaces any `traceparent` header an HTTP client set, so a client that works for a stored trace id (sweeps, saga steps) wraps its send in `Traces.join(traceId)`.
- **Website (`web/site`, Node >= 22.22; CI uses 24):** `make web-env` writes `web/site/.env.local` (gitignored) with the simulator's publishable key as `VITE_LEDGER_PUBLISHABLE_KEY`, plus `VITE_API_URL`, `VITE_KEYCLOAK_AUTHORITY` or `VITE_TOKENIZE_URL` only where the env file sets `GATEWAY_HOST_PORT`, `KEYCLOAK_HOST_PORT` or `SIM_PUBLIC_HOST_PORT`; otherwise those default to the local stack (`web/site/.env.example`). `make web-dev` serves `http://localhost:5173`, the origin the gateway, Seat, Keycloak and the simulator allow (start the stack with `make up`, or `make up-ledger` to pay). `make web-e2e` runs the Playwright flows in `web/site/e2e` (sign up, open the verification link and reset the password, both read from MailHog; book two seats and check that the card number went only to the tokenize route; cancel with a 90% refund until "Refunded") as `customer1` against the running stack (`make up-ledger seed` first); it starts the dev server itself, or reuses one on 5173 outside CI. Outside CI the web targets keep the npm cache, Playwright browsers and temp files under `.tmp/dev-cache`.
- `make test-int` stops the service containers (seat, waiting-room, booking, payment, notification, audit, catalog, gateway) while it runs and restarts them: sweepers, the generation manager and relays would otherwise race the integration tests on the same Postgres/Redis.
- Secrets come from environment variables. Never commit secrets, TMDB API keys, or Keycloak admin credentials.
- Keycloak clients: one per Java service (`seatflow-booking|payment|notification`, client credentials only, role `service`, secrets `<SVC>_CLIENT_SECRET`, passed to the service as `SEATFLOW_SECURITY_CLIENT_*`); `seatflow-svc` stays for smoke checks and tests. The realm is imported only into an empty database, so a realm change needs `make reset`. Self-registration (Keycloak's pages, brute-force protection on) is also set on every `make up` by `tools/keycloak/seed-dev-users.sh`: the default group `customers` gives new accounts the role `customer`; every user created after that group exists joins it, service accounts too, so declare service clients in the realm JSON. The same script turns on e-mail verification and password reset (links live 30 minutes; the four dev users are marked verified), sets Keycloak's SMTP (MailHog; Gmail only when passed `real`, so any run without it switches back) the post-logout redirect of the `seatflow-admin` client (`http://localhost:5174`) and the `seatflow` login and e-mail themes (`deploy/compose/keycloak/themes`, mounted read-only; the login theme is CSS and messages only, no templates; the e-mail theme has its own HTML templates in the design of Notification's mails, change the two together; `web/DESIGN.md`).

### Commands

The commands below are the intended conventions. If a target does not exist yet, create it (a root `Makefile` is preferred) rather than inventing ad hoc invocations, and update this section.

```
make up            # core profile: Postgres, Redis, Kafka (+topics), Keycloak (+dev users), MailHog, seat, waiting-room, booking, payment, notification, audit, catalog, gateway (images are built)
make up-realmail   # core plus ledger sending REAL mail through Gmail (GMAIL_* in .env); a person's own use only, never automated
make mail-guard    # fail if the running stack sends real mail
make up-obs        # core plus the obs profile, tracing on
make smoke-obs     # tools/checks/obs.sh (needs make up-obs)
make test-alerts   # promtool unit tests of the three alert rules (Docker)
make web-env       # write web/site/.env.local (the card simulator's publishable key, and moved ports)
make web-dev       # npm ci, then the customer site on http://localhost:5173
make admin-dev     # npm ci, then the admin console on http://localhost:5174/admin/ (not beside a running web-dev)
make web-check     # npm ci, then web lint, typecheck, unit tests and build (site and console)
make web-e2e       # Playwright sign-up, book and cancel flows on the running stack (make up-ledger seed first)
make seed          # create missing shows now and send every upcoming show to Seat again (make up first)
make down          # stop (keeps data)
make reset         # stop and delete data volumes
make smoke         # infrastructure + per-service checks (tools/checks/*.sh)
make audit-demo    # tools/demo/audit-tamper.sh: hand-edits one audit row as audit_owner, the verifier must report HASH, then restores it (needs make up and a row, e.g. from make smoke); HOLD=seconds keeps the edit so the running service alerts
make test          # Go (all modules in GO_MODULES) + Java unit tests (RACE= to disable -race without a C compiler)
make lint          # gofmt, go vet (all Go modules), shell syntax, compose validation
make test-int      # Go integration tests (-tags integration) against the running stack (pauses the service containers meanwhile), then mvn -B verify (Java *IT use Testcontainers, so Docker is required)
make test-chaos    # failure tests on a throwaway stack (project sf-chaos, deploy/compose/docker-compose.chaos.yml, ports 3xxxx, about 15 min a pass and 8 GB): CHAOS_PASSES=3 (the bar), ONLY=redis|kafka|crash; known limit it reports: after a Redis restart with its data kept, a user whose booking confirmed during the outage is refused holds on that show (409 ACTIVE_HOLD_EXISTS, the stale uhold key) until its TTL, about 7 minutes
make test-e2e      # end-to-end cases, both reconciliations, /audit -verify and the contract replay on a throwaway stack (project sf-e2e, env .tmp/e2e.env, its volumes are deleted first; needs free RAM for one full stack; MAVEN_ARGS passes Maven flags)
make schema-compat # event schema backward-compatibility vs BASE (default origin/main)
make loadtest      # k6 (outside Compose) on the hot show: SCRIPT=hot-show.js|waiting-room.js|checkout.js, VUS=, RAMP_S=, HOLD_S=; needs the loadtest override up and a seeded show (checkout.js also the ledger profile and a throwaway project, loadtest/README.md; results in loadtest/results/); k6 must be installed
make reconcile     # loadtest/invariants.sql + Redis-vs-Postgres comparison (Postgres wins, nothing repaired); exit 1 on any discrepancy, 2 if it could not run; SHOW=id limits the Redis comparison
make reconcile MONEY=1  # money and booking invariants K1-K10 (RFC 0002 section 13); needs core + ledger up and traffic drained; the tool exits 0/1/2, make shows it in `Error N`
```

`reconcile MONEY=1` reads the `seat`, `booking` and `payment` schemas with the SELECT-only role `reconcile_ro` (`RECONCILE_DB_PASSWORD`, or `RECONCILE_DB_URL`) and the provider only through `/v1/reports/*` with `PROVIDER_API_KEY`. It first publishes `ledger-service` on `127.0.0.1:8097` (`docker-compose.reconcile.yml`; the next `make up-ledger` removes the port); with `PROVIDER_API_URL` set (environment or env file) it touches no container. For a second stack set `SEATFLOW_PROJECT`, `SEATFLOW_ENV_FILE` and `SEATFLOW_COMPOSE_OVERRIDE` as for `tools/lib.sh`; the env file supplies the passwords, `POSTGRES_HOST_PORT`, `PROVIDER_API_KEY` and `RECONCILE_LEDGER_HOST_PORT`. A larger `RESERVE_HARD_CAP` than Seat's default 15m must be set for the tool too. The role is created only when the Postgres volume is first initialised, so an existing stack needs `make reset`. A provider answer that is partial or in doubt (a run not `COMPLETED`, still 429 after retries, an unreadable page) is exit 2, never clean. Ledger postings newer than the database snapshot are not compared, and a run that left any out is exit 2 at best. `make` reports the tool's exit code only in its `Error N` message (its own status is 2 for both 1 and 2); scripts that need it run the built tool (`.tmp/reconcile.exe -money`). K10 lists every escalated payment, escalated refund and quarantined webhook. Nothing in the code clears `payment.escalated_at` or sets `webhook_quarantine.handled_at`, so a resolved one keeps the run at exit 1 until an audited operator acknowledge path exists (not built). `reconcile_ro` has SELECT on whole tables of the three schemas, contact data, `card_token` and webhook `raw_body` included (the tool selects none of them): column grants cannot be set before the tables exist, so treat its password like an app password.

`make up-ledger` (core plus the ledger profile) and `make smoke-ledger` (provider checks, `tools/checks/ledger.sh`; needs the ledger profile up) exist, and `make -C services/ledger failure-test` runs the provider failure suite (`services/ledger/failure`, its own Compose project `t17fail`, kills containers on purpose, about 16 min and 2 GB, never touches the `seatflow` project); `smoke` stays core only. A second stack beside the first uses `SEATFLOW_ENV_FILE`, `SEATFLOW_PROJECT` and `SEATFLOW_COMPOSE_OVERRIDE` (honoured by `tools/lib.sh` and every Makefile compose target; `deploy/compose/docker-compose.e2e.yml` is such an override); the Compose file hard-codes the `seatflow/*:dev` image tags and the Redis 6379 / Kafka 9092 host ports, so an override must change them. `make env` must have run once for the ledger secrets (`down`, `reset`, `ps`, `logs`, `smoke` and `test-int` run it first). The Ledger's standalone stack has its own targets: `make -C services/ledger env up smoke-test`, then `make -C services/ledger down` (also deletes its data volumes).

Makefile recipes use `.RECIPEPREFIX := >` (not tabs); run `make` from Git Bash.

Per-language defaults: Go: `go test ./...`, `go vet ./...`, `golangci-lint run`, `govulncheck ./...`. Java: Maven from the repo root (`mvn -B verify`; `*Test` = unit, `*IT` = integration with Testcontainers); `libs/events/java` also builds alone; no wrapper yet.

## 8. Coding conventions

**General**
- Small, focused changes. One concern per commit. Do not mix refactors with behavior changes.
- No new dependency without a reason stated in the PR/commit. Prefer the standard library in Go.
- Structured JSON logs only, always with `traceId` and `correlationId`. No `println`/`fmt.Println` debugging left behind.
- Timeouts on every outbound call. Retries only on idempotent calls, with exponential backoff and jitter.
- Handle graceful shutdown (drain in-flight requests and consumers) in every service.

**Go (Seat, Waiting Room, Audit)**
- Hot path code is latency-sensitive: avoid per-request allocations where it is easy to, no blocking calls without context deadlines, always pass `context.Context`.
- Redis scripts live in versioned `.lua` files with unit tests; do not inline them as scattered strings.
- Table-driven tests. Run with `-race`.

**Java (Spring Boot)**
- Resilience4j for circuit breakers and bulkheads on outbound calls.
- Booking state transitions go through the state machine only; never set `status` directly.
- Optimistic locking via the `version` column on `booking`.
- Flyway (or Liquibase, whichever is in use) for schema changes; never edit an applied migration.

**Database**
- Migrations are forward-only and backward-compatible with the previous app version (rolling updates).
- The outbox table is written in the same transaction as the business change. A separate relay publishes to Kafka.

**API**
- Validate all input; enforce the 6-seat cap and per-user active-hold cap server-side.
- Object-level ownership checks on every resource fetch/mutate.

## 9. Testing requirements

| Level | Scope | Tools |
|---|---|---|
| Unit | refund slabs, seat Lua script, state machines | Go testing, JUnit |
| Integration | each service with real Postgres/Redis/Kafka | Testcontainers |
| Contract | event schemas, API compatibility | schema checks, shared fixture files replayed against the real service |
| E2E | booking, cancellation | Playwright, scripts |
| Chaos | Redis loss, Kafka outage, crash mid-saga (delivered: `make test-chaos`, `tests/chaos`; payment timeout is covered by the provider failure suite) | `docker kill` on a throwaway Compose project, Java ITs + k6-free traffic |
| Load | 10k VUs on one hot show, then invariant check | k6 |
| Invariants | zero duplicate seats, ledger balanced, every CONFIRMED booking has a payment | reconciliation job, SQL |

Rules:
- Any change to the seat hold script, saga transitions, refund calculation, or audit chain requires tests in the same change.
- **Load-test pass condition:** reconciliation reports zero discrepancies after the spike, in addition to latency targets (hold p99 < 150 ms; 99.9% of confirmed bookings have a ledger entry).
- Never weaken or delete a test to make a build pass. If a test is wrong, explain why and fix it.
- Do not mock the thing being verified. Concurrency and consistency tests use real Redis and Postgres.

## 10. Observability and audit

- Audit (business history) and operational telemetry (logs/traces/metrics) are separate systems. An audit event must link to its trace and logs in Grafana via `traceId`.
- Audit Service consumes all topics and admin actions, **including denied and failed requests**.
- Built: trace and log correlation, one dashboard (seat contention) and three alerts (audit chain broken, double-booking attempt, stuck bookings). SLO burn and DLQ growth alerts, the other dashboards and Alertmanager are cut (`docs/deferred-scope.md`); the two bullets below describe the target.
- Stack: Loki (logs), Tempo (traces, via OpenTelemetry), Prometheus (metrics), Grafana (dashboards: Business, Seat contention, Saga health, Infrastructure).
- Alert on: SLO burn, double-booking attempts caught by the constraint, stuck sagas, DLQ growth, audit-chain breaks.
- Reconciliation job verifies every CONFIRMED booking has a matching seat row and ledger transaction. Postgres seat rows win any disagreement.

## 11. Security

- Keycloak OIDC + PKCE. Roles: `customer`, `admin`, `support`.
- Admin console is an unlinked `/admin` route with a separate bundle, short sessions, and re-auth for sensitive actions. Hiding is not the control; RBAC is. Every admin action is audited.
- Signed admission tokens for hot shows; Seat Service rejects holds without a valid one.
- CI scans: Trivy, govulncheck; OWASP dependency-check is not in CI yet (sub-project 3, Task A7). Do not suppress findings without a written reason.

## 12. Ledger payment provider (`services/ledger`)

SeatFlow's own fork of Ledger Platform V6 (separate from the owner's main Ledger). It is treated as an external payment provider ("Razorpay + bank"): SeatFlow calls its public API with a secret API key and receives signed webhooks; no shared database, queue or topic. Contract and details: RFC 0002 section 9. Changes needed before/during integration:

1. Partial refunds referencing the original charge, capped so total refunds never exceed the payment.
2. `bookingId` and `correlationId` in transaction metadata and in the webhook.
3. Merchant payments API (create card payment, status, refund) with API-key auth, idempotent and keyed by booking ID, reusing the existing posting logic.
4. Signed webhooks with retries, replacing the planned Kafka bridge. Payment republishes results onto SeatFlow's Kafka.
5. No single-instance replication-slot processor on the path: webhooks are delivered by a `SKIP LOCKED` poller that scales horizontally.
6. Dead-letter and escalation path for work stuck mid-compensation (void, refund, webhook).
7. Resolve known money-flow issues from its `BUG_REPORT`. Run its chaos suite once on the untouched baseline, then write new, smaller failure tests for the kept payment path; they must pass before SeatFlow integrates with it.
8. Standalone ledger load test and revenue-account sharding: deferred (`docs/deferred-scope.md`); the checkout load run exercises the Ledger.
9. No Ledger web app or admin view (deferred, `docs/deferred-scope.md`): the web app, `fx-service` and `holds-service` are removed, and no customer name or email is sent to the Ledger. SeatFlow's own console shows a booking's provider records, read through the public API (section 2, Payment).

The `gateway-simulator` gets card tokenization (the only public route), authorize/capture/void/refund and failure modes. Upstream demo credentials are removed before the folder is pushed. Changes to the fork are commits in this repo; say so when a change touches it, and ask before changing its public API or webhook contract.

Built so far (sub-project 3, Part B): merchant API-key authentication with the legacy API off (`LEDGER_API_LEGACY_ENABLED=false` in Compose), `POST /v1/payments`, status, resolve, refunds (cumulative cap enforced atomically in the posting), signed webhooks with retries and a dead-letter state, tracked voids, `GET /v1/reports/transactions|integrity` (`fresh=true` answers 429 `RECONCILIATION_RUNNING` while another run is in flight), and a card-gateway client with recovery sweeps against the simulator. Flyway callback `afterMigrate__protect_schema_history.sql` revokes writes on `flyway_schema_history` from `ledger_app` when that role exists. The simulator's tokenize limit per client address is `SIM_TOKENIZE_PER_MINUTE` (30) and `SIM_TOKENIZE_BURST` (10); the e2e and load-test overrides raise it. Contract fixtures: `tests/contracts/provider`. Failure tests: `services/ledger/failure` (nine scenarios, three consecutive passes recorded in `docs/ledger/provider-failure-tests.md`); the opt-in `FailPoint` process kill needs `ledger.failpoints.enabled=true` and is never set in a deployment file.

## 13. Build order

Each sub-project gets its own plan and implementation cycle. Work in this order and do not start a later phase while an earlier one lacks its tests:

1. Foundation: monorepo, Compose, Kafka, Redis, Postgres, Keycloak, shared event envelope, JSON Schema CI checks, CI skeleton.
2. Seat Service + Waiting Room (Go) with an early k6 test. Gate: write the Seat Ownership and Concurrency RFC first (`docs/rfcs/`).
3. Booking, Payment, Ledger integration (Java): checkout saga, refund saga, slab policy, ticket issuance. Gate: write the Booking and Payment Saga RFC first.
4. Audit Service + operational logging (per-aggregate hash chains, checkpoints, Loki, Tempo, trace links).
5. Catalog + TMDB seeding.
6. Customer website.
7. Hidden admin console (audit search, booking trace, DLQ replay, refund policy, show management).
8. Chaos tests, final 10k-user load test on Compose with published results.

The hot path comes first on purpose: a slip in UI work must not undermine the core deliverable.

## 14. CI/CD

GitHub Actions free tier: lint, test, build, scan. Pushing images to GHCR is not in CI yet. Keep jobs fast and cache dependencies.

Jobs in `.github/workflows/ci.yml` (runs on pushes to `main` and on pull requests):

- `go` (vet, gofmt, race tests, govulncheck per module), `java` (`mvn -B verify` at the root, unit and Testcontainers tests, then `test-compile` of `tests/e2e-checkout`), `web` (in `web/site`: `npm ci`, lint, typecheck, unit tests, build; Node 24, no backend), `schema-compat` (pull requests), `compose-smoke` (`make test-alerts up-ledger smoke smoke-ledger`, then `make seed web-e2e` (the browser flows; the Playwright report is uploaded on failure), then the ledger profile is stopped, then `make test-int`; 75 min timeout).
- `ledger`: the Ledger's `mvn verify` and `check-no-literal-secrets.sh`, on `main` and when `services/ledger/**`, `tests/contracts/provider/**` or the workflow changed. CI has no literal list, so only the pattern layer of the secret check runs there.
- `test-e2e`: `make test-e2e`, on pushes to `main` only, 60 min timeout, tears the `sf-e2e` stack down. Added 2026-12-13; it has not run in CI yet.
- `scan`: Trivy over the repository, offline for Maven. It first runs `mvn package` for every Maven build, then `tools/ci/trivycoverage` fails the job if the listing lacks a dependency Maven resolves. A new Maven build must be added to that loop.
- `scan-images`: Trivy over all ten images (eight SeatFlow, two Ledger). A new service image must be added to the matrix.
- `dependency-check`: OWASP dependency-check on both Maven builds, fails at CVSS 7. It needs the `NVD_API_KEY` repository secret; without it the job is **skipped** (never passed) and `gates` raises a warning. A suppression needs a written, dated reason.

## 15. External data

- Movie data comes from the TMDB free API, cached locally. Non-commercial use with attribution; show the TMDB attribution in the UI. Never commit an API key.
- Venues, screens, and shows are generated by the seed script, not hand-entered.

## 16. How to work here

- **Plan before large changes.** For anything touching a saga, the seat Lua script, the audit chain, or money flow, outline the approach and the failure modes first.
- **Think in failure modes.** For each change, ask: what if this message is duplicated, reordered, or lost; what if the process crashes right here; what if Redis or Kafka is down.
- **Ask before** changing an invariant in section 3, the event envelope, the refund slab defaults, DB grants on the audit role, or the Ledger's public contract.
- **Do not** claim a feature works without running its tests. Say what you ran and what passed. If you could not run something (e.g. no Docker available), say so plainly.
- **Do not** add features outside the spec or the non-goals list. Note ideas in `docs/` instead.
- Keep this file current: when architecture, commands, or layout change, update the relevant section in the same change.
