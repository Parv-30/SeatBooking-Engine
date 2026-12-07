# Booking, Payment, Notification and Ledger Integration: Part B Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking. Part A of `2026-12-07-booking-payment-ledger.md` must be finished first (Ledger order there: A1, A2, A2c, A2b). Where Part A names "Task Bn", it means its outline row: see the "Task order" table below.

**Goal:** Turn the Ledger fork into SeatFlow's payment provider and build Booking, Payment and Notification on it, so that a ticket exists only if the Ledger recorded the payment and every refund is tracked to settlement or escalation.

**Architecture:** Contracts first, then the provider (card simulator, merchant API, webhooks), proven by a failure-test gate, then Payment, then Booking (tickets before the checkout saga), Notification, reconciliation and end-to-end tests. State machines are pure decision tables applied under row locks; every remote call is an idempotent step run after commit by a lease holder.

**Tech Stack:** Java 21, Spring Boot 4.1.x, Spring JDBC (SeatFlow services), JPA plus JdbcTemplate (Ledger, as it is today), Flyway, Spring Kafka, Resilience4j, Testcontainers, Postgres 16, Kafka KRaft, k6, Go (reconcile, devkeys), React (Ledger admin view only).

**Spec:** `docs/rfcs/0002-booking-and-payment-saga.md` (revision 3 as of commit `17505b7`, which includes the R1 and R2 fixes below). Section numbers written as "RFC 5.1" refer to it. Decisions: `.superpowers/sdd/sp3/decisions.md` (D1 to D18). Rules: `CLAUDE.md`.

## Global Constraints

All Global Constraints of Part A apply unchanged. In addition:

- A booking is `CONFIRMED` only through `PaymentSettled`, published only after a verified webhook or the authenticated status query is matched (RFC 5.2). A create response or a timeout never settles and never fails.
- Uncertainty never compensates. Only an answer in a closed list or a passed hard deadline does.
- Closed "no money moved" list for a provider payment: object `status=failed`, `422 CAPTURE_DEADLINE_PASSED`, `422 INVALID_TOKEN`, `409 REFERENCE_TOMBSTONED`. Closed "no payment exists" list for Booking to Payment: `409 BOOKING_CLOSED`, `409 PAY_BY_EXPIRED`.
- Keys: `booking:{bookingId}:charge`, `refund:{bookingId}`, `refund:{bookingId}:topup`, `topup:{topupId}`, gateway `{objectId}:{operation}:{attemptNo}`, ledger postings `pay:{id}`, `rfnd:{id}`, `tpup:{id}`.
- Timers: `pay-margin` 60 s, `flag-lead` 45 s, `unknownDeadline = reservedUntil + 15 min - 60 s`, `reserve_deadline = created + 10 min`, lease 30 s, tick 1 s (payment and webhook work) or 5 s (rest), back-off `500 ms * 2^n` with 25% jitter capped at 30 s (checkout) or 5 min (refunds, voids, webhooks).
- Wallet: top-up 10000 to 1000000 paise, balance at most 2000000 paise, configurable, top-ups only.
- Scan window: show start -2 h to +4 h, inclusive, configurable.
- Slabs: `t > 48 h` 90; `12 h <= t <= 48 h` 75; `4 h <= t < 12 h` 50; else 0 and not cancellable.
- Task 17 is the gate: Task 22 and later start only after it passes, so no SeatFlow service integrates with the provider before then.
- After every Ledger task, `bash services/ledger/check-no-literal-secrets.sh` (from A2) and A2's `smoke.sh` (standalone stack, legacy API on by default) still pass. No literal secret and no `${...SECRET...:default}` or `${...PASSWORD...:default}`, even an empty default, in `services/ledger` main resources, compose or scripts; merchant, webhook, publishable and service keys have no fallback (test values live in test resources). Upstream demo credential values never appear in a tracked file or report.
- Name and email: only in `booking`, `payment`, `wallet_topup`, `provider_payment`, `provider_topup`. Never in logs, events, webhooks, ledger metadata or descriptions, merchant API responses or reports.
- A `status` column of a booking, payment, refund or top-up is written only by store methods that apply a state-machine decision (enforced by an architecture test per service).
- R1: `ledger.outbox.enabled=false` disables the outbox insert **and** the `OUTBOX_MISSING` reconciliation check and stale-outbox scan.
- R2: a refund rejected for its amount stores Payment's **recomputed** amount in `amount_paise` (the requested value goes to `requested_paise` for audit); a retry pays only the recomputed amount.

## Conventions used by every task

- Java packages: `dev.seatflow.{booking,payment,notification,platform}`; Ledger stays `com.ledger.{ledgerservice,gatewaysimulator}`. Paths below written `booking:…/X.java` mean `services/booking/src/main/java/dev/seatflow/booking/X.java`; `booking-test:…` the same under `src/test/java`. `payment:`, `notification:` alike. `ledger:…` means `services/ledger/ledger-service/src/main/java/com/ledger/ledgerservice/…`; `sim:…` means `services/ledger/gateway-simulator/src/main/java/com/ledger/gatewaysimulator/…`.
- `*Test` = unit (surefire), `*IT` = integration with real Postgres/Kafka (failsafe, Testcontainers).
- `NF` below means `-Dsurefire.failIfNoSpecifiedTests=false -Dfailsafe.failIfNoSpecifiedTests=false`. Run from Git Bash at the repo root.
- SeatFlow run: `mvn -B -pl services/<svc> -am verify -Dtest='<Unit>' -Dit.test='<IT>' NF`. Ledger run: `mvn -B -f services/ledger/pom.xml -pl <module> -am verify -Dtest='<Unit>' -Dit.test='<IT>' NF`.
- TDD for every task: write the listed tests, run them and see them fail for the stated reason, implement, run them green, then run the whole module (`mvn -B ... verify`) and `make lint`, then commit. Never edit an existing test to make it pass without saying why in the commit body.
- Every commit ends with the trailer `Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>`.
- Alerts are a counter `seatflow_alert_total{code}` plus one `ERROR` log line with `alert=<code>`; tests assert the counter.
- Crash tests inject failure through a package-private hook interface (`CrashHooks`, no-op bean by default) that throws at the named point, then run the recovery sweep by calling its method directly.
- Time is read from the database (`SELECT now()`) for deadline decisions; unit tests of pure logic take an `Instant` parameter.

### Names consumed from Part A (check the built code first)

If a built name differs, keep this plan's behaviour and use the built name.

```java
// dev.seatflow.platform.outbox
record EventDraft(String type, String aggregateId, Actor actor, String causationId, Object payload)
void OutboxWriter.add(EventDraft draft, String topic, String key)          // Propagation.MANDATORY
// dev.seatflow.platform.inbox
boolean InboxGuard.once(String consumer, UUID eventId, Runnable change)    // joins a running transaction
class ImpossibleEventException extends RuntimeException                    // 3 attempts, then <group>.dlq
// dev.seatflow.platform.security
String ServiceTokenProvider.token()
```

Producer names are `booking-service` and `payment-service`.

## Task order

| Tasks | Content | Part A outline row |
|---|---|---|
| 1-2 | Contracts | B1 |
| 3-5 | Card gateway simulator | B4 |
| 6-9 | Ledger posting changes, merchant auth, webhooks, wallet payments | B2, B5 |
| 10-14 | Card payments, voids, refunds, top-ups, reports | B2, B3 |
| 15-16 | Compose profile, env, smoke | B6 |
| 17 | **Gate:** provider failure tests | B15 |
| 18-20 | Ledger load test, admin view | B6, B16 |
| 21 | Platform additions (leases, back-off, admin guard) | - |
| 22-28 | Payment service | B7 |
| 29-31 | Booking core and reserve | B8, B9 |
| 32 | Tickets | B11 |
| 33-35 | Checkout saga | B9 |
| 36-38 | Cancellation and show changes | B10 |
| 39 | Notification | B12 |
| 40-43 | Reconciliation, end-to-end, chaos, documents | B13, B14 |

Dependencies: 1 before 2, 7, 22, 29. 3 -> 4 -> 5. 6 needs 3 (failsafe plugin). 6 -> 7 -> 8 -> 9 -> 10 (10 also needs 5) -> 11 -> 12 -> 13 -> 14 -> 15 -> 16 -> 17. 18-20 need 16. 21 needs A5. 22 -> 28 need 17 and 21. 29 -> 31 need A3, A6, 21. 32 needs 29. 33-35 need 28 and 32. Then 36 -> 37 -> 38 -> 39 -> 40 -> 43.

---

# Contracts

### Task 1: Event payload schemas and fixtures

**Files:**
- Create: `libs/events/schema/payloads/{booking,payment,admin}.<kebab-type>.v1.json` for every new type below; `libs/events/fixtures/payloads/valid/<Type>.json`, `invalid/<Type>.missing-required.json`, `invalid/<Type>.pii.json`
- Modify: `libs/events/payload.go`, the Java `PayloadValidator` registry (A4), the four existing `booking.*` schemas (optional properties only), `catalog.show-upserted.v1.json` (optional `startsAtUtc`)
- Test: `libs/events` payload tests, `PayloadValidatorTest`

**Interfaces:**
- Produces: the payload contract every later task uses. Common types: ids are strings matching `^[A-Za-z0-9_.:-]{1,128}$`; amounts are integers `>= 0` in paise; `currency` is `"INR"` except `postedCurrency` (`^[A-Z]{3}$`); times are `date-time`.
- Every new schema: `"additionalProperties": true`, and under `properties` `"cardNumber": false, "pan": false, "cvv": false, "cvc": false, "cardToken": false, "email": false, "name": false, "contactEmail": false, "contactName": false, "token": false`.

| Type (topic) | Required | Optional |
|---|---|---|
| `BookingCreated` (booking) | bookingId, showId, showVersion, seatIds[1..6], amountPaise, currency | |
| `BookingAwaitingPayment` | bookingId, showId, reservedUntil, payBy | |
| `PaymentRequested` | bookingId, method `CARD|WALLET`, amountPaise | showId |
| `PaymentUnknown` (existing) | bookingId | showId |
| `PaymentResolved` (existing) | bookingId | showId, resolution `FAILED|ABANDONED` |
| `BookingConfirmed` (existing) | bookingId | showId, amountPaise, paymentId |
| `TicketsIssued` | bookingId, showId, ticketIds[1..6] | |
| `BookingFailed` (existing) | bookingId | showId, status, reason |
| `BookingExpired` | bookingId, showId, reason | |
| `BookingCompensating` | bookingId, showId, reason, amountPaise, currency, trigger `ADMIN_CANCEL|SHOW_CANCELLED|SHOW_RESCHEDULED|SYSTEM` | reasonCode, reissue |
| `CancellationDecided` | bookingId, slabPercent, refundPaise, feePaise, trigger, policyId | |
| `RefundRequested` | bookingId, amountPaise, slabPercent, feePaise, policyId, trigger `CUSTOMER` | reissue |
| `RefundTopUpRequested` | bookingId, feePaise, trigger `SHOW_CANCELLED|SHOW_RESCHEDULED` | reissue |
| `BookingCancelled` | bookingId, showId | |
| `BookingRefunded` | bookingId, refundedPaise | |
| `TicketRedeemed` | bookingId, ticketId, showId | |
| `TicketRedemptionRejected` | bookingId, ticketId, showId, code | |
| `PaymentInitiated` (payment) | paymentId, bookingId, method, amountPaise, currency | |
| `PaymentCaptured` | paymentId, bookingId, amountPaise | |
| `PaymentOutcomeUnknown` | paymentId, bookingId | |
| `LedgerTransactionPosted` | ledgerTransactionId, reference, transactionType `CHARGE|REFUND|TOPUP`, amountPaise, currency, via `WEBHOOK|STATUS_QUERY` | paymentId, bookingId |
| `PaymentSettled` | paymentId, bookingId, amountPaise, currency, ledgerTransactionId, refundForced | |
| `PaymentMismatched` | paymentId, bookingId, expectedPaise, expectedCurrency, postedPaise, postedCurrency, ledgerTransactionId | |
| `PaymentFailed` | paymentId, bookingId, failureCode | |
| `RefundCreated`, `RefundUnknown`, `RefundRetried` | refundId, paymentId, bookingId, kind `PRIMARY|TOPUP`, amountPaise | |
| `RefundSettled` | refundId, paymentId, bookingId, kind, amountPaise, ledgerTransactionId | |
| `RefundFailedEscalated` | refundId, paymentId, bookingId, kind, reason | |
| `RefundRejected` | refundId, paymentId, bookingId, kind, reason `REJECTED_AMOUNT|REJECTED_CAP`, amountPaise | requestedPaise |
| `RefundPolicyPublished` | policyId, policyVersion | |
| `WalletToppedUp` | topupId, amountPaise, ledgerTransactionId | |
| `WalletTopUpFailed` | topupId, amountPaise, failureCode | |
| `AdminActionDenied`, `AdminActionFailed` (admin.actions) | action, targetId, resultCode | reasonCode |

- [ ] **Step 1: Write the fixtures and a failing coverage test.** Add to the Go tests a table of all type names above; each must be registered, its `valid` fixture must pass, `missing-required` must fail, and `pii` (valid payload plus `"email":"a@b.test"`) must fail. Example valid fixture `PaymentSettled.json`: `{"paymentId":"9a000000-0000-4000-8000-000000000001","bookingId":"b0000000-0000-4000-8000-000000000001","amountPaise":45000,"currency":"INR","ledgerTransactionId":"7e000000-0000-4000-8000-000000000001","refundForced":false}`.
- [ ] **Step 2:** `cd libs/events && go test ./...` -> FAIL `no payload schema registered`.
- [ ] **Step 3:** Write schemas, register in Go and Java (the A4 parity test keeps them equal).
- [ ] **Step 4:** `cd libs/events && go test ./...; mvn -B -f libs/events/java/pom.xml test; make schema-compat BASE=HEAD; make test-int` -> PASS. If `schema-compat` rejects the optional `startsAtUtc`, stop and report.
- [ ] **Step 5: Commit** `git add libs/events && git commit -m "feat(events): booking, payment and admin payload contracts" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`

### Task 2: Dead-letter topics and shared contract fixtures (D8)

**Files:**
- Modify: `deploy/compose/kafka/create-topics.sh`, `tools/checks/kafka.sh`
- Create: `tests/contracts/seat/*.json`, `tests/contracts/provider/*.json`, `tests/contracts/README.md`

**Interfaces:**
- Topics added (1 partition): `booking-service-payment.dlq`, `booking-service-seat.dlq`, `booking-service-catalog.dlq`, `payment-service-booking.dlq`, `notification-service.dlq`. No `ledger.events`.
- Fixture format: `{"name":…, "request":{"method","path","headers","body"}, "response":{"status","headers","body"}}`; string `"<any>"` matches any value. Stubs load them; Task 41 replays the same files against the real services.
- Seat fixtures: `reserve-ok`, `reserve-seat-conflict` (409, `seatIds:["A1"]`), `reserve-hold-invalid`, `reserve-version-mismatch`, `reserve-not-bookable`, `reserve-expired`, `reserve-show-not-found` (404), `reserve-booking-conflict`, `reserve-in-progress`, `reserve-db-unavailable` (503), `confirm-ok`, `confirm-already`, `confirm-lost` (409 `RESERVATION_LOST`), `release-ok`, `release-already`, `release-stale` (409 `STALE_OWNERSHIP`), `release-confirmed` (409 `SEAT_CONFIRMED`).
- Provider fixtures: one per row of RFC 9.2 (create card/wallet succeeded, failed, processing, replay with `X-Idempotent-Replay: true`, each error code, status, by-reference 404, resolve tombstoned, refund create/exceeds/not-succeeded, retry-void, wallet balance, top-up ok and `TOPUP_LIMIT_EXCEEDED`), error body `{"code":"…","message":"…"}`.
- Webhook signature vector `tests/contracts/provider/webhook-signature.json`:

```json
{ "secret": "whsec_fixture_only_not_a_secret", "secondSecret": "whsec_fixture_second", "t": 1765000000,
  "body": "{\"id\":\"6f1c2f3a-0000-4000-8000-000000000001\",\"type\":\"payment.succeeded\",\"createdAt\":\"2026-12-07T10:00:00Z\",\"data\":{\"objectId\":\"9a000000-0000-4000-8000-000000000001\",\"paymentId\":\"9a000000-0000-4000-8000-000000000001\",\"reference\":\"b0000000-0000-4000-8000-000000000001\",\"status\":\"succeeded\",\"attention\":false,\"amountMinor\":45000,\"currency\":\"INR\",\"method\":\"CARD\",\"ledgerTransactionId\":\"7e000000-0000-4000-8000-000000000001\",\"metadata\":{\"bookingId\":\"b0000000-0000-4000-8000-000000000001\"}}}",
  "v1": "269b0f392fdc234f0e03213c9cca055a6b1f8f25cc2cd0479cb1de8eb828f8ad",
  "secondV1": "fb5807d6bd2090bc158450d52dfd0c9f4f88ca185fd2596670b145261b23a239" }
```

- [ ] **Step 1:** Extend `kafka.sh` to assert the five DLQ topics -> FAIL.
- [ ] **Step 2:** Add topics and fixtures (Seat bodies copied from `services/seat/internal/reserve/handlers.go` shapes: reserve `{bookingId, seats:[{seatId, ownershipVersion}], reservedUntil}`, confirm `{bookingId, seats, alreadyConfirmed}`, release `{bookingId, released, alreadyReleased}`).
- [ ] **Step 3:** `make down && make up && bash tools/checks/kafka.sh` -> PASS; `for f in tests/contracts/*/*.json; do node -e "JSON.parse(require('fs').readFileSync('$f'))"; done`.
- [ ] **Step 4: Commit** `git add deploy/compose/kafka tools/checks/kafka.sh tests/contracts && git commit -m "test(contracts): shared Seat and provider fixtures, consumer DLQ topics" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`

---

# Card gateway simulator

### Task 3: Two connectors and card tokenization (D4)

**Files:**
- Modify: `services/ledger/pom.xml` (add `maven-failsafe-plugin` to `pluginManagement` with the same `-Duser.timezone=UTC` argLine as surefire; both modules declare it, otherwise `*IT` classes never run), both module POMs, `gateway-simulator/src/main/resources/application.yml`, `sim:domain/SupportedCurrencies.java` (add `INR`). A2 left RabbitMQ in the standalone `services/ledger` stack for the simulator; it stays there. With `sim.legacy.enabled=false` the simulator must start with no broker (also set `management.health.rabbit.enabled=false` from the same variable)
- Create: `gateway-simulator/src/main/resources/db/migration/V3__card_gateway.sql`, `sim:card/{ConnectorConfig,ConnectorGuardFilter,TokenController,TokenService,TokenRateLimiter,CorsConfig,Luhn,TestCards}.java`, `gateway-simulator/README.md`
- Test: `sim-test:card/{LuhnTest,NoPanInLogsTest,TokenizeCorsAndRateLimitIT,PublicConnectorExposesOnlyTokenizeIT}`

**Interfaces:**
- Produces: `POST /v1/card-tokens` on the public connector. Request `{"number":"4111111111111111","expiryMonth":12,"expiryYear":2030,"cvc":"123"}`, header `Authorization: Bearer pk_test_…`. `201 {"token":"tok_<32 hex>","last4":"1111","brand":"VISA","expiresAt":"…"}`. Errors `{code,message}`: 401 `BAD_KEY`, 422 `INVALID_CARD` (message never echoes input), 429 `RATE_LIMITED`, 413.
- Config: `sim.public-port` (8085 in container), internal port = `server.port` (8084); `SIM_PUBLISHABLE_KEYS`, `SIM_CORS_ALLOWED_ORIGINS`, `SIM_SERVICE_KEY`, `sim.tokenize.per-minute=30`, `burst=10`, `sim.card.enabled=true`, `sim.legacy.enabled` (default true; false in SeatFlow, disables deposit/withdrawal controllers, Rabbit listener, sweep and outbox poller with `@ConditionalOnProperty`).
- `TokenService.consume(String token, String operationKey)` returns the stored token row; second consume with another key throws `InvalidTokenException`; same key returns the row.

Migration (all card tables, used by Tasks 3 to 5):

```sql
CREATE TABLE sim_card_token (
  token text PRIMARY KEY, merchant text NOT NULL, last4 char(4) NOT NULL, brand text NOT NULL,
  scenario text, expires_at timestamptz NOT NULL, consumed_by_key text);
CREATE TABLE sim_charge (
  charge_id uuid PRIMARY KEY, object_id text NOT NULL, amount_minor bigint NOT NULL CHECK (amount_minor > 0),
  currency char(3) NOT NULL, status text NOT NULL CHECK (status IN ('AUTHORIZED','DECLINED','CAPTURED','VOIDED')),
  capture_by timestamptz NOT NULL, scenario text, refunded_minor bigint NOT NULL DEFAULT 0
    CHECK (refunded_minor >= 0 AND refunded_minor <= amount_minor));
CREATE TABLE sim_operation (
  key text PRIMARY KEY, scope text NOT NULL, status text NOT NULL, http_status int, response jsonb,
  created_at timestamptz NOT NULL DEFAULT now());
CREATE TABLE sim_tombstone (scope text PRIMARY KEY, created_at timestamptz NOT NULL DEFAULT now());
```

The connector guard (everything else on the public port is 404, internal needs the key):

```java
protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
        throws IOException, ServletException {
    boolean tokenize = "/v1/card-tokens".equals(req.getRequestURI())
            && ("POST".equals(req.getMethod()) || "OPTIONS".equals(req.getMethod()));
    if (req.getLocalPort() == publicPort) {
        if (!tokenize) { res.setStatus(404); return; }
    } else if (!isHealth(req) && !MessageDigest.isEqual(
            serviceKey, bytes(req.getHeader("X-Sim-Service-Key")))) {
        res.setStatus(401); return;
    }
    chain.doFilter(req, res);
}
```

- [ ] **Step 1: Write failing tests.**
  - `LuhnTest`: `4111111111111111` true, `4111111111111112` false, 11 and 20 digit strings false.
  - `TokenizeCorsAndRateLimitIT`: preflight from allowed origin `http://localhost:5173` answers 200 with that `Access-Control-Allow-Origin` and no `Allow-Credentials`; `http://evil.test` gets no CORS header; 10 rapid posts succeed and the 11th is 429; 2 049-byte body is 413; wrong key 401; expiry `1/2020` is 422.
  - `PublicConnectorExposesOnlyTokenizeIT`: on the public port `GET /actuator/health`, `POST /v1/charges`, `POST /deposits` are 404; on the internal port without the key 401.
  - `NoPanInLogsTest`: capture all log output at TRACE for the application packages and Spring web while posting a valid card, an invalid card, malformed JSON containing the number, and a rate-limited request; assert neither `4111111111111111` nor `"123"` as CVC value appears in logs, response bodies or any column of any table.
- [ ] **Step 2:** `mvn -B -f services/ledger/pom.xml -pl gateway-simulator -am verify -Dtest='LuhnTest,NoPanInLogsTest' -Dit.test='*Tokeni*,PublicConnector*' NF` -> FAIL (classes missing).
- [ ] **Step 3: Implement.** The request DTO overrides `toString()` to `"CardRequest[redacted]"`; `HttpMessageNotReadableException` handler returns a fixed message without the cause; add a second Tomcat connector through a `TomcatServletWebServerFactory` customizer; the limiter is an in-memory token bucket keyed by `req.getRemoteAddr()` (one instance; the simulator is a single replica).
- [ ] **Step 4:** Run Step 2 again and the whole module -> PASS (legacy tests unchanged).
- [ ] **Step 5: Commit** `git add services/ledger && git commit -m "feat(sim): card tokenization on a public connector" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`

### Task 4: Charges, capture, void, refund and key resolve

**Files:**
- Create: `sim:card/{ChargeController,ChargeService,OperationStore,OperationController}.java`
- Test: `sim-test:card/{ChargeIdempotencyIT,ResolveTombstoneRaceIT,ChargeStateIT}`

**Interfaces:**
- Consumes: tables and `TokenService.consume` (Task 3).
- Produces (internal connector; every mutating call needs `Idempotency-Key: {objectId}:{operation}:{attemptNo}`):

| Call | Request | Response |
|---|---|---|
| `POST /v1/charges` | `{token, amountMinor, currency, captureBy}` | `{chargeId, status:"AUTHORIZED"|"DECLINED", declineCode?}`; 422 `INVALID_TOKEN` |
| `POST /v1/charges/{id}/capture` | `{}` | `{chargeId, status:"CAPTURED"}`; 409 `CAPTURE_DEADLINE_PASSED`, `NOT_AUTHORIZED` |
| `POST /v1/charges/{id}/void` | `{}` | `{chargeId, status:"VOIDED"}`; 409 `NOT_VOIDABLE` |
| `POST /v1/charges/{id}/refunds` | `{amountMinor}` | `{chargeId, refundedMinor}`; 409 `REFUND_EXCEEDS_CHARGE` |
| `GET /v1/operations/by-key/{key}` | | `{key, status:"SUCCEEDED"|"REFUSED"|"TOMBSTONED", httpStatus, response}`; 404 |
| `POST /v1/operations/by-key/{key}/resolve` | | same shape; unknown key becomes `TOMBSTONED` |

- The tombstone covers the **scope** `{objectId}:{operation}`, so every attempt number of that operation is dead. A tombstoned operation answers `409 KEY_TOMBSTONED`.

```java
/** Runs effect exactly once per key. The advisory lock serialises the same scope with resolve. */
@Transactional
public OperationResult once(String key, Supplier<OperationResult> effect) {
    String scope = key.substring(0, key.lastIndexOf(':'));
    jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", rs -> {}, "sim:" + scope);
    Optional<OperationResult> prior = find(key);          // replay BEFORE token, deadline or state checks
    if (prior.isPresent()) return prior.get();
    if (tombstoned(scope)) return OperationResult.tombstoned();
    OperationResult result = effect.get();                // business refusals are results, not exceptions
    insert(key, scope, result);
    return result;
}
```

`resolve(key)` takes the same lock: if this key exists, return it; else if any `SUCCEEDED` operation exists in the scope, return that; else insert `sim_tombstone(scope)`.

- [ ] **Step 1: Write failing tests.**
  - `ChargeIdempotencyIT`: authorize twice with key `p1:authorize:1` gives one `sim_charge` and equal bodies; replay after the token is consumed or expired still returns the first body; 20 concurrent captures with `p1:capture:1` give one transition; refunds 30000 (`r1:refund:1`) and 20000 (`r2:refund:1`) on a 45000 charge: second is 409 `REFUND_EXCEEDS_CHARGE`; a replay of the first key returns success without adding.
  - `ResolveTombstoneRaceIT`: 100 iterations racing `capture p:capture:1` with `resolve p:capture:1`; each ends with exactly one of (charge `CAPTURED`, resolve reports `SUCCEEDED`) or (charge `AUTHORIZED`, tombstone, capture answered `KEY_TOMBSTONED`); then `p:capture:2` is also `KEY_TOMBSTONED`.
  - `ChargeStateIT`: capture after `captureBy` refused; void of `AUTHORIZED` and of unrefunded `CAPTURED` succeeds; void after a partial refund is 409; INR accepted.
- [ ] **Step 2:** `mvn -B -f services/ledger/pom.xml -pl gateway-simulator -am verify -Dtest=none -Dit.test='Charge*,ResolveTombstone*' NF` -> FAIL.
- [ ] **Step 3: Implement.** State changes are conditional updates (`UPDATE sim_charge SET status='CAPTURED' WHERE charge_id=? AND status='AUTHORIZED' AND now() <= capture_by`); refund: `UPDATE sim_charge SET refunded_minor = refunded_minor + ? WHERE charge_id=? AND status='CAPTURED' AND refunded_minor + ? <= amount_minor`.
- [ ] **Step 4:** Tests PASS; module PASS.
- [ ] **Step 5: Commit** `git add services/ledger/gateway-simulator && git commit -m "feat(sim): keyed authorize, capture, void, refund and key resolve" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`

### Task 5: Failure scenarios

**Files:**
- Create: `sim:card/{Scenario,ScenarioResolver}.java`; modify `ChargeService`, `ChargeController`, simulator README
- Test: `sim-test:card/FailureScenarioMatrixIT`

**Interfaces:**
- `enum Scenario { SUCCESS, DECLINE, INSUFFICIENT_FUNDS, TIMEOUT_APPLIED, TIMEOUT_NOT_APPLIED, ERROR_500_APPLIED, ERROR_500_NOT_APPLIED, SLOW, UNKNOWN_THEN_SUCCESS }`
- Resolution order: `X-Sim-Scenario` header (only when `sim.scenario-header.enabled=true`), then the token's test card, then `sim.scenario.{authorize,capture,void,refund}`. `SLOW:<ms>` carries a delay. `sim.timeout-ms` (default 10000) is how long a timeout scenario stalls.
- Test cards (document in README): `4111111111111111` success, `4000000000000002` decline, `4000000000009995` insufficient funds, `4000000000000119` capture `TIMEOUT_APPLIED`, `4000000000000127` capture `TIMEOUT_NOT_APPLIED`, `4000000000000259` void `ERROR_500_NOT_APPLIED`, `4000000000000267` refund declined, `4000000000000341` capture `UNKNOWN_THEN_SUCCESS`.

Rule: `*_APPLIED` commits the effect and the operation row, then stalls or answers 500 **after commit** (outside `OperationStore.once`). `*_NOT_APPLIED` stalls or fails **before** `once`, leaving no row. `UNKNOWN_THEN_SUCCESS`: first call for a key applies and answers 500; replays answer normally.

- [ ] **Step 1: Failing test.** Parameterised over the four operations x every scenario: assert HTTP outcome, charge state, and what `GET /v1/operations/by-key` returns (e.g. capture `TIMEOUT_APPLIED` with `sim.timeout-ms=500` and a 200 ms client timeout: client times out, by-key reports `SUCCEEDED`; `TIMEOUT_NOT_APPLIED`: by-key 404). Header ignored when disabled.
- [ ] **Step 2:** `... -Dit.test=FailureScenarioMatrixIT NF` -> FAIL. **Step 3:** Implement. **Step 4:** PASS, whole module PASS.
- [ ] **Step 5: Commit** `git add services/ledger/gateway-simulator && git commit -m "feat(sim): per-operation failure scenarios" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`

---

# Ledger service as provider

### Task 6: Posting changes: metadata and atomic refund cap

**Files:**
- Create: `services/ledger/ledger-service/src/main/resources/db/migration/V12__provider_postings.sql`, `ledger:service/{RefundCapExceededException,ReversalBlockedException}.java`
- Modify: `ledger:service/{PostingOptions,TransactionPoster}.java`
- Test: `ledger-test:{RefundCapConcurrencyIT,ReversalVsRefundIT}`, `SchemaMigrationIntegrationTest`

**Interfaces:**
- Produces:

```java
public record PostingOptions(UUID captureHoldId, UUID reversalOfTransactionId, UUID refundOf,
                             String reference, String metadataJson, boolean charge) {
    public static final PostingOptions NONE = new PostingOptions(null, null, null, null, null, false);
    public static PostingOptions capturingHold(UUID holdId);       // existing, unchanged meaning
    public static PostingOptions reversing(UUID originalId);       // existing, unchanged meaning
    public static PostingOptions charging(String reference, String metadataJson);
    public static PostingOptions refunding(UUID chargeTxnId, String reference, String metadataJson);
    public static PostingOptions referencing(String reference, String metadataJson);   // top-up
}
```

- Consumes from A2 (built and tested there, do not redo): `holds.enabled`, `fx.enabled`, `fx.transfer-sweep.enabled`, `ledger.outbox.enabled` (env `HOLDS_ENABLED`, `FX_ENABLED`, `FX_TRANSFER_SWEEP_ENABLED`, `LEDGER_OUTBOX_ENABLED`; all default `true`, SeatFlow sets them `false`). The outbox property also switches off the `OUTBOX_MISSING` check and stale-row scan (R1). The new poster code must keep the outbox insert behind that property; `PostingWithoutHoldsAndOutboxIntegrationTest` and `ReconciliationOutboxDisabledIntegrationTest` must stay green.

Migration:

```sql
ALTER TABLE transactions
  ADD COLUMN reference varchar(255), ADD COLUMN metadata jsonb, ADD COLUMN charged_minor bigint,
  ADD COLUMN refund_of_transaction_id uuid REFERENCES transactions(id),
  ADD COLUMN refunded_minor bigint NOT NULL DEFAULT 0;
ALTER TABLE transactions ADD CONSTRAINT ck_refunded_within_charge
  CHECK (refunded_minor >= 0 AND refunded_minor <= coalesce(charged_minor, 0));
CREATE INDEX idx_transactions_reference ON transactions(reference);
INSERT INTO accounts (id, account_ref, display_name, currency, balance_minor, status) VALUES
  (gen_random_uuid(), 'external-clearing-INR', 'External Clearing (INR)', 'INR', 0, 'ACTIVE'),
  (gen_random_uuid(), 'merchant-seatflow-revenue-INR', 'SeatFlow revenue (INR)', 'INR', 0, 'ACTIVE')
ON CONFLICT (account_ref) DO NOTHING;
```

The new columns are **not** mapped on the JPA `Transaction` entity (so an entity save can never overwrite `refunded_minor`); they are written with `JdbcTemplate` in the poster's transaction.

Cap logic inside `doPostInTransaction`, after both account locks and the balance checks:

```java
if (options.refundOf() != null) {
    ChargeRow c = lockCharge(options.refundOf());   // SELECT status, transaction_type, charged_minor,
                                                    // refunded_minor FROM transactions WHERE id=? FOR UPDATE
    if (c == null || !"CHARGE".equals(c.type()) || !"POSTED".equals(c.status())
            || c.refundedMinor() + request.amountMinor() > c.chargedMinor()) {
        throw new RefundCapExceededException(options.refundOf());
    }
}
if (options.reversalOfTransactionId() != null) {
    ChargeRow o = lockCharge(options.reversalOfTransactionId());
    if (o.refundedMinor() != 0 || o.refundOfTransactionId() != null) {
        throw new ReversalBlockedException(options.reversalOfTransactionId());   // 409
    }
}
// ... saveAndFlush(transaction), then:
jdbc.update("UPDATE transactions SET reference=?, metadata=?::jsonb, charged_minor=?, "
        + "refund_of_transaction_id=? WHERE id=?",
        options.reference(), options.metadataJson(),
        options.charge() ? request.amountMinor() : null, options.refundOf(), transactionId);
if (options.refundOf() != null) {
    int n = jdbc.update("UPDATE transactions SET refunded_minor = refunded_minor + ? "
            + "WHERE id=? AND refunded_minor + ? <= charged_minor",
            request.amountMinor(), options.refundOf(), request.amountMinor());
    if (n != 1) throw new RefundCapExceededException(options.refundOf());
}
```

Lock order is always accounts (id order), then the original charge row. `derivedReversalTarget` must build the new record shape and also run the reversal check. `linkReversalIfUnlinked` runs it too.

- [ ] **Step 1: Write failing tests.**
  - `RefundCapConcurrencyIT`: charge 45000 from a funded wallet to revenue; 10 threads each refund 9000 with distinct keys: exactly 5 succeed, 5 throw `RefundCapExceededException`, `refunded_minor = 45000`, wallet balance restored, revenue net 0.
  - `ReversalVsRefundIT`: 50 iterations racing `reverseTransaction(charge)` with a 1-paise refund: exactly one wins; never both; reversing a refund transaction is blocked.
  - `SchemaMigrationIntegrationTest`: add assertions that the two INR accounts exist and `refunded_minor > charged_minor` is rejected.
- [ ] **Step 2:** `mvn -B -f services/ledger/pom.xml -pl ledger-service -am verify -Dtest=SchemaMigrationIntegrationTest -Dit.test='RefundCap*,ReversalVs*' NF` -> FAIL.
- [ ] **Step 3: Implement.** **Step 4:** whole module PASS, all pre-existing tests unedited except the schema assertions added above.
- [ ] **Step 5: Commit** `git add services/ledger && git commit -m "feat(ledger): posting metadata and atomic refund cap" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`

### Task 7: Merchant tables, API-key authentication, legacy API off

**Files:**
- Create: `.../db/migration/V13__provider.sql`, `ledger:merchant/{ApiKeyFilter,Merchant,MerchantBootstrap,MerchantContext,LegacyApiGate,ProviderError,ProviderErrorHandler}.java`
- Modify: `application.yml`, `ledger:service/AccountService.java` (also reserve prefixes `wallet-`, `merchant-`), `SchemaMigrationIntegrationTest`
- Test: `ledger-test:merchant/{ApiKeyAuthIT,MerchantBootstrapIT,LegacyApiGateIT}`

**Interfaces:**
- Produces: `record MerchantContext(String merchantId)` set as request attribute `merchant` for `/v1/**`; `class ProviderError extends RuntimeException { ProviderError(int status, String code) ; Map<String,Object> extra }` rendered `{code,message,…extra}`.
- Env: `LEDGER_MERCHANT_SECRET_KEYS` (comma list, `sk_test_<keyId>_<64 hex>`, 1 or 2), `LEDGER_WEBHOOK_SECRETS` (1 or 2), `LEDGER_WEBHOOK_URL`. `ledger.merchant.enabled` (default false so legacy tests need no keys). `ledger.api.legacy.enabled` (default true; SeatFlow false) makes `/transactions`, `/accounts`, `/wallets`, `/transfers`, `/reconciliation` answer 404.

Migration (all provider tables):

```sql
CREATE TABLE merchant (merchant_id text PRIMARY KEY, webhook_url text NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now());
CREATE TABLE merchant_api_key (key_id text PRIMARY KEY, merchant_id text NOT NULL REFERENCES merchant,
  secret_sha256 char(64) NOT NULL, status text NOT NULL CHECK (status IN ('ACTIVE','REVOKED')),
  created_at timestamptz NOT NULL DEFAULT now());
CREATE TABLE provider_payment (
  payment_id uuid PRIMARY KEY, merchant_id text NOT NULL REFERENCES merchant,
  idempotency_key text NOT NULL, request_hash char(64) NOT NULL, reference text NOT NULL,
  amount_minor bigint NOT NULL CHECK (amount_minor > 0), currency char(3) NOT NULL,
  method_type text NOT NULL CHECK (method_type IN ('CARD','WALLET')), customer_ref text, card_token text,
  capture_by timestamptz NOT NULL,
  status text NOT NULL CHECK (status IN ('PROCESSING','CAPTURED','SUCCEEDED','FAILED','VOID_PENDING','VOID_ESCALATED')),
  failure_code text, gateway_charge_id uuid, ledger_transaction_id uuid,
  auth_void_status text CHECK (auth_void_status IN ('PENDING','DONE','ESCALATED')),
  refund_reserved_minor bigint NOT NULL DEFAULT 0, refunded_minor bigint NOT NULL DEFAULT 0,
  metadata jsonb NOT NULL DEFAULT '{}', customer_name text, customer_email text,
  void_mode text NOT NULL DEFAULT 'VOID', authorize_attempt int NOT NULL DEFAULT 1,
  capture_attempt int NOT NULL DEFAULT 1, void_attempt int NOT NULL DEFAULT 1,
  attempts int NOT NULL DEFAULT 0, next_attempt_at timestamptz NOT NULL DEFAULT now(),
  created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now(),
  UNIQUE (merchant_id, idempotency_key), UNIQUE (merchant_id, reference),
  CHECK (refund_reserved_minor >= 0 AND refunded_minor >= 0
         AND refund_reserved_minor + refunded_minor <= amount_minor));
CREATE TABLE provider_topup (
  topup_id uuid PRIMARY KEY, merchant_id text NOT NULL REFERENCES merchant,
  idempotency_key text NOT NULL, request_hash char(64) NOT NULL, reference text NOT NULL,
  customer_ref text NOT NULL, amount_minor bigint NOT NULL CHECK (amount_minor > 0), currency char(3) NOT NULL,
  card_token text, capture_by timestamptz NOT NULL,
  status text NOT NULL CHECK (status IN ('PROCESSING','CAPTURED','SUCCEEDED','FAILED','VOID_PENDING','VOID_ESCALATED')),
  failure_code text, gateway_charge_id uuid, ledger_transaction_id uuid,
  auth_void_status text CHECK (auth_void_status IN ('PENDING','DONE','ESCALATED')),
  customer_name text, customer_email text, void_mode text NOT NULL DEFAULT 'VOID',
  authorize_attempt int NOT NULL DEFAULT 1, capture_attempt int NOT NULL DEFAULT 1,
  void_attempt int NOT NULL DEFAULT 1, attempts int NOT NULL DEFAULT 0,
  next_attempt_at timestamptz NOT NULL DEFAULT now(),
  created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now(),
  UNIQUE (merchant_id, idempotency_key), UNIQUE (merchant_id, reference));
CREATE TABLE provider_refund (
  refund_id uuid PRIMARY KEY, merchant_id text NOT NULL REFERENCES merchant,
  payment_id uuid NOT NULL REFERENCES provider_payment, idempotency_key text NOT NULL,
  request_hash char(64) NOT NULL, reference text NOT NULL,
  amount_minor bigint NOT NULL CHECK (amount_minor > 0),
  cancelled_by text NOT NULL CHECK (cancelled_by IN ('CUSTOMER','ADMIN','VENUE','SYSTEM')),
  status text NOT NULL CHECK (status IN ('PROCESSING','SUCCEEDED','FAILED','ESCALATED')),
  card_refunded boolean NOT NULL DEFAULT false, card_attempt int NOT NULL DEFAULT 1,
  card_attempt_refused boolean NOT NULL DEFAULT false, ledger_transaction_id uuid, failure_code text,
  metadata jsonb NOT NULL DEFAULT '{}', attempts int NOT NULL DEFAULT 0,
  next_attempt_at timestamptz NOT NULL DEFAULT now(), created_at timestamptz NOT NULL DEFAULT now(),
  updated_at timestamptz NOT NULL DEFAULT now(),
  UNIQUE (merchant_id, idempotency_key), UNIQUE (merchant_id, reference));
CREATE TABLE reference_tombstone (merchant_id text NOT NULL, kind text NOT NULL, reference text NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY (merchant_id, kind, reference));
CREATE TABLE pii_unmask_log (id bigserial PRIMARY KEY, admin text NOT NULL, object_type text NOT NULL,
  object_id uuid NOT NULL, reason text NOT NULL, at timestamptz NOT NULL DEFAULT now());
DO $$ BEGIN IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'ledger_app') THEN
  REVOKE UPDATE, DELETE, TRUNCATE ON pii_unmask_log FROM ledger_app; END IF; END $$;
```

Key verification:

```java
// "sk_test_<keyId>_<secret>": split into exactly 4 parts
String[] p = header.substring("Bearer ".length()).split("_", 4);
if (p.length != 4 || !p[0].equals("sk") || !p[1].equals("test")) return unauthorized();
var key = keys.findActive(p[2]);                       // by key_id
byte[] given = sha256(header.substring(7));
byte[] stored = key.map(k -> HexFormat.of().parseHex(k.secretSha256())).orElse(new byte[32]);
if (!MessageDigest.isEqual(given, stored) || key.isEmpty()) return unauthorized();   // 401 BAD_KEY
```

Bootstrap (one transaction, on start): upsert merchant `seatflow`; for each listed key: insert if unknown; if known with another hash, **throw** `IllegalStateException("key id <id> has a different secret")`; mark ids not listed `REVOKED`. Webhook secrets are read from the environment only, never stored.

- [ ] **Step 1: Failing tests.** `ApiKeyAuthIT` (probe controller under `/v1/test-probe` in test sources): no header 401, wrong secret 401, revoked 401, publishable key 401, valid 200 with `merchantId=seatflow`; the secret never appears in captured logs. `MerchantBootstrapIT`: second start with the same keys is a no-op; with an extra key both work; dropping the first revokes it; same id with a new secret fails startup. `LegacyApiGateIT` (`legacy.enabled=false`): `GET /accounts`, `POST /transactions` with `X-Internal-Caller: x`, `GET /reconciliation/runs` are 404. `SchemaMigrationIntegrationTest`: add the nine new table names to the exact list.
- [ ] **Step 2:** `mvn -B -f services/ledger/pom.xml -pl ledger-service -am verify -Dtest=SchemaMigrationIntegrationTest -Dit.test='ApiKey*,MerchantBootstrap*,LegacyApiGate*' NF` -> FAIL. **Step 3:** Implement. **Step 4:** module PASS.
- [ ] **Step 5: Commit** `git add services/ledger && git commit -m "feat(ledger): merchant API keys, provider tables, legacy API switch" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`

### Task 8: Signed webhooks and dispatcher

**Files:**
- Create: `.../db/migration/V14__webhooks.sql`, `ledger:webhook/{WebhookOutbox,WebhookSigner,WebhookDispatcher,WebhookController,WebhookBody}.java`
- Modify: `application.yml`, `SchemaMigrationIntegrationTest`
- Test: `ledger-test:webhook/{WebhookSignerTest,WebhookDispatcherIT}`

**Interfaces:**
- Consumes: `merchant.webhook_url`, `LEDGER_WEBHOOK_SECRETS`, `tests/contracts/provider/webhook-signature.json`.
- Produces: `UUID WebhookOutbox.enqueue(String merchantId, String type, WebhookData data)` with `Propagation.MANDATORY`; `record WebhookData(UUID objectId, UUID paymentId, String reference, String status, boolean attention, long amountMinor, String currency, String method, UUID ledgerTransactionId, String failureCode, Map<String,String> metadata)` (no customer fields exist on the record). `POST /v1/webhook-events/{id}/redeliver` -> 202. `String WebhookSigner.header(List<byte[]> secrets, long t, byte[] rawBody)`.

```sql
CREATE TABLE webhook_event (
  id uuid PRIMARY KEY, merchant_id text NOT NULL REFERENCES merchant, type text NOT NULL, body text NOT NULL,
  status text NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','DELIVERED','DEAD')),
  attempts int NOT NULL DEFAULT 0, next_attempt_at timestamptz NOT NULL DEFAULT now(),
  created_at timestamptz NOT NULL DEFAULT now(), delivered_at timestamptz);
CREATE INDEX webhook_due_idx ON webhook_event (next_attempt_at) WHERE status = 'PENDING';
```

```java
public static String header(List<byte[]> secrets, long t, byte[] body) {
    StringBuilder h = new StringBuilder("t=").append(t);
    for (byte[] secret : secrets) {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret, "HmacSHA256"));
        mac.update((t + ".").getBytes(UTF_8));
        mac.update(body);
        h.append(",v1=").append(HexFormat.of().formatHex(mac.doFinal()));
    }
    return h.toString();
}
```

Claim (any number of replicas; the push of `next_attempt_at` is the lease):

```sql
UPDATE webhook_event SET next_attempt_at = now() + interval '30 seconds'
 WHERE id IN (SELECT id FROM webhook_event WHERE status='PENDING' AND next_attempt_at <= now()
              ORDER BY next_attempt_at LIMIT 20 FOR UPDATE SKIP LOCKED)
 RETURNING id, merchant_id, body, attempts, created_at;
```

Send outside any transaction (connect 1 s, read 5 s, fresh `t` and signature per attempt). 2xx -> `DELIVERED`. Else `attempts+1`, delay `min(2^(attempts-1) s, 5 min)`; if `now - created_at > 24 h` -> `DEAD` and alert. Redeliver sends once immediately: 2xx marks `DELIVERED`, failure leaves the row `DEAD` (`created_at` is never changed).

- [ ] **Step 1: Failing tests.** `WebhookSignerTest`: with the fixture, `header([secret], 1765000000, body)` equals `t=1765000000,v1=269b0f39…8ad` (full value from the file); two secrets give both `v1` values in order. `WebhookDispatcherIT` with a local HTTP sink: `crashBeforeSend` (enqueue, new dispatcher instance delivers); `deadAndRedeliver` (sink 500, row aged 25 h -> `DEAD`, alert; sink healthy, redeliver -> `DELIVERED`, same event id); `twoReplicas` (200 events, two dispatchers in parallel, each id received exactly once); rollback of the enqueuing transaction leaves no row.
- [ ] **Step 2:** `... -pl ledger-service -am verify -Dtest=WebhookSignerTest -Dit.test=WebhookDispatcherIT NF` -> FAIL. **Step 3:** Implement. **Step 4:** module PASS.
- [ ] **Step 5: Commit** `git add services/ledger && git commit -m "feat(ledger): signed webhooks with retries and dead letter" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`


### Task 9: Provider payments: create, status, resolve, wallet posting

**Files:**
- Create: `ledger:provider/{ProviderPaymentMachine,PaymentController,PaymentService,PaymentStore,PaymentPostingService,ProviderRecoverySweep,RequestHash,Wallets,PaymentView,CreatePaymentRequest}.java`
- Modify: `application.yml`
- Test: `ledger-test:provider/{RequestHashTest,ProviderPaymentTransitionTableTest,ProviderReplayBeforeValidationIT,ProviderCreateVsResolveIT,ProviderResolveVsPostingIT,ProviderPostingIT,WalletPaymentIT}`

**Interfaces:**
- Consumes: `TransactionPoster.postInTransaction(CreateTransactionRequest, String key, String hash, PostingOptions)`, `WebhookOutbox.enqueue`, `ProviderError`, `MerchantContext`.
- Produces:
  - `POST /v1/payments` (header `Idempotency-Key`), `GET /v1/payments/{paymentId}`, `GET /v1/payments/by-reference/{reference}`, `POST /v1/payments/by-reference/{reference}/resolve`, shapes of RFC 9.2. `PaymentView(UUID paymentId, String reference, String status /*processing|succeeded|failed*/, long amountMinor, String currency, MethodView method, UUID ledgerTransactionId, String failureCode, long amountRefundedMinor, boolean attention)`.
  - `ProviderPayment PaymentStore.lock(UUID paymentId)` (`SELECT ... FOR UPDATE`), `boolean PaymentStore.move(UUID id, Status from, Status to, String failureCode, UUID ledgerTxnId)`.
  - `PostOutcome PaymentPostingService.post(UUID paymentId)` with `enum PostOutcome { POSTED, NOT_ALLOWED, INSUFFICIENT_FUNDS, IMPOSSIBLE, CONFLICT }`.
  - `String Wallets.accountRef(String merchantId, String customerRef)` = `wallet-<merchant>-<sha256 hex(customerRef)>-INR`.
- Transition grid is RFC 5.5. `ProviderPaymentTransitionTableTest` holds it as a literal table `(status, trigger) -> next status, "-" or "!"` for all 6 states and every trigger row, evaluated against the pure `ProviderPaymentMachine.next(Status, Trigger)`.

Request hash (token, metadata, customer and cancelledBy are excluded):

```java
static String payment(CreatePaymentRequest r) {
    return sha256Hex(String.join("\n", "payment", r.reference(), Long.toString(r.amountMinor()),
            r.currency(), r.method().type(), Objects.toString(r.method().customerRef(), "")));
}
```

Create (replay before every validation; no external call inside):

```java
@Transactional
public Created insertOrReplay(String merchant, String key, CreatePaymentRequest r) {
    lockReference(merchant, "PAYMENT", r.reference());   // pg_advisory_xact_lock(hashtextextended(?,0))
    String hash = RequestHash.payment(r);
    var prior = store.findByKey(merchant, key);
    if (prior.isPresent()) {
        if (!prior.get().requestHash().equals(hash)) throw new ProviderError(409, "IDEMPOTENCY_CONFLICT");
        return new Created(prior.get(), true);
    }
    if (store.tombstoned(merchant, "PAYMENT", r.reference())) throw new ProviderError(409, "REFERENCE_TOMBSTONED");
    if (store.findByReference(merchant, r.reference()).isPresent())
        throw new ProviderError(409, "REFERENCE_ALREADY_USED");
    if (!dbNow().isBefore(r.captureBy())) throw new ProviderError(422, "CAPTURE_DEADLINE_PASSED");
    if (r.method().isCard() && !r.method().cardToken().matches("tok_[A-Za-z0-9]{8,64}"))
        throw new ProviderError(422, "INVALID_TOKEN");
    return new Created(store.insertProcessing(merchant, key, hash, r), false);
}
```

A well-formed token that the gateway later rejects is recorded as `FAILED` with `failureCode=INVALID_TOKEN`.

Posting fence (the object row lock comes first, then the poster locks accounts):

```java
@Transactional
public PostOutcome post(UUID id) {
    ProviderPayment p = store.lock(id);
    boolean allowed = p.isCard() ? p.status() == CAPTURED
            : p.status() == PROCESSING && !dbNow().isAfter(p.captureBy());
    if (!allowed) return NOT_ALLOWED;
    String debit = p.isCard() ? "external-clearing-INR" : Wallets.accountRef(p.merchantId(), p.customerRef());
    var req = new CreateTransactionRequest(debit, "merchant-seatflow-revenue-INR", p.amountMinor(), "INR",
            "payment " + p.paymentId(), "CHARGE");
    var tx = poster.postInTransaction(req, "pay:" + id, hasher.hash(req.debitAccountRef(), req.creditAccountRef(),
            req.amountMinor(), req.currency(), req.transactionType()),
            PostingOptions.charging(p.reference(), p.metadataJson()));
    store.move(id, p.status(), SUCCEEDED, null, tx.transactionId());
    webhooks.enqueue(p.merchantId(), "payment.succeeded", WebhookData.of(p, "succeeded", tx.transactionId()));
    return POSTED;
}
```

The caller (not transactional) catches poster exceptions after rollback and applies RFC 5.5 in a second conditional transaction: insufficient funds or missing wallet account -> `FAILED` (`INSUFFICIENT_FUNDS`); account inactive or currency mismatch -> card `VOID_PENDING`, wallet `FAILED`; `DataIntegrityViolationException`/`IdempotencyConflictException` -> look up `transactions` by `pay:{id}`: reference equals ours -> mark `SUCCEEDED` with that transaction; otherwise alert `LEDGER_KEY_CONFLICT` and never void. A poster that finds the key already present returns `replayed=true`; treat it as ours only after the same reference check. `description` and `metadata` never contain `customer`.

`resolve(reference)` takes the same reference lock; no payment -> insert tombstone and answer `409 REFERENCE_TOMBSTONED`; a payment -> lock its row; wallet `PROCESSING` -> `FAILED` (+ `payment.failed` webhook); card `PROCESSING` is handled in Task 10; other states are returned unchanged. The tombstone insert must commit, so return the 409 from the controller rather than throwing inside the transaction.

Recovery sweep (1 s): claim `PROCESSING` wallet payments older than 2 s with the Task 8 claim pattern on `next_attempt_at`; if `now > captureBy` -> `FAILED` without debit; else `post(id)`.

- [ ] **Step 1: Write failing tests.** Fixed values: `customerRef="cust-1"`, amount 45000, reference `b0000000-0000-4000-8000-000000000001`.
  - `RequestHashTest`: this wallet request hashes to `265e5257f2b5c675dd0811745305d64e0b5fd9804b1a95a43b641c39b06ebbec`; changing `metadata` or `customer` does not change it.
  - `ProviderReplayBeforeValidationIT`: create, then set `capture_by` to the past and resend: 200, `X-Idempotent-Replay: true`, same `paymentId`; different amount with the same key: 409 `IDEMPOTENCY_CONFLICT`; new key same reference: 409 `REFERENCE_ALREADY_USED`.
  - `ProviderCreateVsResolveIT`: 100 races create vs resolve of one reference: either one payment and no tombstone, or one tombstone and no payment.
  - `ProviderResolveVsPostingIT`: 100 races `resolve` vs `post`: result is `SUCCEEDED` with exactly one `CHARGE`, or `FAILED` with none.
  - `ProviderPostingIT.conflictNeverVoids`: pre-insert a transaction under `pay:{id}` with another reference: payment is not `FAILED`, not `VOID_PENDING`, alert counted.
  - `WalletPaymentIT`: wallet with 50000: pay 45000 -> `succeeded`, balance 5000, one webhook row `payment.succeeded`; second payment 45000 -> 201 `failed`, `INSUFFICIENT_FUNDS`, webhook `payment.failed`; unknown wallet -> `failed INSUFFICIENT_FUNDS`; recovery after `captureBy` -> `failed`, balance unchanged (`walletAfterCaptureBy`); another merchant's `paymentId` -> 404.
- [ ] **Step 2:** `mvn -B -f services/ledger/pom.xml -pl ledger-service -am verify -Dtest='RequestHashTest,ProviderPaymentTransitionTableTest' -Dit.test='Provider*IT,WalletPaymentIT' NF` -> FAIL.
- [ ] **Step 3: Implement.** **Step 4:** module PASS.
- [ ] **Step 5: Commit** `git add services/ledger && git commit -m "feat(ledger): merchant payments API with wallet posting and row fencing" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`

### Task 10: Card payments and recovery

**Files:**
- Create: `ledger:gateway/{CardGatewayClient,GatewayResult}.java`, `ledger:provider/CardPaymentDriver.java`
- Modify: `PaymentService`, `ProviderRecoverySweep`, `application.yml` (`ledger.gateway.url`, `ledger.gateway.service-key`, connect 500 ms, read 3 s)
- Test: `ledger-test:provider/{ProviderRecoveryIT,CardPaymentIT}`, stub `ledger-test:testsupport/StubCardGateway.java` (implements the Task 4 table in memory with settable scenarios and an operation log)

**Interfaces:**
- Consumes: Task 4 HTTP contract.
- Produces:

```java
sealed interface GatewayResult {
  record Ok(UUID chargeId, String status) implements GatewayResult {}
  record Refused(String code) implements GatewayResult {}   // definitive: DECLINED, INSUFFICIENT_FUNDS, 409 codes
  record Unknown(String cause) implements GatewayResult {}  // timeout, 5xx, I/O, unexpected status
}
GatewayResult authorize(String key, String token, long amountMinor, String currency, Instant captureBy);
GatewayResult capture(String key, UUID chargeId);
GatewayResult voidCharge(String key, UUID chargeId);
GatewayResult refund(String key, UUID chargeId, long amountMinor);
GatewayResult operation(String key);   // 404 -> Refused("NOT_FOUND")
GatewayResult resolve(String key);     // tombstoned -> Refused("TOMBSTONED")
void CardPaymentDriver.advance(UUID paymentId);
```

`advance`, one step per call, never holding a row lock across HTTP: `PROCESSING` without `gateway_charge_id` -> `authorize("{id}:authorize:{n}")` (a replay returns the earlier answer); `Refused` -> `FAILED`; `Ok` -> store charge id -> `capture("{id}:capture:{n}")`; `Ok` -> conditional `PROCESSING -> CAPTURED`; if that update finds `FAILED` -> `VOID_PENDING` and alert; `CAPTURED` -> `PaymentPostingService.post`. `Unknown` leaves the state and schedules back-off. Attempt numbers rise only after a `Refused` of that same operation. Capture refused with `CAPTURE_DEADLINE_PASSED` -> `FAILED` and `auth_void_status='PENDING'`. 20 failed posting attempts with no `pay:{id}` row -> `VOID_PENDING`.

`resolve` for a card in `PROCESSING`: call `gateway.resolve("{id}:capture:{n}")` outside the lock, then conditionally: tombstoned -> `FAILED`, and `auth_void_status='PENDING'` if an authorization exists (or may exist: an authorize outcome that is unknown is first read with `operation("{id}:authorize:{n}")`); captured -> `CAPTURED`; no answer -> `VOID_PENDING`. A tombstoned capture key is terminal for every attempt number. The left-over authorization is voided by the tracked void of Task 11.

The create endpoint calls `advance` repeatedly within a 5 s budget and returns the current object.

- [ ] **Step 1: Failing tests.** `CardPaymentIT`: success -> `succeeded`, one `CHARGE` clearing->revenue; decline -> `failed DECLINED`, no posting; capture timeout applied -> `processing`, then sweep -> `succeeded` with exactly one capture in the stub log; timeout not applied then resolve -> `failed`, stub shows tombstone, no capture ever, `auth_void_status='PENDING'`; resolve with gateway down -> `VOID_PENDING`. `ProviderRecoveryIT`: `crashDuringAuthorize` (hook after row commit) -> sweep completes with one authorization; `crashAfterCapture` (hook before posting) -> sweep posts once; two sweeps in parallel over 50 payments give 50 postings.
- [ ] **Step 2:** `... -pl ledger-service -am verify -Dtest=none -Dit.test='CardPaymentIT,ProviderRecoveryIT' NF` -> FAIL. **Step 3:** Implement. **Step 4:** module PASS.
- [ ] **Step 5: Commit** `git add services/ledger && git commit -m "feat(ledger): card payments with recovery" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`

### Task 11: Voids, escalation, retry-void

**Files:**
- Create: `ledger:provider/VoidDriver.java`; modify `PaymentController`, `ProviderRecoverySweep`
- Test: `ledger-test:provider/{ProviderVoidIT,ProviderRetryAfterRefusalIT}`

**Interfaces:**
- Produces: `void VoidDriver.advance(UUID paymentId)`; `POST /v1/payments/{paymentId}/retry-void {"mode":"VOID"|"REFUND"}` -> 202 view; 409 `NOT_ESCALATED` outside `VOID_ESCALATED`.
- `VOID_PENDING` steps: (1) settle the capture key (`gateway.operation`, else `resolve`): tombstoned -> `FAILED` (`LEDGER_UNRECOVERABLE`) with `auth_void_status='PENDING'` if authorized; captured -> (2) by `void_mode`, `voidCharge("{id}:void:{n}")` or `refund("{id}:void-refund:{n}", full)`; `Ok` -> `FAILED`, webhook `payment.failed`; `Refused` -> `attempts+1`, next `n`; `Unknown` -> `attempts+1`, same `n`. At 20 attempts -> `VOID_ESCALATED`, webhook `payment.attention`, alert. `retry-void` sets `void_mode`, resets `attempts`, raises `void_attempt` only if the last call was `Refused`, moves to `VOID_PENDING`. No ledger posting on any void path.
- Left-over authorization (`status='FAILED' AND auth_void_status='PENDING'`): same driver and keys (`{id}:void:{n}`), same retry rules; `Ok` -> `DONE`; 20 attempts -> `ESCALATED`, `attention=true`, webhook `payment.attention`, alert. The status stays `FAILED`: no money moved.

- [ ] **Step 1: Failing tests.** `voidsAndFails` (revenue account set `FROZEN` before posting: capture, then void, `failed`, zero postings); `crashDuringVoid` (hook after the gateway call: one void in the log); `escalates` (void always refused: after 20 -> `VOID_ESCALATED`, `attention=true`, one `payment.attention`); `refundInsteadOfVoid` (retry-void `REFUND`: one card refund of 45000, `failed`); `leftOverAuthorizationVoided` (capture tombstoned: one void, `auth_void_status='DONE'`, status unchanged). `ProviderRetryAfterRefusalIT` (refused then allowed: keys `:void:1` then `:void:2`; unknown then allowed: same key twice; never two successful operations).
- [ ] **Step 2:** `... -Dit.test='ProviderVoidIT,ProviderRetryAfterRefusalIT' NF` -> FAIL. **Step 3:** Implement. **Step 4:** PASS, module PASS.
- [ ] **Step 5: Commit** `git add services/ledger && git commit -m "feat(ledger): tracked voids with escalation" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`

### Task 12: Provider refunds

**Files:**
- Create: `ledger:provider/{RefundController,RefundService,RefundStore,RefundDriver,RefundView}.java`
- Test: `ledger-test:provider/{ProviderRefundIT,RefundMirrorsSourceIT,ProviderRefundCapConcurrencyIT}`

**Interfaces:**
- Produces: `POST /v1/payments/{paymentId}/refunds {reference, amountMinor, metadata, cancelledBy}`, `GET /v1/refunds/{id}`, `GET /v1/refunds/by-reference/{reference}`, `POST /v1/refunds/{id}/retry`. `RefundView(UUID refundId, UUID paymentId, String reference, String status /*processing|succeeded|failed*/, long amountMinor, String currency, UUID ledgerTransactionId, String failureCode, boolean attention)`. Webhooks `refund.succeeded|failed|attention` (`data.paymentId` set). `422 REFUND_EXCEEDS_PAYMENT {remainingMinor}`, `422 PAYMENT_NOT_SUCCEEDED`.
- Hash: `sha256("refund\n" + reference + "\n" + amountMinor + "\n" + paymentId)`.

Create, one transaction (replay first, then reserve the cap atomically):

```java
lockReference(merchant, "REFUND", r.reference());
var prior = replayOrConflict(merchant, key, hash);           // returns the current object if present
if (prior.isPresent()) return prior.get();
if (payment.status() != SUCCEEDED) throw new ProviderError(422, "PAYMENT_NOT_SUCCEEDED");
int n = jdbc.update("UPDATE provider_payment SET refund_reserved_minor = refund_reserved_minor + ? "
        + "WHERE payment_id = ? AND status = 'SUCCEEDED' "
        + "AND refund_reserved_minor + refunded_minor + ? <= amount_minor", amt, paymentId, amt);
if (n == 0) throw new ProviderError(422, "REFUND_EXCEEDS_PAYMENT").with("remainingMinor", remaining(paymentId));
store.insert(...);
```

Driver: card and not `card_refunded` -> if `card_attempt_refused` raise `card_attempt` and clear the flag; `gateway.refund("{refundId}:refund:{card_attempt}", chargeId, amt)`; `Refused` -> `FAILED`, set `card_attempt_refused`, release the reservation, webhook `refund.failed`; `Ok` -> `card_refunded=true`; `Unknown` -> keep. Then posting in one transaction: lock the refund row, require `PROCESSING`; debit revenue, credit `external-clearing-INR` (card) or the wallet; `poster.postInTransaction(req, "rfnd:" + refundId, hash, PostingOptions.refunding(chargeTxnId, reference, metadata))`; move reserved to refunded on `provider_payment`; `SUCCEEDED`; webhook. Lock order: refund row, accounts, charge row, then `provider_payment` row. Posting impossible after a card refund, or 20 attempts -> `ESCALATED`, cap stays reserved, webhook `refund.attention`. `retry`: `FAILED` re-reserves the cap (else 422), `ESCALATED` just reopens; both -> `PROCESSING`.

- [ ] **Step 1: Failing tests.** `RefundMirrorsSourceIT`: card refund debits revenue, credits clearing, after exactly one card refund; wallet refund credits the wallet, no gateway call; a wallet refund taking the balance above 2000000 succeeds. `ProviderRefundCapConcurrencyIT`: payment 45000, 10 concurrent creates of 9000: 5 accepted, 5 `422` with `remainingMinor=0`; ledger `refunded_minor=45000`. `ProviderRefundIT`: replay returns the current object; `crashBeforePosting` -> one card refund, one posting; card refusal -> `failed`, cap released, retry succeeds with key `:refund:2`; frozen wallet account -> `ESCALATED`, unfreeze, retry -> `succeeded` with no second card call.
- [ ] **Step 2:** `... -Dit.test='ProviderRefund*,RefundMirrors*' NF` -> FAIL. **Step 3:** Implement. **Step 4:** module PASS.
- [ ] **Step 5: Commit** `git add services/ledger && git commit -m "feat(ledger): partial refunds with cumulative cap" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`

### Task 13: Wallet balance and top-ups with limits (D14)

**Files:**
- Create: `ledger:provider/{CardObject,CardObjectStore,WalletController,TopupService,TopupStore,TopupPostingService}.java`
- Modify: `CardPaymentDriver` and `VoidDriver` to work on `CardObjectStore` (implemented by payments and top-ups: `CardObject lock(UUID id)`, `boolean move(UUID id, Status from, Status to, String failureCode, UUID ledgerTxnId)`), `application.yml` (`ledger.wallet.min-topup-minor=10000`, `max-topup-minor=1000000`, `max-balance-minor=2000000`)
- Test: `ledger-test:provider/{TopupIT,TopUpLimitConcurrencyIT}`

**Interfaces:**
- Produces: `GET /v1/wallets/{customerRef}` -> `{balanceMinor, currency:"INR"}`; `POST /v1/wallets/{customerRef}/topups {reference, amountMinor, currency, cardToken, customer?}` -> 201 `{topupId, reference, status, amountMinor, currency, ledgerTransactionId?, failureCode?, attention}`; `GET /v1/topups/by-reference/{reference}`; `POST /v1/topups/by-reference/{reference}/resolve`; webhooks `topup.succeeded|failed|attention`. `captureBy` of a top-up is `created_at + 10 min`. Hash `sha256("topup\n" + reference + "\n" + amount + "\n" + currency + "\nCARD\n" + customerRef)`.

Order inside create: reference advisory lock, replay, tombstone, token shape, then the wallet lock and limit:

```java
lockWallet(merchant, customerRef);    // pg_advisory_xact_lock on "wallet:" + merchant + ":" + customerRef
long pending = jdbc.queryForObject("SELECT coalesce(sum(amount_minor),0) FROM provider_topup "
        + "WHERE merchant_id=? AND customer_ref=? AND status NOT IN ('SUCCEEDED','FAILED')",
        Long.class, merchant, customerRef);
long balance = wallets.balance(merchant, customerRef);
if (amt < min || amt > max || balance + pending + amt > maxBalance)
    throw new ProviderError(422, "TOPUP_LIMIT_EXCEEDED");
ensureWalletAccount(merchant, customerRef);     // INSERT ... ON CONFLICT (account_ref) DO NOTHING
store.insert(...);                              // before any card call
```

The top-up posting transaction takes the **same wallet lock first**, then the top-up row (`CAPTURED` only), then posts clearing -> wallet, type `TOPUP`, key `tpup:{id}`. Void paths are those of Task 11.

- [ ] **Step 1: Failing tests.** `TopupIT`: amounts 9999 and 1000001 -> 422; 10000 and 1000000 accepted; a balance never topped up reads 0; success credits the wallet and sends `topup.succeeded`; decline -> `failed`; replay after limits are reached returns the stored object, not 422. `TopUpLimitConcurrencyIT`: balance 1500000, 20 concurrent top-ups of 100000: exactly 5 accepted, final balance 2000000; with postings delayed by a hook, still 5.
- [ ] **Step 2:** `... -Dit.test='TopupIT,TopUpLimitConcurrencyIT' NF` -> FAIL. **Step 3:** Implement. **Step 4:** module PASS (Tasks 9 to 12 still green after the extraction).
- [ ] **Step 5: Commit** `git add services/ledger && git commit -m "feat(ledger): wallet balance and limited top-ups" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`

### Task 14: Merchant report API

**Files:**
- Create: `ledger:provider/ReportController.java`
- Modify: `ReconciliationChecks`/`ReconciliationFindingsWriter` (negative wallet count in the run summary)
- Test: `ledger-test:provider/{ReportApiIT,NoPiiInWebhooksOrReportsIT}`

**Interfaces:**
- `GET /v1/reports/transactions?after=<cursor>&limit=<1..500, default 200>` -> `{items:[{ledgerTransactionId, type, reference, amountMinor, currency, createdAt, objectId, paymentId}], next}`; order `(created_at, id)`, cursor = base64url of `"<createdAt>|<id>"`; only rows whose `reference` belongs to this merchant's objects; rows younger than 5 s are withheld so a late commit cannot be skipped.
- `GET /v1/reports/integrity?fresh=true|false` -> `{runId, finishedAt, status, entriesImbalanceCount, accountBalanceMismatchCount, currencyMismatchCount, negativeWalletCount, deadWebhookCount, overdueObjectCount}`; `fresh=true` runs reconciliation first. `overdueObjectCount` = non-terminal provider objects older than 30 min.

- [ ] **Step 1: Failing tests.** `ReportApiIT`: 5 postings paged by 2 return each once; integrity of a healthy ledger is all zeros with `ledger.outbox.enabled=false`; a wallet balance forced to -1 by SQL gives `negativeWalletCount=1` and `accountBalanceMismatchCount=1`. `NoPiiInWebhooksOrReportsIT`: create payments, refunds, a top-up with `customer {name:"Asha Rao", email:"asha@example.test"}`; neither string appears in any webhook body, merchant API response, report, `transactions.metadata` or `description`, or captured logs.
- [ ] **Step 2:** `... -Dit.test='ReportApiIT,NoPiiInWebhooksOrReportsIT' NF` -> FAIL. **Step 3:** Implement. **Step 4:** module PASS.
- [ ] **Step 5: Commit** `git add services/ledger && git commit -m "feat(ledger): merchant report API" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`

### Task 15: Ledger Compose profile, networks, secrets

**Files:**
- Modify: `deploy/compose/docker-compose.yml`, `deploy/compose/.env.example`, `Makefile` (`up-ledger`, `env`; `down`/`reset`/`logs`/`ps` include profile `ledger`), `services/ledger/{ledger-service,gateway-simulator}/Dockerfile` (pin base images by digest, non-root)
- Create: `deploy/compose/ledger-postgres/init/01-roles.sh`

**Interfaces:**
- The standalone `services/ledger` stack that A2 left is unchanged; this task adds the SeatFlow deployment. Do not run both at once.
- Profile `ledger`: `ledger-postgres` (384m; databases `ledger_db`, `gateway_sim_db`; roles `ledger_owner` (Flyway), `ledger_app` (runtime, default privileges SELECT, INSERT, UPDATE, DELETE on the owner's tables), `sim_app`), `ledger-service` (512m, `SERVER_PORT=8080`, no host port), `gateway-simulator` (384m, `127.0.0.1:8095` -> public connector 8085, internal 8084 unpublished). `ledger-web` is added by Task 20. No RabbitMQ.
- Networks: `default` (SeatFlow), `provider` (all ledger containers), `provider-edge` (`ledger-service`, `payment` only). `payment` joins `default` and `provider-edge`.
- ledger-service env: `HOLDS_ENABLED`, `FX_ENABLED`, `FX_TRANSFER_SWEEP_ENABLED`, `LEDGER_OUTBOX_ENABLED` all `"false"`; `LEDGER_API_LEGACY_ENABLED=false`, `LEDGER_MERCHANT_ENABLED=true`, `LEDGER_WEBHOOK_URL=http://payment:8080/v1/provider/webhooks`. Simulator: `SIM_LEGACY_ENABLED=false`.
- `make env` appends when absent: `LEDGER_DB_OWNER_PASSWORD`, `LEDGER_DB_APP_PASSWORD`, `LEDGER_DB_SUPERUSER_PASSWORD`, `SIM_DB_PASSWORD`, `PROVIDER_API_KEY=sk_test_k1_$(openssl rand -hex 32)`, `LEDGER_MERCHANT_SECRET_KEYS` (same value), `LEDGER_PUBLISHABLE_KEY=pk_test_$(openssl rand -hex 16)`, `LEDGER_WEBHOOK_SECRETS=whsec_$(openssl rand -hex 32)`, `PROVIDER_WEBHOOK_SECRETS` (same value), `SIM_SERVICE_KEY`, `LEDGER_ADMIN_USER=ledgeradmin`, `LEDGER_ADMIN_PASSWORD`, `LEDGER_ADMIN_PASSWORD_BCRYPT='<hash>'` (single-quoted; generated with `docker run --rm httpd:2.4-alpine htpasswd -nbBC 10 x "$pw" | cut -d: -f2`). Values are never printed.

- [ ] **Step 1:** Add `$(COMPOSE) --profile core --profile ledger config -q` to `make lint` and an assertion that the config lists `ledger-service` -> FAIL (profile missing).
- [ ] **Step 2:** Implement. `up-ledger: env` runs `$(COMPOSE) --profile core --profile ledger up -d --build --wait` then seeds dev users.
- [ ] **Step 3:** `make lint && make reset && make up-ledger` -> all healthy; `docker stats --no-stream` recorded.
- [ ] **Step 4: Commit** `git add deploy Makefile services/ledger && git commit -m "feat(deploy): ledger profile with its own database and networks" -m "Run make reset." -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`

### Task 16: Provider smoke check, image scans, CI

**Files:**
- Create: `tools/checks/ledger.sh`
- Modify: `tools/lib.sh` (`SIM_PUBLIC_URL=http://127.0.0.1:8095`, `provider_curl()` running `compose exec -T ledger-service wget`), `Makefile` (`smoke-ledger`), `.github/workflows/ci.yml` (image scan matrix adds `ledger-service`, `gateway-simulator`; `compose-smoke` runs `up-ledger` and `smoke-ledger`), `README.md`

**Interfaces:** `bash tools/checks/ledger.sh` asserts: tokenize with the publishable key returns `tok_`; `POST /v1/charges` on 8095 is 404; `/v1/payments/by-reference/none` without a key is 401, with the key 404; a wallet payment for an empty wallet returns `failed`; from `ledger-service` and `gateway-simulator` the names `postgres`, `kafka`, `redis` do not resolve; `payment` can reach `ledger-service:8080/actuator/health`; the role `ledger_app` cannot `UPDATE pii_unmask_log`; no secret value of `.env` occurs in `compose logs`.

- [ ] **Step 1:** Write the script first and run it against the stack; every failing assertion drives a fix in Task 15's files.
- [ ] **Step 2:** `make up-ledger && make smoke-ledger` -> `0 failed`. actionlint as in A7. Trivy scan of both images; report findings, do not suppress.
- [ ] **Step 3: Commit** `git add tools Makefile .github README.md && git commit -m "ci: smoke and scan the payment provider" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`

### Task 17: GATE (D11): provider failure tests

**Files:**
- Create: `services/ledger/failure/{run.sh,lib.sh,docker-compose.failure.yml,sink.py,01-db-lost-during-posting.sh,02-kill-after-capture.sh,03-kill-during-refund.sh,04-kill-during-void.sh,05-gateway-down-and-slow.sh,06-webhook-sink-down.sh,07-two-replicas.sh}`, `ledger:provider/FailPoint.java`, `docs/ledger/provider-failure-tests.md`
- Modify: `services/ledger/Makefile` (`failure-test`)

**Interfaces:**
- `FailPoint.hit(String name)` calls `Runtime.getRuntime().halt(137)` when `ledger.failpoint` equals `name` **and** `ledger.failpoints.enabled=true`; startup fails if `ledger.failpoint` is set while disabled. Points: `after-capture`, `after-card-refund`, `after-void-call`.
- The tests run the SeatFlow deployment: `docker compose -f deploy/compose/docker-compose.yml -f services/ledger/failure/docker-compose.failure.yml --profile ledger`. The override points `LEDGER_WEBHOOK_URL` at `webhook-sink` (a `python:3.12-alpine` container on `provider-edge` running `sink.py`, which verifies signatures and appends bodies to a file) and publishes ledger-service on `127.0.0.1:8097`.
- `lib.sh` provides `assert_invariants`, run at the end of every scenario:

```sql
-- all must return 0
SELECT count(*) FROM (SELECT transaction_id FROM entries GROUP BY transaction_id, currency
  HAVING sum(CASE WHEN direction='DEBIT' THEN amount_minor ELSE -amount_minor END) <> 0) x;
SELECT count(*) FROM (SELECT reference FROM transactions WHERE transaction_type='CHARGE'
  GROUP BY reference HAVING count(*) > 1) x;
SELECT count(*) FROM provider_payment p WHERE p.status='FAILED'
  AND EXISTS (SELECT 1 FROM transactions t WHERE t.idempotency_key = 'pay:' || p.payment_id);
SELECT count(*) FROM webhook_event WHERE status = 'PENDING';
```
plus in `gateway_sim_db` (must be empty): `SELECT scope FROM sim_operation WHERE status='SUCCEEDED' GROUP BY scope HAVING count(*) > 1;` (refund scopes include the refund id, so two refunds of one charge are different scopes).

| Scenario | Action | Expected end state |
|---|---|---|
| 01 | `stop ledger-postgres` during 20 wallet and card creates, start after 10 s | each payment `succeeded` or `failed`; resends with the same keys replay |
| 02 | failpoint `after-capture`, create a card payment, restart without it | `succeeded`, one capture, one `CHARGE` |
| 03 | failpoint `after-card-refund` on a refund | `succeeded`, one card refund, one `REFUND` |
| 04 | revenue frozen, failpoint `after-void-call` | `failed`, one void, no posting |
| 05 | simulator stopped, then `TIMEOUT_APPLIED` and `TIMEOUT_NOT_APPLIED` per operation | no double card operation; `resolve` finishes unapplied ones |
| 06 | sink stopped for 2 min during 10 payments | all delivered after restart |
| 07 | `--scale ledger-service=2` (override drops the fixed host port), 200 mixed payments and refunds, kill one replica midway | invariants hold, each webhook delivered |

- [ ] **Step 1:** Write `run.sh` (runs all, prints a table, exit 1 on any failure) and scenario 01; `make -C services/ledger failure-test` -> FAIL (sink and failpoints missing).
- [ ] **Step 2:** Implement the rest. A failing scenario is a provider bug: fix it in its own commit with an IT that reproduces it.
- [ ] **Step 3:** Run the whole suite three times; record durations and results in `docs/ledger/provider-failure-tests.md`. **All three must pass. Task 22 and later must not start otherwise.**
- [ ] **Step 4: Commit** `git add services/ledger docs/ledger && git commit -m "test(ledger): provider failure tests, integration gate" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`

### Task 18: Ledger load test and hot-account decision

**Files:** Create `loadtest/ledger-payments.js`, `loadtest/results/<date>-ledger-payments.md`; modify `Makefile` (`loadtest-ledger`), `loadtest/README.md`.

**Interfaces:** `make loadtest-ledger` runs against the failure override (port 8097) with `PROVIDER_API_KEY` from the environment; scenario: 500 wallets pre-funded through top-ups, then 500 wallet payments plus 500 card payments with 100 VUs, then 200 refunds. Pass criterion (planner's proposal, see open items): 0 errors, create p95 < 2 s, all 1000 payments terminal within 60 s, `assert_invariants` clean.

- [ ] **Step 1:** Write the script with the thresholds. **Step 2:** `make loadtest-ledger`; record throughput, p95, p99, Postgres lock waits (`pg_stat_activity` sample), `docker stats`.
- [ ] **Step 3:** If the criterion fails because of waits on the revenue or clearing row, stop and report with the numbers; sharding (RFC 9.5) is a separate approved task. Do not tune silently.
- [ ] **Step 4: Commit** `git add loadtest Makefile && git commit -m "test(load): provider payment throughput" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`

### Task 19: Ledger admin API: login, masking, recorded unmask (D10)

**Files:**
- Create: `ledger:admin/{AdminAuthFilter,AdminSessionController,AdminReadController,UnmaskController,Masking}.java`
- Modify: `ledger-service/pom.xml` (add `spring-security-crypto`: BCrypt only; the full security starter would put a filter chain on every endpoint), `application.yml`
- Test: `ledger-test:admin/{MaskingTest,AdminViewAuthIT,AdminUnmaskAuditIT,NoCustomerPiiInLogsTest}`

**Interfaces:**
- `POST /admin-api/login {username,password}` -> 200 `{csrfToken}` + session cookie `HttpOnly; SameSite=Strict`, 15 min idle; 5 attempts per minute per IP then 429. `POST /admin-api/logout`.
- Every non-GET except login needs `X-CSRF-Token` equal to the session value (constant time), else 403.
- `GET /admin-api/{transactions,transactions/{id},accounts,reconciliation/runs,payments,payments/{id},refunds,topups}`; `POST /admin-api/payments/{id}/unmask {reason}` and `/admin-api/topups/{id}/unmask` -> `{name, email}`. No endpoint posts, reverses or transfers.
- `Masking.name("Asha Rao")` = `"A*** R**"`; `Masking.email("asha@example.test")` = `"a***@example.test"`; null stays null.

```java
@Transactional
public Pii unmask(String admin, String type, UUID id, String reason) {
    Pii pii = store.pii(type, id).orElseThrow(NotFound::new);
    jdbc.update("INSERT INTO pii_unmask_log (admin, object_type, object_id, reason) VALUES (?,?,?,?)",
            admin, type, id, reason);       // throws -> nothing is returned
    return pii;
}
```

- [ ] **Step 1: Failing tests.** Masking values above. `AdminViewAuthIT`: no session 401; wrong password 401; 6th attempt 429; POST without CSRF 403; `/v1/payments` with only the session cookie 401. `AdminUnmaskAuditIT`: list responses contain no full email; unmask writes one row; blank reason 400; with the insert forced to fail (revoke on the test role) the response is 500 without the email. `NoCustomerPiiInLogsTest`: all of the above plus create and error paths leave no name or email in logs.
- [ ] **Step 2:** `... -pl ledger-service -am verify -Dtest='MaskingTest,NoCustomerPiiInLogsTest' -Dit.test='Admin*IT' NF` -> FAIL. **Step 3:** Implement. **Step 4:** module PASS.
- [ ] **Step 5: Commit** `git add services/ledger && git commit -m "feat(ledger): admin API with masked customer data" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`

### Task 20: Ledger admin web view

A2 already removed the customer, holds and payment-rail screens and left the admin routes (accounts, transactions, reconciliation), which build but have no login and are not served.

**Files:**
- Modify: `services/ledger/web/src/{App.tsx,api/client.ts,api/client.test.ts,api/types.ts,ui/AppShell.tsx,ui/AppShell.test.tsx,pages/admin/{AdminLayout,AdminTransactions,AdminAccounts,AdminReconciliation}.tsx}` and the page tests, `web/nginx.conf`, `web/Dockerfile`, `web/package.json` (drop `oidc-client-ts`), `deploy/compose/docker-compose.yml` (`ledger-web`, 64m, network `provider`, `127.0.0.1:8096`)
- Create: `web/src/auth/{Login.tsx,session.tsx}`, `web/src/pages/admin/{AdminPayments.tsx,AdminPayments.test.tsx}`
- Delete: `web/src/auth/{AuthProvider.tsx,AuthProvider.test.tsx,oidcConfig.ts,roles.ts,roles.test.ts}`, `web/src/routes/{AuthCallback.tsx,RequireAuth.tsx,RequireAuth.test.tsx,RequireAdmin.tsx}`, `web/src/pages/NotAuthorized.tsx` (Keycloak login is replaced; their behaviour is gone)

**Interfaces:** `apiFetch<T>(path, options)` uses same-origin `/admin-api` with `credentials: 'same-origin'` and adds `X-CSRF-Token` on non-GET; nginx `location /admin-api/ { proxy_pass http://ledger-service:8080; }`. Screens: Payments (with refunds and `cancelledBy`), Transactions, Accounts, Reconciliation. The Reverse button is removed.

- [ ] **Step 1: Failing tests** (vitest): Transactions renders no "Reverse" button; Payments shows `a***@example.test`, clicking Unmask asks for a reason, posts it and shows the value; a 401 shows the login form.
- [ ] **Step 2:** `cd services/ledger/web && npm ci && npm test` -> FAIL. **Step 3:** Implement. **Step 4:** `npm test && npm run build` PASS; `make up-ledger`, open `http://127.0.0.1:8096`, log in, view a payment.
- [ ] **Step 5: Commit** `git add services/ledger/web deploy && git commit -m "feat(ledger-web): admin view with its own login" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`

---

# Payment service

### Task 21: Platform additions: back-off, leases, admin guard

**Files:**
- Create: `libs/platform/java/src/main/java/dev/seatflow/platform/{work/Backoff,work/LeaseClaims,admin/AdminGuard,admin/ApiException}.java` and tests
- Modify: the platform POM (add the Resilience4j Spring Boot starter that matches Boot 4: breakers and bulkheads are required by CLAUDE.md section 8)

**Interfaces:**

```java
public record Backoff(Duration base, Duration cap) {              // CHECKOUT(500ms,30s), SLOW(500ms,5m)
    public Duration delay(int attempt, double random01) {         // base*2^attempt, capped, then *(0.75 + 0.5*r)
        long ms = Math.min(cap.toMillis(), base.toMillis() << Math.min(attempt, 30));
        return Duration.ofMillis((long) (ms * (0.75 + 0.5 * random01)));
    }
}
public final class LeaseClaims {                                  // table/column names are constants, never input
    public List<UUID> claim(String table, String idColumn, String dueSql, String owner, Duration lease, int limit);
    public void release(String table, String idColumn, UUID id, String owner);
}
public class ApiException extends RuntimeException { public ApiException(int status, String code); }
public final class AdminGuard {
    public <T> T run(Authentication auth, String action, String targetId, String reasonCode, Supplier<T> work);
}
```

`claim` SQL:

```sql
UPDATE <t> SET lease_owner = ?, lease_expires_at = now() + make_interval(secs => ?)
 WHERE <id> IN (SELECT <id> FROM <t> WHERE (<dueSql>) AND (lease_expires_at IS NULL OR lease_expires_at < now())
                ORDER BY next_retry_at NULLS FIRST LIMIT ? FOR UPDATE SKIP LOCKED)
 RETURNING <id>
```

`AdminGuard.run`: without `ROLE_admin` write `AdminActionDenied` (own transaction, topic `admin.actions`, key = targetId, actor = caller) and throw `ApiException(403,"FORBIDDEN")`; run `work`; on `ApiException` or other failure write `AdminActionFailed` with the result code in a new transaction after rollback, then rethrow. Success is audited by the business event, not here. Admin routes use the default "authenticated" rule so that this guard sees non-admins.

- [ ] **Step 1: Failing tests.** For CHECKOUT: `delay(0,0.0)=375ms`, `delay(0,1.0)=625ms`, `delay(10,0.5)=30s`. Lease IT: two threads claiming 100 rows get disjoint sets; an expired lease is re-claimed. Guard IT: customer token -> 403 and one outbox row `AdminActionDenied`; `work` throwing `ApiException(409,"X")` inside a transaction -> rollback plus one `AdminActionFailed`.
- [ ] **Step 2:** `mvn -B -pl libs/platform/java -am verify` -> FAIL. **Step 3:** Implement. **Step 4:** PASS.
- [ ] **Step 5: Commit** `git add libs/platform/java && git commit -m "feat(platform-java): leases, back-off and admin guard" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`

### Task 22: Payment schema and pure state machines

**Files:**
- Create: `services/payment/src/main/resources/db/migration/V2__payment.sql`, `payment:domain/{PaymentStatus,PaymentTrigger,PaymentMachine,RefundStatus,RefundTrigger,RefundMachine,TopupStatus,TopupTrigger,TopupMachine,Decision}.java`
- Test: `payment-test:domain/{PaymentTransitionTableTest,RefundTransitionTableTest,TopupTransitionTableTest,NoDirectStatusWriteArchTest}`

**Interfaces:**
- `record Decision(Action action, String id)`; `enum Action { MOVE, STALE, IMPOSSIBLE, REJECT, QUARANTINE, FLAG }`.
- `Decision PaymentMachine.decide(PaymentStatus state, PaymentTrigger trigger)`; triggers `WORKER_TICK, ANSWER_SUCCEEDED, ANSWER_PROCESSING, ANSWER_UNCERTAIN, ANSWER_NO_MONEY, POSTED_MATCHED, POSTED_WRONG_AMOUNT, POSTED_OTHER_MISMATCH, ATTENTION, BOOKING_COMPENSATING, BOOKING_ENDED, REFUND_REQUESTED, TOPUP_REFUND_REQUESTED`. `RefundMachine.decide` and `TopupMachine.decide` likewise. The three tables are RFC 5.2, 5.3 and 5.4 copied cell by cell into the tests.

```sql
CREATE TABLE payment (
  payment_id uuid PRIMARY KEY, booking_id uuid NOT NULL UNIQUE, user_id text NOT NULL,
  method text NOT NULL CHECK (method IN ('CARD','WALLET')), card_token text, contact_name text, contact_email text,
  amount_paise bigint NOT NULL CHECK (amount_paise > 0), pay_by timestamptz NOT NULL,
  status text NOT NULL, failure_code text, provider_payment_id uuid, ledger_txn_id uuid, settled_via text,
  refunded_paise bigint NOT NULL DEFAULT 0, refund_reserved_paise bigint NOT NULL DEFAULT 0,
  refund_on_settle boolean NOT NULL DEFAULT false, posted_paise bigint, posted_currency text,
  verify_due_at timestamptz, escalated_at timestamptz, escalation_reason text,
  correlation_id text NOT NULL, trace_id text NOT NULL, retry_count int NOT NULL DEFAULT 0,
  next_retry_at timestamptz DEFAULT now(), lease_owner text, lease_expires_at timestamptz,
  captured_at timestamptz, version bigint NOT NULL DEFAULT 0,
  created_at timestamptz NOT NULL DEFAULT now(),
  CHECK (refunded_paise >= 0 AND refund_reserved_paise >= 0
         AND refunded_paise + refund_reserved_paise <= coalesce(posted_paise, amount_paise)));
CREATE TABLE refund (
  refund_id uuid PRIMARY KEY, payment_id uuid NOT NULL REFERENCES payment, booking_id uuid NOT NULL,
  kind text NOT NULL CHECK (kind IN ('PRIMARY','TOPUP')), reference text NOT NULL UNIQUE,
  amount_paise bigint NOT NULL CHECK (amount_paise >= 0), requested_paise bigint,
  reserved_paise bigint NOT NULL DEFAULT 0, fee_paise bigint NOT NULL DEFAULT 0, slab_percent int,
  trigger text NOT NULL, status text NOT NULL, escalation_reason text, provider_refund_id uuid,
  ledger_txn_id uuid, retry_count int NOT NULL DEFAULT 0, answered_attempts int NOT NULL DEFAULT 0,
  next_retry_at timestamptz DEFAULT now(), lease_owner text, lease_expires_at timestamptz,
  escalated_at timestamptz, version bigint NOT NULL DEFAULT 0,
  created_at timestamptz NOT NULL DEFAULT now(), UNIQUE (booking_id, kind));
CREATE TABLE booking_flag (booking_id uuid PRIMARY KEY, reason text NOT NULL, trigger text NOT NULL,
  payment_id uuid NOT NULL, at timestamptz NOT NULL DEFAULT now());
CREATE TABLE topup_request (booking_id uuid PRIMARY KEY, trigger text NOT NULL, event_id uuid NOT NULL,
  actor_id text NOT NULL, actor_role text NOT NULL, correlation_id text NOT NULL,
  at timestamptz NOT NULL DEFAULT now());
CREATE TABLE admin_request (admin_id text NOT NULL, idempotency_key text NOT NULL, request_hash char(64) NOT NULL,
  response_status int NOT NULL, response jsonb NOT NULL, PRIMARY KEY (admin_id, idempotency_key));
CREATE TABLE wallet_topup (
  topup_id uuid PRIMARY KEY, user_id text NOT NULL, idempotency_key text NOT NULL, request_hash char(64) NOT NULL,
  amount_paise bigint NOT NULL CHECK (amount_paise > 0), card_token text, contact_name text, contact_email text,
  status text NOT NULL, failure_code text, provider_topup_id uuid, ledger_txn_id uuid,
  retry_count int NOT NULL DEFAULT 0, next_retry_at timestamptz DEFAULT now(), lease_owner text,
  lease_expires_at timestamptz, version bigint NOT NULL DEFAULT 0,
  created_at timestamptz NOT NULL DEFAULT now(), UNIQUE (user_id, idempotency_key));
CREATE TABLE refund_policy (policy_id uuid PRIMARY KEY, version int NOT NULL UNIQUE, slabs jsonb NOT NULL,
  active boolean NOT NULL, created_by text NOT NULL, created_at timestamptz NOT NULL DEFAULT now());
CREATE UNIQUE INDEX one_active_policy ON refund_policy (active) WHERE active;
CREATE TABLE webhook_quarantine (id bigserial PRIMARY KEY, event_id uuid, reason text NOT NULL,
  raw_body text NOT NULL, handled_at timestamptz, at timestamptz NOT NULL DEFAULT now());
INSERT INTO refund_policy VALUES ('00000000-0000-4000-8000-000000000001', 1,
 '[{"minSeconds":172800,"inclusive":false,"percent":90},{"minSeconds":43200,"inclusive":true,"percent":75},{"minSeconds":14400,"inclusive":true,"percent":50}]',
 true, 'system', now());
```

- [ ] **Step 1: Failing tests.** Each table test is rows of `state,trigger,expected` covering **every** pair, and asserts the row count equals states x triggers. Examples: `UNKNOWN,POSTED_MATCHED,P6`; `CAPTURED,ANSWER_NO_MONEY,!`; `FAILED,POSTED_MATCHED,P9`; `INITIATED,POSTED_WRONG_AMOUNT,quarantine`; `FAILED_ESCALATED,ADMIN_RETRY,R7`. Arch test: scan main sources; SQL strings matching `SET\s+status` are allowed only in the `*Store` classes, whose status-writing methods take a `Decision`.
- [ ] **Step 2:** `mvn -B -pl services/payment -am verify -Dtest='*TransitionTableTest,NoDirectStatusWriteArchTest' -Dit.test=none NF` -> FAIL. **Step 3:** Implement; `PaymentApplicationIT` (A6) proves V2 applies. **Step 4:** PASS.
- [ ] **Step 5: Commit** `git add services/payment && git commit -m "feat(payment): schema and state machines" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`

### Task 23: Payment create, booking tombstone, booking consumer

**Files:**
- Create: `payment:{api/InternalPaymentController,app/PaymentCreator,app/BookingEventConsumer,store/PaymentStore,store/BookingFlagStore,store/RefundStore,store/Locks}.java`
- Test: `payment-test:{PaymentCreateIT,BookingFlagIT,InternalCallerAllowListIT}`

**Interfaces:**
- `POST /internal/v1/payments` (`azp=seatflow-booking`), header `Idempotency-Key: booking:{bookingId}:charge` (else 400), body `{bookingId, userId, amountPaise, currency, method, cardToken?, payBy, contactName, contactEmail}` -> 202 `PaymentSummary(paymentId, bookingId, status)`; 409 `BOOKING_CLOSED`, `PAY_BY_EXPIRED`.
- `GET /internal/v1/payments/by-booking/{bookingId}` -> `{paymentId, bookingId, status, amountPaise, currency, ledgerTransactionId, failureCode, escalationReason, postedPaise, postedCurrency, refundForced, refunds:[{refundId, kind, status, amountPaise}], topupParked}`; 404 `PAYMENT_NOT_FOUND`. `refundForced` is `refund_on_settle`.
- `void Locks.booking(UUID bookingId)` = `pg_advisory_xact_lock(hashtextextended('booking:'||?,0))`.

```java
@Transactional
public PaymentRow create(CreatePayment c) {
    locks.booking(c.bookingId());                                  // always first, row or no row
    var existing = payments.findByBooking(c.bookingId());
    if (existing.isPresent()) return existing.get();               // before pay_by, flag, token, state checks
    if (flags.exists(c.bookingId())) throw new ApiException(409, "BOOKING_CLOSED");
    if (!payments.dbNow().isBefore(c.payBy())) throw new ApiException(409, "PAY_BY_EXPIRED");
    PaymentRow row = payments.insertInitiated(c);
    outbox.add(events.paymentInitiated(row), "payment.events", row.paymentId().toString());
    return row;
}
```

Consumer group `payment-service-booking` (RFC 5.2). For `BookingCompensating`, `BookingExpired`, `BookingFailed`, inside `InboxGuard.once`: `locks.booking`; upsert `booking_flag(reason, trigger, payment_id = existing or random)`; then if no payment row: only `BookingCompensating` publishes `PaymentFailed{failureCode:"NO_PAYMENT"}` with the flag's `payment_id` (**again for every new eventId**, so a re-issued request is answered); else lock the row and apply the grid: `INITIATED` -> P8; in-flight states -> `refund_on_settle=true` (and `next_retry_at=now()` for `UNKNOWN`); `SETTLED` + Compensating -> full refund (wired in Task 24).

- [ ] **Step 1: Failing tests.** `PaymentCreateIT`: first call 202 `INITIATED` plus one `PaymentInitiated`; replay returns the same id, one event; replay **after** `payBy` passes is still 202; new booking with `payBy = now-1s` -> 409 `PAY_BY_EXPIRED`, no row. `BookingFlagIT.noLateCharge`: Compensating with no row -> flag and `PaymentFailed(NO_PAYMENT)`; later create -> 409 `BOOKING_CLOSED`; 100 races of create vs compensating end either (row, then `FAILED` by P8) or (no row, 409). `InternalCallerAllowListIT`: `seatflow-notification` token -> 403; customer -> 403.
- [ ] **Step 2:** `mvn -B -pl services/payment -am verify -Dtest=none -Dit.test='PaymentCreateIT,BookingFlagIT,InternalCallerAllowListIT' NF` -> FAIL. **Step 3:** Implement. **Step 4:** PASS.
- [ ] **Step 5: Commit** `git add services/payment && git commit -m "feat(payment): create payment and booking tombstone" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`

### Task 24: Refund creation, cap and policy store

**Files:**
- Create: `payment:{app/RefundCreator,app/RefundCommand,app/PolicyService,api/InternalPolicyController}.java`
- Modify: `BookingEventConsumer` (`RefundRequested`, `RefundTopUpRequested`, compensating of a settled payment)
- Test: `payment-test:{RefundCreatorIT,RefundRejectedIT,RefundRejectedAmountIT,TopUpRefundIT,RefundCapConcurrencyIT}`

**Interfaces:**
- `enum Basis { POLICY, FULL, MISMATCH, TOPUP }`; `record RefundCommand(UUID bookingId, RefundKind kind, Basis basis, Long requestedPaise, Integer slabPercent, String trigger, EventContext ctx)`; `RefundOutcome RefundCreator.create(PaymentRow locked, RefundCommand cmd)` (`Propagation.MANDATORY`; the caller holds `SELECT ... FOR UPDATE` on the payment), `enum RefundOutcome { CREATED, EXISTS, PARKED, NOTHING, REJECTED }`.
- `GET /internal/v1/refund-policies/active` -> `{policyId, version, slabs:[{minSeconds, inclusive, percent}]}`.

```java
if (refunds.find(b, kind).isPresent()) return EXISTS;                      // before any cap check
if (kind == TOPUP && refunds.find(b, PRIMARY).isEmpty()) { parked.insert(cmd); return PARKED; }
long ceiling = Objects.requireNonNullElse(p.postedPaise(), p.amountPaise());
long available = ceiling - p.refundedPaise() - p.refundReservedPaise();
long computed = switch (cmd.basis()) {
    case POLICY   -> Math.multiplyExact(p.amountPaise(), cmd.slabPercent()) / 100;
    case FULL     -> available;
    case MISMATCH -> p.postedPaise();
    case TOPUP    -> p.amountPaise() - refunds.find(b, PRIMARY).get().amountPaise();
};
boolean badAmount = cmd.basis() == Basis.POLICY && cmd.requestedPaise() != computed;
if (computed == 0 && !badAmount) return NOTHING;
boolean overCap = computed > available;
UUID id = UUID.randomUUID();
if (!badAmount && !overCap) {
    payments.reserve(p.paymentId(), computed);                             // conditional update, must hit 1 row
    refunds.insert(id, cmd, REQUESTED, computed, computed, null);          // + RefundCreated
} else {
    long reserve = Math.max(0, Math.min(computed, available));
    if (reserve > 0) payments.reserve(p.paymentId(), reserve);
    refunds.insert(id, cmd, FAILED_ESCALATED, computed /* R2: never the requested value */, reserve,
            badAmount ? "REJECTED_AMOUNT" : "REJECTED_CAP");               // + RefundRejected, alert
}
if (kind == PRIMARY) parked.consume(b).ifPresent(t -> create(payments.reload(p), t.toCommand()));
```

`reference` = `refund:{bookingId}` or `refund:{bookingId}:topup`; `requested_paise` = `cmd.requestedPaise()` (audit only, never paid); `fee_paise` = `amount - computed` for `POLICY`, else 0. A refund request for a payment that is not `SETTLED` is `ImpossibleEventException` (RFC 5.2 `!`).

- [ ] **Step 1: Failing tests** (payment 45000, `SETTLED`):
  - `POLICY, slab 75, requested 33750` -> `REQUESTED` 33750, reserved 33750, fee 11250.
  - `RefundRejectedAmountIT`: `POLICY, slab 75, requested 40000` -> `FAILED_ESCALATED`, `amount_paise=33750`, `requested_paise=40000`, reserved 33750, fee 11250, `REJECTED_AMOUNT`, `RefundRejected`; a later top-up is 11250.
  - amount 10001, slab 50 -> 5000 (floor).
  - `FULL` after `refund_on_settle` already created one -> `EXISTS`, no second event.
  - top-up before primary -> `PARKED`; then primary 33750 -> both rows, top-up 11250, cap total 45000.
  - top-up when primary refunded 100% -> `NOTHING`.
  - `POLICY` 90 with 20000 already reserved -> `REJECTED_CAP`, amount 40500, reserved 25000.
  - `RefundCapConcurrencyIT`: 10 threads creating `PRIMARY` -> one row, reservation within the cap.
  - Mismatch: `posted_paise=50000`, `amount=45000`, `MISMATCH` -> 50000.
- [ ] **Step 2:** `... -Dit.test='Refund*IT,TopUpRefundIT' NF` -> FAIL. **Step 3:** Implement. **Step 4:** PASS.
- [ ] **Step 5: Commit** `git add services/payment && git commit -m "feat(payment): refund creation under cap, parked top-up, policy store" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`

### Task 25: Provider client and payment worker

**Files:**
- Create: `payment:{provider/ProviderClient,provider/ProviderAnswer,provider/ProviderModels,app/PaymentWorker,app/PaymentTransitions}.java`, `payment-test:testsupport/StubProvider.java` (serves `tests/contracts/provider/*.json`)
- Modify: `application.yml` (`provider.base-url`, `provider.api-key` from `PROVIDER_API_KEY`; connect 500 ms, read 8 s; Resilience4j breaker and bulkhead `provider`)
- Test: `payment-test:{provider/ProviderAnswerTest,PaymentWorkerIT,PaymentProviderDownIT}`

**Interfaces:**

```java
sealed interface ProviderAnswer {
  record Succeeded(ProviderPayment p) implements ProviderAnswer {}
  record Processing(ProviderPayment p) implements ProviderAnswer {}      // p.attention() may be true
  record NoMoney(String code) implements ProviderAnswer {}               // closed list only
  record NotFound() implements ProviderAnswer {}                         // only from by-reference queries
  record Uncertain(String code, boolean alert) implements ProviderAnswer {}
}
record ProviderPayment(UUID paymentId, String reference, String status, long amountMinor, String currency,
                       UUID ledgerTransactionId, String failureCode, boolean attention) {}
ProviderAnswer createPayment(String idempotencyKey, CreateProviderPayment body);
ProviderAnswer byReference(String reference);
ProviderAnswer resolve(String reference);
```

```java
static ProviderAnswer classify(int status, String code, ProviderPayment body) {
    if (status / 100 == 2 && body != null) return switch (body.status()) {
        case "succeeded" -> new Succeeded(body);
        case "failed" -> new NoMoney(Objects.toString(body.failureCode(), "FAILED"));
        case "processing" -> new Processing(body);
        default -> new Uncertain("BAD_BODY", true);
    };
    if (status == 422 && ("CAPTURE_DEADLINE_PASSED".equals(code) || "INVALID_TOKEN".equals(code))) return new NoMoney(code);
    if (status == 409 && "REFERENCE_TOMBSTONED".equals(code)) return new NoMoney(code);
    return new Uncertain(status + ":" + code, status < 500);
}
```

I/O errors, timeouts and an open breaker are `Uncertain(…, false)`. A 404 is `NotFound` only from `byReference`.

Worker (1 s tick, `LeaseClaims` on `payment`):

| Claimed state | Step |
|---|---|
| `INITIATED` | tx: `locks.booking`, row `FOR UPDATE`; flagged or `now >= pay_by` -> P8; else P2. After commit call `createPayment` |
| `CAPTURE_PENDING` with expired lease | P4 |
| `UNKNOWN` | `byReference`; found -> apply; `NotFound` and `now < pay_by` -> resend `createPayment` with the same key; `NotFound`/`Processing` and `now >= pay_by` -> `resolve` and apply |
| `CAPTURED` (older than 5 s) | `byReference` and apply |

`PaymentTransitions.apply(UUID paymentId, ProviderAnswer a, Via via)` locks the row, maps to a `PaymentTrigger`, asks `PaymentMachine`, and updates with `WHERE payment_id=? AND status=? AND version=?`; zero rows -> re-read and re-evaluate. P3 stores `provider_payment_id`, `ledger_txn_id`, `captured_at`; a create response **never** moves to `SETTLED`. P4 publishes `PaymentOutcomeUnknown`. P5/P8 publish `PaymentFailed` and null `card_token`, `contact_name`, `contact_email`. The provider request: `Idempotency-Key: booking:{bookingId}:charge`, `reference=bookingId`, `captureBy=pay_by`, metadata `{bookingId, correlationId, causationId, traceId}`, `customer{name,email}`.

- [ ] **Step 1: Failing tests.** `ProviderAnswerTest`: one row per fixture, including `401`, `403`, `404`, `408`, `429`, `409 IDEMPOTENCY_CONFLICT`, `409 REFERENCE_ALREADY_USED`, all `Uncertain` with alert. `PaymentWorkerIT`: create succeeded -> `CAPTURED` (not `SETTLED`); `crashAfterInitiated`; `crashDuringProviderCall` -> `UNKNOWN`, then query, no second create after `pay_by`; `nonDefinitiveAnswers` stays `UNKNOWN`, never `FAILED`; decline -> `FAILED`, token and PII null. `PaymentProviderDownIT`: stub down: `UNKNOWN`; back before `pay_by`: resent with the same key; after `pay_by`: `resolve` -> `FAILED REFERENCE_TOMBSTONED`.
- [ ] **Step 2:** `... -Dtest=ProviderAnswerTest -Dit.test='PaymentWorkerIT,PaymentProviderDownIT' NF` -> FAIL. **Step 3:** Implement. **Step 4:** PASS.
- [ ] **Step 5: Commit** `git add services/payment && git commit -m "feat(payment): provider client and charge worker" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`

### Task 26: Webhook receiver, matching and settlement (P6, P7, P9, P10)

**Files:**
- Create: `payment:{webhook/SignatureVerifier,webhook/WebhookSignatureFilter,webhook/WebhookController,webhook/WebhookHandler,app/Matcher,app/SettlementService,app/MismatchVerifier}.java`
- Test: `payment-test:{webhook/WebhookSignatureTest,app/MatcherTest,WebhookReceiverIT,StatusQueryIT,MismatchedPostingIT,LatePostingAfterFailedIT,PaymentAttentionIT}`

**Interfaces:**
- `POST /v1/provider/webhooks`, registered as the single exempt method and path of A5's security configuration together with `WebhookSignatureFilter`. 401 on bad signature; 413 above 16 KB; 200 only after commit.
- `PROVIDER_WEBHOOK_SECRETS` (comma list).

```java
public boolean verify(String header, byte[] rawBody, Instant now) {
    if (header == null) return false;
    Long t = null; List<byte[]> sigs = new ArrayList<>();
    for (String part : header.split(",")) {
        String[] kv = part.split("=", 2);
        if (kv.length != 2) return false;
        if (kv[0].equals("t")) t = parseLongOrNull(kv[1]);
        else if (kv[0].equals("v1")) { byte[] s = hexOrNull(kv[1]); if (s != null) sigs.add(s); }
    }
    if (t == null || Math.abs(now.getEpochSecond() - t) > 300) return false;
    boolean ok = false;
    for (byte[] secret : secrets) {
        byte[] expected = hmacSha256(secret, (t + ".").getBytes(UTF_8), rawBody);
        for (byte[] sig : sigs) ok |= MessageDigest.isEqual(expected, sig);   // no early exit
    }
    return ok;
}
```

Verification runs on the raw bytes before any JSON parsing.

```java
static Match match(PaymentRow p, ProviderPayment r) {        // only for r.status == "succeeded"
    if (!r.reference().equals(p.bookingId().toString())) return OTHER;
    if (p.providerPaymentId() != null && !p.providerPaymentId().equals(r.paymentId())) return OTHER;
    if (r.ledgerTransactionId() == null) return OTHER;
    if (p.ledgerTxnId() != null && !p.ledgerTxnId().equals(r.ledgerTransactionId())) return OTHER;
    if (r.amountMinor() != p.amountPaise() || !"INR".equals(r.currency())) return WRONG_AMOUNT;
    return MATCHED;
}
```

`WebhookHandler.handle` (one transaction): if `processed_event('payment-webhook', id)` exists -> 200. Find the payment by `reference` and lock it; unknown reference or `OTHER` -> insert `webhook_quarantine` (no inbox row), alert, 200. `WRONG_AMOUNT` -> quarantine (no inbox row), alert, and for `CAPTURE_PENDING|UNKNOWN|CAPTURED|FAILED` set `verify_due_at=now()`. Otherwise `inbox.once(...)` applying: `payment.succeeded` -> `SettlementService.settle`; `payment.failed` -> P5 grid; `payment.attention` -> P4 or `escalated_at`. `refund.*` and `topup.*` types are routed by Tasks 27 and 28 (until then quarantined with reason `UNHANDLED`).

`SettlementService.settle(PaymentRow locked, ProviderPayment r, Via via)`: P6 (`CAPTURE_PENDING|UNKNOWN`: publish `PaymentCaptured`, `LedgerTransactionPosted`, `PaymentSettled{refundForced:false}`), P7 (`CAPTURED`), P9 (`FAILED`: set `refund_on_settle`, alert, `refundForced:true`). In the same transaction set `ledger_txn_id`, `settled_via`, null token and PII, and if `refund_on_settle` call `RefundCreator.create(…, FULL, trigger = booking_flag.trigger or SYSTEM)`. `SETTLED` -> no-op. A mismatched payment (`escalation_reason='MISMATCH'`) ignores every later payment trigger.

`MismatchVerifier` (claims `verify_due_at <= now()`): `byReference`; unreachable -> reschedule with back-off, no refund; matching record -> `settle`; wrong amount or currency -> P10 in one transaction: `status=CAPTURED`, `escalation_reason='MISMATCH'`, `posted_paise`, `posted_currency`, null `card_token`, `contact_name`, `contact_email`, `RefundCreator.create(MISMATCH, SYSTEM)`, publish `PaymentMismatched`, alert, clear `verify_due_at`. A posted currency other than INR cannot be refunded by an INR-only provider: record the refund row `FAILED_ESCALATED` for manual action (stub test only).

- [ ] **Step 1: Failing tests.** `WebhookSignatureTest`: the fixture vector verifies at `now=1765000000` and `1765000300`, fails at `1765000301`, with a flipped body byte, with an unknown secret; either of two secrets verifies; malformed headers (`""`, `t=abc,v1=00`, no `v1`) are false. `WebhookReceiverIT`: `duplicate`; `beforeResponse` (webhook while `CAPTURE_PENDING` -> `SETTLED`, the later create response changes nothing); `afterQuery`; `crashBeforeCommit` (non-2xx, redelivery applies once); `mismatch` (quarantine, no `processed_event`); `redeliverAfterFix`; 17 KB -> 413. `StatusQueryIT.settlesWithoutWebhook` (`settled_via=STATUS_QUERY`). `LatePostingAfterFailedIT`: P9 gives `PaymentSettled(refundForced)` and one `RefundCreated` of 45000. `MismatchedPostingIT.refundsExactlyPosted` with posted 40000 and 50000; `.neverConfirms` (no `PaymentSettled`, PII null); `.queryDecides`.
- [ ] **Step 2:** `... -Dtest='WebhookSignatureTest,MatcherTest' -Dit.test='WebhookReceiverIT,StatusQueryIT,MismatchedPostingIT,LatePostingAfterFailedIT,PaymentAttentionIT' NF` -> FAIL. **Step 3:** Implement. **Step 4:** PASS.
- [ ] **Step 5: Commit** `git add services/payment && git commit -m "feat(payment): verified webhooks, matching and settlement" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`

### Task 27: Refund worker, refund webhooks, admin endpoints

**Files:**
- Create: `payment:{app/RefundWorker,app/RefundTransitions,app/AdminIdempotency,api/AdminController}.java`
- Modify: `ProviderClient`, `WebhookHandler`, `PolicyService`
- Test: `payment-test:{RefundWorkerIT,RefundCrashIT,RefundEscalationIT,AdminAuditIT,AdminIdempotencyIT}`

**Interfaces:**
- `ProviderClient.createRefund(String reference, UUID providerPaymentId, long amountMinor, Map<String,String> metadata, String cancelledBy)`, `refundByReference(String)`, `retryRefund(UUID providerRefundId)`, `retryVoid(UUID providerPaymentId, String mode)`.
- `cancelledBy`: `CUSTOMER` -> `CUSTOMER`; `ADMIN_CANCEL` -> `ADMIN`; `SHOW_CANCELLED|SHOW_RESCHEDULED` -> `VENUE`; anything else -> `SYSTEM`.
- Refund answers: 2xx `processing|succeeded` -> accepted (R3 from `UNKNOWN`, never `SETTLED` from a create); 2xx `failed` or `attention`, `400|404|409|422` -> R6; timeout, I/O, 5xx, `401|403|408|429` -> R4. Only answered requests increment `answered_attempts`; at 20 -> R6.
- Worker per the RFC 5.3 grid: `REQUESTED` -> R2; `PENDING` older than 5 s -> query; `UNKNOWN` -> query, 404 -> R2 resend with key = `reference`; `FAILED_ESCALATED` -> query every 15 min. Alert once when unsettled over 1 h.
- R5 (webhook or query, matched on provider payment id, reference, amount), one transaction:

```sql
UPDATE payment SET refund_reserved_paise = refund_reserved_paise - :reserved,
                   refunded_paise = refunded_paise + :amount WHERE payment_id = :pid;
UPDATE refund SET status='SETTLED', reserved_paise=0, ledger_txn_id=:txn, version=version+1
 WHERE refund_id=:rid AND status=:from AND version=:v;
```
  then `LedgerTransactionPosted(REFUND)` and `RefundSettled`. Zero rows in the second statement rolls back both.
- Admin (all through `AdminGuard`, `Idempotency-Key` required):
  - `POST /admin/v1/refunds/{id}/retry {reasonCode}` (R7)
  - `POST /admin/v1/payments/{id}/retry-void {mode, reasonCode}` -> provider `retry-void`
  - `POST /admin/v1/refund-policies {slabs}` -> new version, previous deactivated, `RefundPolicyPublished`; 400 unless `minSeconds` strictly decreasing and `percent` within 0..100 and non-increasing.
- `Response AdminIdempotency.run(String adminId, String key, String requestHash, Supplier<Response> work)`: same key and hash replays the stored status and body; different hash 409 `IDEMPOTENCY_CONFLICT`; the row is inserted in the same transaction as the work.

R7:

```java
if (r.status() != FAILED_ESCALATED) throw new ApiException(409, "NOT_ESCALATED");
if (r.amountPaise() == 0) throw new ApiException(409, "NOTHING_TO_REFUND");
long need = r.amountPaise() - r.reservedPaise();       // amount_paise is Payment's recomputed value (R2)
if (need > 0 && payments.reserve(p.paymentId(), need) == 0) throw new ApiException(409, "REFUND_EXCEEDS_PAYMENT");
refunds.move(r, PENDING, r.amountPaise() /* new reserved_paise */);    // + RefundRetried with the admin actor
// after commit: providerRefundId != null ? retryRefund(id) : createRefund(r.reference(), ... r.amountPaise() ...)
```

- [ ] **Step 1: Failing tests.** `RefundWorkerIT`: the success path settles only by webhook or query; `refunded_paise` correct; stub down for 100 ticks leaves `UNKNOWN`, `answered_attempts=0`; 20 answered 429 -> `FAILED_ESCALATED`. `RefundCrashIT.duringProviderCall`: query, same reference, one provider refund. `RefundEscalationIT`: provider `failed` -> escalated, reservation kept; admin retry -> `RefundRetried` -> settled, nothing reserved twice. R2 case: retry of the 40000-requested row of Task 24 sends `amountMinor=33750`. `AdminIdempotencyIT`: same key twice -> one retry, same response. `AdminAuditIT`: support token -> 403 + `AdminActionDenied`; retry of a `SETTLED` refund -> 409 + `AdminActionFailed`.
- [ ] **Step 2:** `... -Dit.test='Refund*IT,Admin*IT' NF` -> FAIL. **Step 3:** Implement. **Step 4:** PASS.
- [ ] **Step 5: Commit** `git add services/payment && git commit -m "feat(payment): refund execution, escalation and admin actions" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`

### Task 28: Wallet endpoints and top-ups; Payment in Compose against the provider

**Files:**
- Create: `payment:{api/WalletController,app/TopupService,app/TopupWorker,app/TopupTransitions}.java`
- Modify: `WebhookHandler`, `deploy/compose/docker-compose.yml` (payment env `PROVIDER_BASE_URL=http://ledger-service:8080`, `PROVIDER_API_KEY`, `PROVIDER_WEBHOOK_SECRETS`), `tools/checks/payment.sh`
- Test: `payment-test:{TopupIT,NoCustomerPiiInLogsTest}`

**Interfaces:**
- `GET /v1/wallet` -> `{balancePaise, currency}`; `POST /v1/wallet/topups` (`Idempotency-Key`) `{amountPaise, cardToken}` -> 202 `{topupId, status}`; `GET /v1/wallet/topups/{id}` (owner only, else 404). `customerRef` = JWT `sub`; name and email from claims.
- `ProviderClient.wallet(String customerRef)`, `createTopup(String key /* topup:{id} */, CreateProviderTopup body)`, `topupByReference(String)` (reference = `topupId`), `resolveTopup(String)`.
- Grid RFC 5.4; `NoMoney` for top-ups is `failed`, `422 INVALID_TOKEN`, `422 TOPUP_LIMIT_EXCEEDED`, `409 REFERENCE_TOMBSTONED`; resend only within 10 min of creation, else resolve. `SUCCEEDED` only via webhook or query, posted and matched (reference, amount, currency, transaction id): `LedgerTransactionPosted(TOPUP)`, `WalletToppedUp`; failure: `WalletTopUpFailed`. Early refusal in Payment for amounts outside 10000..1000000 -> 400 `AMOUNT_OUT_OF_RANGE`.

- [ ] **Step 1: Failing tests.** `TopupIT`: replay by key returns the same id; different body 409; every grid row via the stub; another user's id 404; `payment.events` key = `topupId`. `NoCustomerPiiInLogsTest`: run create payment, top-up and error paths; no name or email in logs or outbox rows. `payment.sh`: top up 50000 with a real token from the simulator, poll until `SUCCEEDED`, balance 50000.
- [ ] **Step 2:** `... -Dtest=NoCustomerPiiInLogsTest -Dit.test=TopupIT NF` -> FAIL. **Step 3:** Implement. **Step 4:** PASS; `make up-ledger && bash tools/checks/payment.sh` -> `0 failed`.
- [ ] **Step 5: Commit** `git add services/payment deploy tools && git commit -m "feat(payment): wallet top-ups, connected to the provider" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`

---

# Booking service

### Task 29: Booking schema and state machine

**Files:**
- Create: `services/booking/src/main/resources/db/migration/V2__booking.sql`, `booking:domain/{BookingStatus,Trigger,Facts,Code,BookingMachine}.java`, `booking:store/{BookingStore,SagaStore,Booking}.java`
- Test: `booking-test:domain/{BookingTransitionTableTest,NoDirectStatusWriteArchTest}`, `services/booking/src/test/resources/booking-grid.csv`

**Interfaces:**
- `enum BookingStatus { PENDING, RESERVING_SEATS, AWAITING_PAYMENT, PAYMENT_UNKNOWN, CONFIRMING_SEATS, CONFIRMED, FAILED_SEATS_UNAVAILABLE, FAILED_PAYMENT, COMPENSATING, REFUND_PENDING, REFUNDED, CANCELLATION_PENDING, CANCELLED, EXPIRED }`
- `enum Trigger { RESERVE_START, RESERVE_OK, RESERVE_REJECTED, PAY, SETTLED_MATCH, SETTLED_BAD, PAYMENT_FAILED, OUTCOME_UNKNOWN, FLAG_LEAD, UNKNOWN_DEADLINE, UNPAID_EXPIRY, SEATS_EXPIRED, CONFIRM_OK, RESERVATION_LOST, CUSTOMER_CANCEL, ADMIN_CANCEL, SHOW_INVALIDATED, RELEASED, REFUND_CREATED, REFUND_SETTLED, REFUND_OTHER }`
- `record Facts(boolean paymentRequested, boolean paymentSettled, boolean showInvalidated)`
- `record Code(Kind kind, int transition)`, `enum Kind { MOVE, STALE, IMPOSSIBLE, CONFLICT, REPLAY, DEFER, MIRROR, FLAG }`
- `static Code BookingMachine.decide(BookingStatus s, Trigger t, Facts f)`; `static BookingStatus target(int transition)`.
- `Booking BookingStore.lock(UUID id)` (`FOR UPDATE`); `boolean BookingStore.move(Booking b, int transition, Map<String,Object> columns)` = `UPDATE booking SET status=?, version=version+1, ... WHERE booking_id=? AND status=? AND version=?`.
- `void SagaStore.schedule(UUID bookingId, Saga saga, Step step, String releaseReason, Instant deadline)`, `void done(UUID, Step)`, `void retry(UUID, String code, Duration delay)`, `void stuck(UUID, String code)`; `enum Step { RESERVE_SEATS, START_PAYMENT, CONFIRM_SEATS, RELEASE_SEATS }`.

```sql
CREATE TABLE booking (
  booking_id uuid PRIMARY KEY, user_id text NOT NULL, contact_name text, contact_email text,
  show_id text NOT NULL, show_version bigint NOT NULL, show_starts_at timestamptz NOT NULL, venue_tz text NOT NULL,
  amount_paise bigint NOT NULL CHECK (amount_paise > 0), currency char(3) NOT NULL,
  hold_id text NOT NULL, fencing_generation bigint NOT NULL, fencing_counter bigint NOT NULL,
  status text NOT NULL, status_reason text, reserve_deadline timestamptz NOT NULL,
  reserved_until timestamptz, pay_by timestamptz, payment_method text, card_token text,
  payment_requested_at timestamptz, seat_flagged_at timestamptz, payment_id uuid, payment_settled_at timestamptz,
  refund_status text, topup_refund_status text, refund_policy_snapshot jsonb NOT NULL, cancellation jsonb,
  idempotency_key text NOT NULL, request_hash char(64) NOT NULL, correlation_id text NOT NULL, trace_id text NOT NULL,
  version bigint NOT NULL DEFAULT 0, created_at timestamptz NOT NULL DEFAULT now(),
  updated_at timestamptz NOT NULL DEFAULT now(), UNIQUE (user_id, idempotency_key));
CREATE INDEX booking_show_idx ON booking (show_id, status);
CREATE INDEX booking_status_idx ON booking (status, updated_at);
CREATE TABLE booking_seat (booking_id uuid NOT NULL REFERENCES booking, seat_id text NOT NULL,
  price_paise bigint NOT NULL, tier text NOT NULL, ownership_version bigint, PRIMARY KEY (booking_id, seat_id));
CREATE TABLE saga_state (booking_id uuid PRIMARY KEY REFERENCES booking, saga text NOT NULL, step text NOT NULL,
  last_ok_step text, status text NOT NULL, release_reason text, retry_count int NOT NULL DEFAULT 0,
  next_retry_at timestamptz DEFAULT now(), last_error_code text, compensation_status text,
  lease_owner text, lease_expires_at timestamptz, deadline_at timestamptz, version bigint NOT NULL DEFAULT 0);
CREATE TABLE ticket (ticket_id uuid PRIMARY KEY, booking_id uuid NOT NULL REFERENCES booking, show_id text NOT NULL,
  seat_id text NOT NULL, status text NOT NULL CHECK (status IN ('UNUSED','REDEEMED','VOID')),
  redeemed_at timestamptz, redeemed_by text, redeem_key text, UNIQUE (booking_id, seat_id));
CREATE TABLE show_snapshot (show_id text PRIMARY KEY, show_version bigint NOT NULL, status text NOT NULL,
  starts_at_utc timestamptz NOT NULL, invalidated_below_version bigint NOT NULL DEFAULT 0);
```

`booking-grid.csv` is RFC 5.1's trigger x state grid, one line per trigger: `trigger,PE,RS,AP,PU,CS,CO,FS,FP,CM,RP,RD,CP,CA,EX`, cells copied literally from the current RFC (note: the three refund rows are `-`, not `!`, in AP and PU). Examples:

```
SETTLED_MATCH,!,!,B6,B6,-,-,B16,B16,-,-,-,-,-,B16
SEATS_EXPIRED,-,B4,B9|B12,B12,-,!,-,-,-,-,-,!,-,-
SHOW_INVALIDATED,D,D,B10|B11,B11,D,B18,-,-,-,-,-,B23,B23,-
CONFIRM_OK,!,!,!,!,B14|B24,-,!,!,-,-,-,-,-,!
REFUND_CREATED,!,!,-,-,!,!,B20,B20,B20,-,-,m,m,B20
REFUND_SETTLED,!,!,-,-,!,!,B22,B22,B22,B22,-,m,m,B22
REFUND_OTHER,!,!,-,-,!,!,m,m,m,m,-,m,m,m
```

`B9|B12`: first when `!paymentRequested`; `B10|B11` likewise; `B14|B24`: second when `showInvalidated`. `B21` applies only when `!paymentSettled`, else `-`.

- [ ] **Step 1: Failing test:** read the CSV, assert `decide` for all 21 x 14 cells under both values of each relevant fact; fail if a (trigger, state) pair is absent. Arch test as in Task 22.
- [ ] **Step 2:** `mvn -B -pl services/booking -am verify -Dtest='BookingTransitionTableTest,NoDirectStatusWriteArchTest' -Dit.test=none NF` -> FAIL. **Step 3:** Implement `decide` as a switch on trigger then state. **Step 4:** PASS; `BookingApplicationIT` applies V2.
- [ ] **Step 5: Commit** `git add services/booking && git commit -m "feat(booking): schema and state machine" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`

### Task 30: CreateBooking, pricing port, policy snapshot, reads

**Files:**
- Create: `booking:{pricing/ShowPricingPort,pricing/FixtureShowPricing,pricing/ShowPricing,policy/PolicyCache,policy/PolicySnapshot,payment/PaymentClient,api/BookingController,api/BookingView,app/CreateBooking}.java`, `services/booking/src/main/resources/pricing-fixture.json`
- Test: `booking-test:{CreateBookingIT,PolicyCacheTest}`

**Interfaces:**
- `ShowPricing ShowPricingPort.get(String showId)`; `record ShowPricing(long showVersion, String status, Instant startsAtUtc, String venueTz, String currency, Map<String,Long> tiers, Map<String,String> seatTiers)`; unknown show -> 404 `SHOW_NOT_FOUND`. Fixture entries may give `"startsInHours": 72` instead of `startsAtUtc` (resolved once at load); path override `BOOKING_PRICING_FIXTURE`.
- `record PolicySnapshot(UUID policyId, int version, List<Slab> slabs)`, `record Slab(long minSeconds, boolean inclusive, int percent)`; `PolicySnapshot PolicyCache.current()`.
- `PolicySnapshot PaymentClient.activePolicy()` (service token; connect 500 ms, read 3 s).
- `POST /v1/bookings` (`Idempotency-Key`) `{showId, showVersion, holdId, fencing{generation,counter}, seatIds[]}` -> 201 `BookingView` (200 on replay); `GET /v1/bookings`, `GET /v1/bookings/{id}` (owner only, else 404). `BookingView(bookingId, status, statusReason, showId, showStartsAt, seats[{seatId,tier,pricePaise}], amountPaise, currency, reservedUntil, payBy, refund{status,amountPaise,feePaise}, topupRefundStatus)`.
- Request hash: `sha256(showId|showVersion|holdId|generation|counter|sorted,seatIds)`.

```java
public PolicySnapshot current() {                 // clock injected
    Cached c = cached.get();
    if (c != null && c.age(clock).compareTo(Duration.ofSeconds(60)) < 0) return c.value();
    try { return refresh(); }
    catch (Exception down) {
        if (c != null && c.age(clock).compareTo(Duration.ofHours(24)) < 0) return c.value();
        throw new ApiException(503, "POLICY_UNAVAILABLE");
    }
}
```

CreateBooking order: validate 1..6 distinct seat ids (`^[A-Za-z0-9_.:-]{1,32}$`) -> replay by `(sub, key)` (hash differs -> 409 `IDEMPOTENCY_CONFLICT`) -> pricing and policy (outside any transaction) -> transaction: insert `show_snapshot` if absent; refuse 409 `SHOW_CHANGED` if the snapshot is `CANCELLED`, its `show_version` is above the request, the request is below `invalidated_below_version`, or pricing `showVersion` differs from the request; insert booking `PENDING` with `reserve_deadline = now() + 10 min`, seats with prices, saga `CHECKOUT/RESERVE_SEATS`, `BookingCreated`. A unique violation on `(user_id, idempotency_key)` is caught outside the transaction and answered as a replay. Task 31 adds the inline reserve attempt.

- [ ] **Step 1: Failing tests.** `PolicyCacheTest` (fake clock): age 59 s no fetch; 61 s fetches; Payment down at age 23 h 59 min returns cached; at 24 h -> 503; never fetched -> 503. `CreateBookingIT`: tiers `{"GOLD":25000,"SILVER":15000}`, seats `A1` GOLD and `B1` SILVER -> amount 40000; replay; changed seats same key -> 409; 20 concurrent identical creates -> one booking; 7 seats -> 400; `dependencyDown` (no policy) -> 503 and zero rows; `stalePolicy`; another user's GET -> 404; client-supplied price fields are rejected as unknown (400).
- [ ] **Step 2:** `mvn -B -pl services/booking -am verify -Dtest=PolicyCacheTest -Dit.test=CreateBookingIT NF` -> FAIL. **Step 3:** Implement. **Step 4:** PASS.
- [ ] **Step 5: Commit** `git add services/booking && git commit -m "feat(booking): idempotent create with price and policy snapshot" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`

### Task 31: Seat client, saga runner, reserve and release steps

**Files:**
- Create: `booking:{seat/SeatClient,seat/ReserveResult,seat/ReleaseResult,seat/ConfirmResult,saga/SagaRunner,saga/SagaStepHandler,saga/StepOutcome,saga/ReserveStep,saga/ReleaseStep,saga/SagaSweep}.java`, `booking-test:testsupport/StubSeat.java` (serves `tests/contracts/seat`)
- Modify: `application.yml` (`seat.base-url`, connect 500 ms, read 3 s, breaker and bulkhead `seat`), `CreateBooking`, `deploy/compose/docker-compose.yml` (`SEAT_BASE_URL=http://seat:8080`), `tools/checks/booking.sh`
- Test: `booking-test:{ReserveTransientIT,ReserveDefinitiveIT,CheckoutCrashIT,SagaLeaseIT,ReleaseStaleIT,ReleaseCrashIT}`

**Interfaces:**

```java
sealed interface ReserveResult {
  record Reserved(Map<String,Long> versions, Instant reservedUntil) implements ReserveResult {}
  record Retry(String code) implements ReserveResult {}
  record Rejected(String code) implements ReserveResult {}
  record ContractBug(String code) implements ReserveResult {}
}
enum ConfirmResult { CONFIRMED, LOST, RETRY, BUG }
enum ReleaseResult { RELEASED, STALE, BUG, RETRY }
ReserveResult reserve(ReserveCommand c);   // body exactly bookingId, showId, holdId, userId, showVersion, fencing, deadline
ConfirmResult confirm(UUID bookingId, Map<String,Long> ownershipVersions);
ReleaseResult release(UUID bookingId, Map<String,Long> ownershipVersions, String reason);  // DELETE with a JSON body
sealed interface StepOutcome {
  record Done() implements StepOutcome {}
  record Retry(String code) implements StepOutcome {}
  record Stuck(String code) implements StepOutcome {}
}
interface SagaStepHandler { Step step(); StepOutcome run(UUID bookingId); }
void SagaRunner.runNow(UUID bookingId, Duration budget);
```

Reserve classification: 200 -> `Reserved`; 503, 500, other 5xx, I/O, timeout, `409 RESERVE_IN_PROGRESS` -> `Retry`; 401 -> refresh the token, `Retry`; `409 SEAT_CONFLICT|HOLD_INVALID|SHOW_VERSION_MISMATCH|SHOW_NOT_BOOKABLE|RESERVATION_EXPIRED`, `404 SHOW_NOT_FOUND` -> `Rejected`; 400, 403, 413, `409 BOOKING_ID_CONFLICT` -> `ContractBug`. Release: 200 -> `RELEASED`; `409 STALE_OWNERSHIP` -> `STALE`; `409 SEAT_CONFIRMED`, 400 -> `BUG`; else `RETRY`.

`ReserveStep`: B2 (commit) -> call -> transaction with the booking locked: if the status is no longer `RESERVING_SEATS`, only release what was reserved; `Reserved` with the same seat set and `reservedUntil - now > 60 s` -> B3 (store versions, `reserved_until`, `pay_by = reservedUntil - 60 s`, `BookingAwaitingPayment`); set mismatch or too little time -> B4 plus `RELEASE_SEATS` reason `RESERVE_FAILED`; `Rejected` -> B4; `ContractBug` -> B4 `INTERNAL_CONTRACT` and alert; `Retry` -> back-off, and if `now >= reserve_deadline` -> B4. The `deadline` sent is always the stored `reserve_deadline`.

`ReleaseStep`: `RELEASED` -> done (and B19 when the booking is `CANCELLATION_PENDING`); `STALE`/`BUG` -> saga `STUCK`, alert, booking unchanged; `RETRY` -> back-off without limit, alert after 60 s while `CANCELLATION_PENDING`.

`SagaSweep` (5 s): `LeaseClaims` on `saga_state` (id `booking_id`) where `status IN ('ACTIVE','STUCK') AND next_retry_at <= now()`; 5 minutes past `deadline_at` mark `STUCK` and count `saga_stuck{step}`; the booking is not changed and transient steps keep retrying (a `STALE`/`BUG` release sets `next_retry_at = NULL`).

- [ ] **Step 1: Failing tests.** `ReserveTransientIT.eachCode` (`GENERATION_RECOVERING`, `REDIS_UNAVAILABLE`, `DB_UNAVAILABLE`, `RESERVE_IN_PROGRESS`, timeout, 500: stays `RESERVING_SEATS`, retried with the same body, then succeeds). `ReserveDefinitiveIT.eachCode` -> `FAILED_SEATS_UNAVAILABLE` + `BookingFailed`; `.holdLostAfterDbError`; `reservedUntil = now+50s` -> B4 and one release. `CheckoutCrashIT.afterCreate`, `.seatCommittedNoReply`. `SagaLeaseIT`: two sweeps, one Seat call per step; a stale lease holder's write loses on `version`. `ReleaseStaleIT.neverSucceeds`. `ReleaseCrashIT.eachDecision`: hook after the decision commit; the sweep releases.
- [ ] **Step 2:** `... -pl services/booking -am verify -Dtest=none -Dit.test='Reserve*IT,CheckoutCrashIT,SagaLeaseIT,Release*IT' NF` -> FAIL. **Step 3:** Implement. **Step 4:** PASS; `make up && bash tools/checks/booking.sh` (seed a show with `seat-cli seed-show` using the pricing-fixture show id, hold as `customer1`, create the booking, expect `AWAITING_PAYMENT`) -> `0 failed`.
- [ ] **Step 5: Commit** `git add services/booking deploy tools && git commit -m "feat(booking): reserve step with saga leases" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`

### Task 32: Tickets, signing keys, redemption

**Files:**
- Create: `booking:ticket/{TicketSigner,TicketKeyRing,TicketStore,TicketIssuer,TicketController,ScannerController,Redemption}.java`
- Modify: `tools/devkeys/main.go` (`-ticket` prints `TICKET_KEYS_JSON_B64=`; default output unchanged), `Makefile` (`env`), `deploy/compose/.env.example` comment, `deploy/compose/docker-compose.yml`
- Test: `booking-test:{ticket/TicketSigningTest,TicketRedemptionRaceIT,TicketRedeemIT}`

**Interfaces:**
- `String TicketSigner.sign(UUID ticketId)` -> `v1.<ticketId>.<kid>.<base64url signature>`; `Optional<UUID> TicketSigner.verify(String token)`; Ed25519 over `"seatflow-ticket-v1|" + ticketId + "|" + kid`.
- Key ring: base64 of `{"active":"k1","keys":{"k1":{"private":"<b64 PKCS8>","public":"<b64 X.509>"}}}`; retired keys may omit `private`.
- `List<UUID> TicketIssuer.issue(Booking b)` (`MANDATORY`; one per seat, `UNUSED`).
- `GET /v1/bookings/{id}/tickets` (owner; `CONFIRMED` only, else 409) -> `[{ticketId, seatId, token}]`.
- `POST /v1/scanner/redeem` (role `support`, `Idempotency-Key`) `{token, showId}` -> 200 `{ticketId, seatId, redeemedAt}`; 409 `ALREADY_REDEEMED|TICKET_VOID|WRONG_SHOW|OUTSIDE_WINDOW`, 404 `UNKNOWN_TICKET`, 400 `BAD_SIGNATURE`.
- `List<TicketRow> TicketStore.lockForBooking(UUID bookingId)` (`ORDER BY ticket_id FOR UPDATE`, used by cancellation), `int voidUnused(UUID bookingId)`.

```java
@Transactional
public Result redeem(UUID ticketId, String showId, String staff, String key) {
    TicketRow t = store.find(ticketId).orElseThrow(() -> new ApiException(404, "UNKNOWN_TICKET"));
    Instant start = bookings.startsAt(t.bookingId()), now = store.dbNow();
    boolean inWindow = !now.isBefore(start.minus(before)) && !now.isAfter(start.plus(after));
    if (inWindow && jdbc.update("UPDATE ticket SET status='REDEEMED', redeemed_at=now(), redeemed_by=?, redeem_key=? "
            + "WHERE ticket_id=? AND status='UNUSED' AND show_id=?", staff, key, ticketId, showId) == 1) {
        outbox.add(redeemed(t, staff), "booking.events", t.bookingId().toString());
        return Result.ok(store.find(ticketId).get());
    }
    TicketRow current = store.find(ticketId).orElseThrow();   // fresh statement: sees the winner
    if ("REDEEMED".equals(current.status()) && key.equals(current.redeemKey())) return Result.ok(current);
    String code = !current.showId().equals(showId) ? "WRONG_SHOW" : "VOID".equals(current.status()) ? "TICKET_VOID"
            : "REDEEMED".equals(current.status()) ? "ALREADY_REDEEMED" : "OUTSIDE_WINDOW";
    outbox.add(rejected(t, code), "booking.events", t.bookingId().toString());
    return Result.refused(code);                              // returned, not thrown, so the audit event commits
}
```

Lock order: ticket rows are locked before any outbox write (here and in cancellation), so the two cannot deadlock on `aggregate_seq`. Unknown and forged tokens are only logged and counted.

- [ ] **Step 1: Failing tests.** `TicketSigningTest`: round trip; altered ticket id or kid rejected; unknown kid rejected; an old public key still verifies after `active` switches; `v2.` prefix rejected. `TicketRedemptionRaceIT`: 20 concurrent scans with distinct keys -> one 200, 19 `ALREADY_REDEEMED`; same key retried -> 200 same `redeemedAt`. `TicketRedeemIT` (tickets inserted through `TicketIssuer`): window at `start-2h` and `start+4h` accepted, 1 s beyond rejected; wrong show; void; customer token 403; one `TicketRedemptionRejected` per refused attempt; the token never appears in an outbox row or log.
- [ ] **Step 2:** `mvn -B -pl services/booking -am verify -Dtest=TicketSigningTest -Dit.test='TicketRedeem*,TicketRedemption*' NF` -> FAIL. **Step 3:** Implement. **Step 4:** PASS.
- [ ] **Step 5: Commit** `git add services/booking tools/devkeys Makefile deploy && git commit -m "feat(booking): signed tickets and single-winner redemption" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`

### Task 33: Payment start

**Files:**
- Create: `booking:saga/StartPaymentStep.java`; modify `BookingController`, `PaymentClient`
- Test: `booking-test:PaymentStartIT`

**Interfaces:**
- `POST /v1/bookings/{id}/pay` (`Idempotency-Key`) `{method:"CARD"|"WALLET", cardToken?}` -> 202 `BookingView`; owner only.
- `CreateAnswer PaymentClient.createPayment(PaymentCommand c)` with `sealed CreateAnswer { Accepted(UUID paymentId), NoPayment(String code), Retry(String code) }`; `NoPayment` only for `409 BOOKING_CLOSED|PAY_BY_EXPIRED`.
- `Optional<PaymentState> PaymentClient.byBooking(UUID bookingId)` with the fields of Task 23.

B5 (one transaction, booking locked): if `payment_requested_at` is already set -> return the view unchanged (a booking has one payment; no second card). Else require `AWAITING_PAYMENT` (else 409), `now < pay_by`, and `show_snapshot` (read `FOR SHARE`) not invalidating (else 409 `SHOW_CHANGED`); store method, `card_token`, `payment_requested_at`; saga `START_PAYMENT`; `PaymentRequested`.

`StartPaymentStep`: `Accepted` -> set `payment_id`, null `card_token`, done; `NoPayment` -> B7 with release `PAYMENT_FAILED` (if still `AWAITING_PAYMENT`/`PAYMENT_UNKNOWN`); `Retry` -> back-off and alert, no state change (deadline sweeps bound it). Every exit from the checkout states nulls `card_token`.

- [ ] **Step 1: Failing tests.** `crashBeforeCall`; `definitiveRejection` (both codes -> `FAILED_PAYMENT`, release); `otherErrorsRetry` (400, 401, 404, 422, 429, 500, timeout: unchanged, retried); second `pay` with another token returns the same view, one Payment call; `pay` after `pay_by` 409; token null after accept.
- [ ] **Step 2:** `... -Dit.test=PaymentStartIT NF` -> FAIL. **Step 3:** Implement. **Step 4:** PASS.
- [ ] **Step 5: Commit** `git add services/booking && git commit -m "feat(booking): start payment" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`

### Task 34: Payment and seat consumers, confirm, ticket issue

**Files:**
- Create: `booking:{app/BookingTransitions,app/PaymentEventConsumer,app/SeatEventConsumer,saga/ConfirmStep}.java`
- Test: `booking-test:{ConfirmCrashIT,ConfirmTransientIT,ConfirmLostIT,LateSettlementIT,EventOrderingIT,ConsumerDlqIT}`

**Interfaces:**
- `void BookingTransitions.apply(UUID bookingId, Trigger t, TriggerData data)` (`@Transactional`): lock the booking, build `Facts`, `decide`, run the effect for the transition id, or: `STALE` -> count; `IMPOSSIBLE` -> `ImpossibleEventException`; `MIRROR` -> update `refund_status`/`topup_refund_status` (never back from `SETTLED`); `FLAG` -> set `seat_flagged_at`, emit `PaymentUnknown`. Consumers, sweeps and step handlers all call this one method.
- `record TriggerData(Long amountPaise, String currency, boolean refundForced, String refundKind, Long refundedPaise, UUID paymentId)`.
- Groups `booking-service-payment`, `booking-service-seat`.

Event mapping: `PaymentSettled` -> `SETTLED_MATCH` if amount and currency equal the booking and not `refundForced`, else `SETTLED_BAD`; `PaymentMismatched` -> `SETTLED_BAD`. **Every** processed `PaymentSettled` or `PaymentMismatched` sets `payment_settled_at` if null, including in `-` cells (so a late `PaymentFailed` cannot take B21). `PaymentFailed` -> `PAYMENT_FAILED`; `PaymentOutcomeUnknown` -> `OUTCOME_UNKNOWN`; `RefundCreated` -> `REFUND_CREATED`, `RefundSettled` -> `REFUND_SETTLED`, `RefundUnknown|RefundFailedEscalated|RefundRetried|RefundRejected` -> `REFUND_OTHER` (`RefundFailedEscalated` and `RefundRejected` also alert); a `TOPUP` kind always mirrors. `SeatsExpired` -> `SEATS_EXPIRED`; `SeatsConfirmed` -> `CONFIRM_OK`; `SeatsReleased` -> `RELEASED`. Events for unknown bookings are impossible.

Effects (each row is one transaction):

| Transition | Columns, steps, events |
|---|---|
| B6 | `payment_id`; saga `CONFIRM_SEATS`; if `now >= reserved_until - 45 s` also FLAG |
| B7 | release `PAYMENT_FAILED`; `BookingFailed`; if flagged `PaymentResolved(FAILED)` |
| B8 | `seat_flagged_at`; `PaymentUnknown` (once) |
| B9 | release `UNPAID_EXPIRY`; `BookingExpired` |
| B12 | `BookingCompensating(SEATS_EXPIRED, SYSTEM)`; if flagged `PaymentResolved(ABANDONED)` |
| B14 | tickets issued; `BookingConfirmed`, `TicketsIssued`; no `PaymentResolved` |
| B15 | `BookingCompensating(RESERVATION_LOST, SYSTEM)`; if flagged `PaymentResolved(ABANDONED)` |
| B16 | release `PAYMENT_MISMATCH` from AP and PU; `BookingCompensating`; flagged -> `PaymentResolved(ABANDONED)`; alert |
| B19 | `BookingCancelled` |
| B20, B21, B22 | mirror; B21 `BookingFailed`; B22 `BookingRefunded` |
| B24 | release `CANCELLED`; `BookingCompensating(SHOW_CHANGED)`; flagged -> `PaymentResolved(ABANDONED)`; no tickets |

B14 versus B24 re-checks the show in the same transaction:

```java
case CONFIRM_OK -> {
    ShowSnapshot show = shows.lockForShare(b.showId());      // blocks a concurrent catalog update
    boolean invalid = show.invalidates(b.showVersion());     // cancelled || version < invalidatedBelowVersion
    Code code = BookingMachine.decide(b.status(), t, facts.withShowInvalidated(invalid));
    // B14: store.move(...); ticketIssuer.issue(b); outbox events.   B24: see the table
}
```

`ConfirmStep` calls `seat.confirm` with every stored version: `CONFIRMED` -> `apply(CONFIRM_OK)`; `LOST` -> `apply(RESERVATION_LOST)`; `RETRY` -> back-off, never compensate; `BUG` -> stuck and alert.

- [ ] **Step 1: Failing tests.** `ConfirmCrashIT.beforeCall`, `.afterSeatCommit` (replay `alreadyConfirmed`, one set of tickets even with `SeatsConfirmed` too). `ConfirmTransientIT` (Seat down: stays `CONFIRMING_SEATS`, no compensation). `ConfirmLostIT` -> `COMPENSATING`. `LateSettlementIT` (`EXPIRED` + settled -> `COMPENSATING`). `EventOrderingIT.expiryVsSettle` (both orders end compensating, never `CONFIRMED`), `.refundFirst` (`FAILED_PAYMENT` + `RefundSettled` -> `REFUNDED`), `.refundBeforeMismatch` (`PAYMENT_UNKNOWN` + `RefundCreated` is ignored, not dead-lettered), `.settledWhileCompensating` (a later `PaymentFailed` does not take B21). `ConsumerDlqIT`: poison goes to `booking-service-payment.dlq` with the original `eventId`; a stopped database does not dead-letter. A duplicate `PaymentSettled` produces one confirm.
- [ ] **Step 2:** `... -Dit.test='Confirm*IT,LateSettlementIT,EventOrderingIT,ConsumerDlqIT' NF` -> FAIL. **Step 3:** Implement. **Step 4:** PASS.
- [ ] **Step 5: Commit** `git add services/booking && git commit -m "feat(booking): settle, confirm seats and issue tickets" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`

### Task 35: Deadline and missing-event sweeps

**Files:**
- Create: `booking:saga/{DeadlineSweep,MissingEventSweep}.java`
- Test: `booking-test:{FlagLeadIT,UnknownDeadlineIT,UnpaidExpiryIT,MissingEventIT,KafkaOutageIT,DbOutageIT}`

**Interfaces:** `int DeadlineSweep.tick()`, `int MissingEventSweep.tick()` (5 s, batches of 100, one transaction per booking through `BookingTransitions.apply`).

```sql
-- FLAG_LEAD (B8 in AP with payment requested, FLAG in CS)
status IN ('AWAITING_PAYMENT','CONFIRMING_SEATS') AND seat_flagged_at IS NULL AND payment_requested_at IS NOT NULL
  AND now() >= reserved_until - interval '45 seconds'
-- UNKNOWN_DEADLINE (B13)
status = 'PAYMENT_UNKNOWN' AND now() >= reserved_until + interval '15 minutes' - interval '60 seconds'
-- UNPAID_EXPIRY (B9)
status = 'AWAITING_PAYMENT' AND payment_requested_at IS NULL AND now() > reserved_until + interval '30 seconds'
-- reserve deadline (B4)
status IN ('PENDING','RESERVING_SEATS') AND now() >= reserve_deadline
-- missing event
status IN ('AWAITING_PAYMENT','PAYMENT_UNKNOWN') AND payment_requested_at < now() - interval '60 seconds'
```

A `PENDING` booking past its deadline takes B2 then B4. B13 releases (`UNKNOWN_DEADLINE`), emits `BookingCompensating` and `PaymentResolved(ABANDONED)`. Missing event maps `byBooking`: `SETTLED` -> settled trigger; `CAPTURED` with `escalationReason=MISMATCH` -> `SETTLED_BAD`; `FAILED` -> `PAYMENT_FAILED`; `UNKNOWN` -> `OUTCOME_UNKNOWN`; 404 or other in-flight -> nothing. A `CONFIRMING_SEATS` booking older than 10 s is re-driven by the saga sweep (set `next_retry_at=now()`).

- [ ] **Step 1: Failing tests.** Move `reserved_until` by SQL to hit each boundary: flag at `reserved_until - 45 s`, not at `-46 s`; `UnknownDeadlineIT` then a late `PaymentSettled` stays compensating; B9 not taken when payment was requested; `MissingEventIT` (events withheld, the sweep reaches `CONFIRMING_SEATS`; mismatch reaches `COMPENSATING`); `KafkaOutageIT` (broker stopped: outbox grows, sweeps progress, delivery resumes); `DbOutageIT` (503, offsets not committed). `FlagLeadIT.lateFlagRefunds`; the real-Seat half of `sweeperDoesNotExpireInFlight` is in Task 41.
- [ ] **Step 2:** `... -Dit.test='FlagLeadIT,UnknownDeadlineIT,UnpaidExpiryIT,MissingEventIT,KafkaOutageIT,DbOutageIT' NF` -> FAIL. **Step 3:** Implement. **Step 4:** PASS.
- [ ] **Step 5: Commit** `git add services/booking && git commit -m "feat(booking): deadline and missing-event sweeps" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`

### Task 36: Slab calculator, quote and customer cancel (D1, D9)

**Files:**
- Create: `booking:cancel/{RefundCalculator,Quote,CancelService}.java`; modify `BookingController`
- Test: `booking-test:{cancel/RefundCalculatorTest,CancelIT,CancelCrashIT,CancelRaceIT,CancelVsScanIT,CancelReleaseIT}`

**Interfaces:**
- `static Quote RefundCalculator.quote(PolicySnapshot p, long amountPaise, Instant showStartsAt, Instant at)`; `record Quote(int percent, long refundPaise, long feePaise, boolean cancellable, String reason)`.
- `GET /v1/bookings/{id}/cancellation-quote`; `POST /v1/bookings/{id}/cancel` (`Idempotency-Key`) `{expectedRefundPaise}` -> 202; 409 `QUOTE_CHANGED`, `NOT_CANCELLABLE`, `TICKET_REDEEMED`.
- `cancellation` jsonb: `{trigger, idempotencyKey, slabPercent, refundPaise, feePaise, policyId, reasonCode, actorId, decidedAt}`.

```java
public static Quote quote(PolicySnapshot p, long amount, Instant start, Instant at) {
    Duration t = Duration.between(at, start);
    for (Slab s : p.slabs()) {                                   // ordered by minSeconds descending
        int cmp = t.compareTo(Duration.ofSeconds(s.minSeconds()));
        if (cmp > 0 || (cmp == 0 && s.inclusive())) {
            long refund = Math.multiplyExact(amount, s.percent()) / 100;
            return new Quote(s.percent(), refund, amount - refund, refund > 0, null);
        }
    }
    return new Quote(0, 0, amount, false, "TOO_LATE");
}
```

B17, one transaction: lock the booking; if `CANCELLATION_PENDING|CANCELLED` and the key matches -> replay; require `CONFIRMED`; `tickets.lockForBooking`; any `REDEEMED` -> 409; recompute the quote with DB time, a difference -> 409; `voidUnused`; store `cancellation`; move to `CANCELLATION_PENDING`; saga `CANCEL/RELEASE_SEATS` reason `CANCELLED`; `refund_status='REQUESTED'`; `CancellationDecided` and `RefundRequested`. After commit `SagaRunner.runNow`. B19 on the release answer or `SeatsReleased` -> `CANCELLED`, `BookingCancelled`. The refund never gates it.

- [ ] **Step 1: Failing tests.** `RefundCalculatorTest` (amount 45000): 48h+1ms -> 90 (40500); 48h and 48h-1ms -> 75; 12h+1ms and 12h -> 75; 12h-1ms -> 50; 4h+1ms and 4h -> 50; 4h-1ms, 0, -1h -> 0, not cancellable; amount 1 at 75% -> refund 0, fee 1, not cancellable; amount `Long.MAX_VALUE/100` does not overflow; amount 10001 at 50% -> 5000/5001. `CancelIT` happy path and stale quote. `CancelCrashIT.beforeRelease`, `.afterRelease`. `CancelRaceIT`: 20 concurrent cancels -> one decision, one `RefundRequested`. `CancelVsScanIT`: 100 iterations, exactly one of (redeemed, cancel 409) or (cancelled, `TICKET_VOID`). `CancelReleaseIT.alertsWhilePending`.
- [ ] **Step 2:** `mvn -B -pl services/booking -am verify -Dtest=RefundCalculatorTest -Dit.test='Cancel*IT' NF` -> FAIL. **Step 3:** Implement. **Step 4:** PASS.
- [ ] **Step 5: Commit** `git add services/booking && git commit -m "feat(booking): customer cancellation with slab refunds" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`

### Task 37: Admin single-booking cancel (D2)

**Files:** Create `booking:api/AdminBookingController.java`; modify `CancelService`. Test: `booking-test:{AdminCancelIT,NoCustomerPiiInLogsTest}`.

**Interfaces:** `POST /admin/v1/bookings/{id}/cancel {reasonCode}` (`^[A-Z][A-Z_]{2,31}$`, required), `Idempotency-Key`, through `AdminGuard` -> 202. B18 admin: `CONFIRMED` only; lock tickets; any `REDEEMED` -> 409 `TICKET_REDEEMED`; void; `cancellation{trigger:"ADMIN_CANCEL", slabPercent:100, ...}`; release `CANCELLED`; `BookingCompensating{trigger:"ADMIN_CANCEL", reasonCode, amountPaise}` with `actor{adminId, admin}`, written in the same transaction. Replay by key in `COMPENSATING|REFUND_PENDING|REFUNDED`.

- [ ] **Step 1: Failing tests.** Success emits one event carrying the admin actor and reason; missing reason 400; scanned ticket 409 + `AdminActionFailed`; non-admin 403 + `AdminActionDenied`; outbox insert forced to fail -> booking still `CONFIRMED`; same key replays; refund events then reach `REFUNDED`. PII test: no name or email in logs or outbox across create, pay, cancel.
- [ ] **Step 2:** `... -Dtest=NoCustomerPiiInLogsTest -Dit.test=AdminCancelIT NF` -> FAIL. **Step 3:** Implement. **Step 4:** PASS.
- [ ] **Step 5: Commit** `git add services/booking && git commit -m "feat(booking): audited admin cancellation" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`

### Task 38: Show cancel and reschedule, top-up, refund obligation sweep (D6, D17)

**Files:**
- Create: `booking:{app/CatalogEventConsumer,saga/ShowInvalidationSweep,saga/RefundObligationSweep}.java`
- Test: `booking-test:{ShowCancelSagaIT,TopUpRequestIT,RefundObligationSweepIT,CompensationEventOrderingIT}`

**Interfaces:** group `booking-service-catalog` (`ShowUpserted`, `ShowCancelled`).

```sql
INSERT INTO show_snapshot (show_id, show_version, status, starts_at_utc, invalidated_below_version)
VALUES (:id, :v, :status, :starts, :inv)
ON CONFLICT (show_id) DO UPDATE SET
  status = CASE WHEN show_snapshot.status = 'CANCELLED' THEN 'CANCELLED'
                WHEN :v >= show_snapshot.show_version THEN excluded.status ELSE show_snapshot.status END,
  starts_at_utc = CASE WHEN :v >= show_snapshot.show_version THEN excluded.starts_at_utc ELSE show_snapshot.starts_at_utc END,
  invalidated_below_version = GREATEST(show_snapshot.invalidated_below_version, :inv),
  show_version = GREATEST(show_snapshot.show_version, :v)
```
`:inv` = the event version for `ShowCancelled`, or for a `ShowUpserted` whose `startsAtUtc` differs from the stored one, else 0. An absent `startsAtUtc` keeps the stored start. A `ShowCancelled` for a show with no snapshot row inserts one (start = `now()`, unused for a cancelled show).

Sweep predicate (standing, 200 per tick, each booking its own transaction through `apply(SHOW_INVALIDATED)`):

```sql
SELECT b.booking_id FROM booking b JOIN show_snapshot s USING (show_id)
 WHERE (s.status = 'CANCELLED' OR b.show_version < s.invalidated_below_version)
   AND (b.status IN ('AWAITING_PAYMENT','PAYMENT_UNKNOWN','CONFIRMED')
     OR (b.status IN ('CANCELLATION_PENDING','CANCELLED') AND b.cancellation->>'trigger' = 'CUSTOMER'
         AND (b.cancellation->>'feePaise')::bigint > 0 AND b.topup_refund_status IS NULL))
 LIMIT 200
```

Effects: B10 `BookingExpired`, release; B11 `BookingCompensating`, release, `PaymentResolved(ABANDONED)` if flagged; B18 (venue) void unused tickets only (redeemed stay, still 100%), release `CANCELLED`, `BookingCompensating`; B23 `topup_refund_status='REQUESTED'`, `RefundTopUpRequested`. Trigger is `SHOW_CANCELLED`, or `SHOW_RESCHEDULED` when the show status is not cancelled.

`RefundObligationSweep` (booking `COMPENSATING|REFUND_PENDING`, or `CANCELLATION_PENDING|CANCELLED` with `refund_status` or `topup_refund_status` not `SETTLED`; untouched 60 s; back-off to 5 min): `byBooking`; apply what it shows (`REFUND_CREATED`/`REFUND_SETTLED`/mirrors, `PAYMENT_FAILED`); if Payment has neither the refund row nor `topupParked` for an expected kind, or answers 404 for `COMPENSATING`, write the request again (`BookingCompensating`, `RefundRequested` or `RefundTopUpRequested`) with a new `eventId` and `reissue:true`, rebuilt from the stored `cancellation` and booking. This sweep also applies a refund that overtook `PaymentMismatched`.

- [ ] **Step 1: Failing tests.** `ShowCancelSagaIT.everyState` (14 bookings, expected outcome per the `SHOW_INVALIDATED` grid row; `PENDING`/`RESERVING_SEATS`/`CONFIRMING_SEATS` caught on a later tick), `.lagWindow`, `.lateBooking`, `.rescheduleAtConfirm` (B24, no ticket), `.scannedRefunded`, `.batched` (450 bookings, 3 ticks, duplicate events no effect). `TopUpRequestIT`: fee 11250 -> one request; fee 0 none; admin-cancelled none; a stuck primary refund still requests. `RefundObligationSweepIT`: drop the request event -> re-issued with `reissue`; Payment has the row -> not re-issued. `CompensationEventOrderingIT`: all 6 permutations of compensating, settled, failed end with one 100% refund or `NO_PAYMENT`, never `CONFIRMED`.
- [ ] **Step 2:** `... -Dit.test='ShowCancelSagaIT,TopUpRequestIT,RefundObligationSweepIT,CompensationEventOrderingIT' NF` -> FAIL. **Step 3:** Implement. **Step 4:** PASS and whole module.
- [ ] **Step 5: Commit** `git add services/booking && git commit -m "feat(booking): show cancellation, top-up and refund obligation sweeps" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`

---

# Notification

### Task 39: Notification context and mail delivery

**Files:**
- Create: `booking:api/NotificationContextController.java`; `services/notification/src/main/resources/db/migration/V2__notification.sql`; `notification:{BookingEventConsumer,SendWorker,BookingClient,MailComposer,QrImage}.java`
- Modify: notification POM (`spring-boot-starter-mail` for SMTP; `com.google.zxing:core` and `javase` for the QR image, no JDK equivalent), `deploy/compose/docker-compose.yml` (`mailhog/mailhog:v1.0.1` pinned by digest, 64m, UI `127.0.0.1:8025`), `tools/checks/notification.sh`
- Test: `booking-test:NotificationContextIT`, `notification-test:{NotificationIT,MailComposerTest}`

**Interfaces:**
- `GET /internal/v1/bookings/{id}/notification-context` (`azp=seatflow-notification`) -> `{bookingId, status, contactName, contactEmail, showId, showStartsAt, venueTz, seats[{seatId,tier}], amountPaise, refundPaise, feePaise, tickets[{ticketId,seatId,token}]}`; tickets only when `CONFIRMED`.

```sql
CREATE TABLE notification (booking_id uuid NOT NULL, kind text NOT NULL, status text NOT NULL DEFAULT 'PENDING',
  retry_count int NOT NULL DEFAULT 0, next_retry_at timestamptz DEFAULT now(), lease_owner text,
  lease_expires_at timestamptz, sent_at timestamptz, id uuid NOT NULL UNIQUE DEFAULT gen_random_uuid(),
  PRIMARY KEY (booking_id, kind));
```
- Kinds: `CONFIRMED, FAILED, EXPIRED, COMPENSATING, CANCELLED, REFUNDED, REFUND_SETTLED, TOPUP_REFUND_SETTLED`. Group `notification-service`: the inbox transaction does only `INSERT ... ON CONFLICT DO NOTHING`; the worker (5 s, `LeaseClaims` on `id`) fetches the context, sends, marks `SENT`. Mail failures only back off and alert. A `CONFIRMED` mail is skipped (marked `SENT`) if the context is no longer `CONFIRMED`.

- [ ] **Step 1: Failing tests.** Context: other `azp` 403; no tickets after cancel. `NotificationIT.duplicateSendsOneMail` (same event twice, and two events of one kind: one mail in a Testcontainers MailHog), `.smtpDown` (consumer offset advances, row retried, sent after recovery). `MailComposerTest`: a confirmed mail has one PNG per ticket whose decoded text equals the token; nothing logs an address.
- [ ] **Step 2:** `mvn -B -pl services/notification,services/booking -am verify -Dtest=MailComposerTest -Dit.test='NotificationIT,NotificationContextIT' NF` -> FAIL. **Step 3:** Implement. **Step 4:** PASS; `make up && bash tools/checks/notification.sh` (let a real unpaid booking fail or expire, assert one message in MailHog's `/api/v2/messages`).
- [ ] **Step 5: Commit** `git add services deploy tools && git commit -m "feat(notification): ticket and notice mail" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`

---

# Verification

### Task 40: Reconciliation K1 to K10

**Files:**
- Create: `tools/reconcile/{money.go,money_test.go,provider.go,money_integration_test.go}`, `deploy/compose/docker-compose.reconcile.yml` (publishes ledger-service on `127.0.0.1:8097`)
- Modify: `tools/reconcile/{main.go,env.go}`, `deploy/compose/postgres/init/01-roles-and-schemas.sh` (role `reconcile_ro` with `SELECT` default privileges on `seat`, `booking`, `payment`), `.env.example`, `Makefile` (`reconcile MONEY=1`)

**Interfaces:**
- `reconcile -money` reads `RECONCILE_DB_URL`, `PROVIDER_API_URL`, `PROVIDER_API_KEY`; pages `/v1/reports/transactions`, calls `/v1/reports/integrity?fresh=true`. Exit 0 clean, 1 discrepancy, 2 could not run.
- `func checkMoney(s Snapshot) []Finding` with `type Finding struct{ Check, Key, Detail string }`; `Snapshot` holds `Bookings, Seats, Payments, Refunds, Tickets, Sagas, Quarantine, TopupRequests, Ledger []LedgerTxn, Integrity`.

Rules (RFC section 13), each a pure function over the snapshot: K1 `CONFIRMED` -> all its seat rows `CONFIRMED`, payment `SETTLED`, a `CHARGE` with the same reference and amount. K2 a confirmed seat -> booking `CONFIRMED`, or `CONFIRMING_SEATS` before `reserved_until + 15 min`, or `CANCELLATION_PENDING|COMPENSATING` with an active release saga. K3 every `CHARGE` -> booking `CONFIRMED`, `CONFIRMING_SEATS`, `CANCELLATION_PENDING`, `CANCELLED`, or a refund row exists. K4 refunds per payment <= the posted amount in both, settled totals equal. K5 one `CHARGE` per booking, one refund per kind. K6 `COMPENSATING|REFUNDED` with money taken: refund rows total 100%; a cancel with a refund due has `PRIMARY` (and `TOPUP` after B23). K7 `UNUSED` tickets only for `CONFIRMED`; `REDEEMED` has `redeemed_at`. K8 no saga past its deadline by 5 min, no `PENDING_PAYMENT` row beyond `reserved_until + 15 min`, `overdueObjectCount=0`. K9 integrity counts zero. K10 no unhandled quarantine, `deadWebhookCount=0`, no `topup_request` older than 1 h; every `FAILED_ESCALATED` refund and `MISMATCH` payment is listed as a finding.

- [ ] **Step 1: Failing tests:** for each K, one clean snapshot (0 findings) and one with exactly the described inconsistency (exactly one finding of that check). The integration test seeds a bad row in real Postgres.
- [ ] **Step 2:** `cd tools/reconcile && go test ./...` -> FAIL. **Step 3:** Implement. **Step 4:** PASS; `make reset && make up-ledger && make reconcile MONEY=1` -> `RECONCILE OK: 0 discrepancies`. Money reconciliation is run after traffic has drained.
- [ ] **Step 5: Commit** `git add tools/reconcile deploy Makefile && git commit -m "feat(reconcile): money and booking invariants K1-K10" -m "Run make reset." -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`

### Task 41: End-to-end module and contract replay

**Files:**
- Create: `tests/e2e-checkout/pom.xml` and `tests/e2e-checkout/src/test/java/dev/seatflow/e2e/{Stack,CheckoutE2EIT,CancelE2EIT,ShowCancelE2EIT,PaymentScenarioIT,FailureE2EIT,ContractParityIT}.java`
- Modify: root `pom.xml` (module under profile `e2e`), `Makefile` (`test-e2e`), `deploy/compose/docker-compose.reconcile.yml` (`SEAT_DEV_SEED=1`, `SIM_SCENARIO_HEADER_ENABLED=true`), pricing fixture entries for the e2e show ids

**Interfaces:**
- `Stack`: `String customerToken(String user)`, `String serviceToken()`, `String seedShow(String showId, int seats)` (via `docker compose exec seat /seat-cli seed-show`), `Hold hold(String token, String showId, List<String> seats)`, `String tokenize(String testCard)`, `BookingView await(String id, String status, Duration max)`, `void publishShowCancelled(String showId, long version)`.
- `make test-e2e` = `up-ledger` with the override, `mvn -B -Pe2e -pl tests/e2e-checkout -am verify`, then `make reconcile` and `make reconcile MONEY=1`.

Cases: card success (`CONFIRMED`, tickets, mail, redeem once); wallet success; `PaymentScenarioIT.decline`, `.insufficientWallet`; `.timeoutApplied` ends `CONFIRMED`; `.timeoutNotApplied` ends `FAILED_PAYMENT`; cancel at 72 h gives 90% back to the card and frees the seat for another user; wallet refund; show cancel after customer cancel ends with 100% in two refunds; `FreshReserveAfterDbBlipIT`; `FlagLeadIT.sweeperDoesNotExpireInFlight` against real Seat; `ConfirmLostIT`; `RedisDownCheckoutIT`; `CheckoutCrashIT.seatCommittedNoReply`, `ConfirmCrashIT.afterSeatCommit`, `CancelCrashIT.afterRelease` with `docker compose kill booking`; `ContractParityIT` replays every `tests/contracts/{seat,provider}` fixture against the real service and compares status, `code` and field names.

- [ ] **Step 1:** Write `Stack` and `CheckoutE2EIT.card`; `make test-e2e` fails at the first missing wiring. **Step 2:** Add the rest; fix failures in the owning service with a unit test or IT there first. **Step 3:** `make test-e2e` PASS twice in a row, zero discrepancies.
- [ ] **Step 4: Commit** `git add tests pom.xml Makefile deploy && git commit -m "test(e2e): checkout, cancel, show cancel and contract parity" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`

### Task 42: Network chaos cases and failure matrix

**Files:**
- Create: `tests/chaos/{run.sh,lib.sh,docker-compose.chaos.yml,01-payment-timeout.sh,02-crash-mid-saga.sh,03-webhook-loss.sh}`
- Modify: `Makefile` (`test-chaos`), `docs/rfcs/0003-failure-and-recovery.md`

**Interfaces:** the override adds `toxiproxy` (pinned) between `payment` and `ledger-service` (proxy `provider-api`, `PROVIDER_BASE_URL=http://toxiproxy:8666`) and between `ledger-service` and `payment` (proxy `webhook`, `LEDGER_WEBHOOK_URL=http://toxiproxy:8667/v1/provider/webhooks`); toxiproxy joins `provider-edge` only. Each script drives 20 checkouts and ends with both reconcile runs clean: 01 latency 12 s on `provider-api` for 60 s; 02 `kill -9` booking, then payment, at random points, restart; 03 `webhook` proxy disabled, all bookings still reach `CONFIRMED` through status queries, then re-enabled with duplicates harmless.

- [ ] **Step 1:** Write the scripts with assertions. **Step 2:** `make test-chaos`; fix real defects test-first in the owning service. **Step 3:** Add one RFC 0003 row per RFC 0002 section 12 row (X1-X19, F1-F46, W1-W7, M1-M8, S1-S6), each linking the test that now exists; a row with no test is written as a gap, not hidden. Check every name with Grep over `services`, `tests`, `tools`.
- [ ] **Step 4: Commit** `git add tests/chaos Makefile docs/rfcs/0003-failure-and-recovery.md && git commit -m "test(chaos): payment timeout, crash and webhook loss; failure matrix" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`

### Task 43: Checkout load run, documents, final verification

**Files:** Create `loadtest/checkout.js`, `loadtest/results/<date>-checkout.md`; modify `loadtest/tokens/main.go` (add `email` and `name` claims), `CLAUDE.md` sections 2, 4, 6, 7, 12, `README.md`, `.github/workflows/ci.yml` (`test-e2e` on `main`).

**Interfaces:** `make loadtest SCRIPT=checkout.js VUS=500`: hold, create, pay by wallet or card, poll to terminal on one 500-seat show. Record throughput and p95/p99 of hold, create and confirmation; after drain run `make reconcile` and `make reconcile MONEY=1`; pass = zero discrepancies (so every `CONFIRMED` booking has a ledger entry), hold p99 < 150 ms (report honestly if the full stack misses it).

- [ ] **Step 1:** Write the script; run at 50 VUs, then 500; record `docker stats`.
- [ ] **Step 2:** Update the documents to what was built (ports 8092-8096, `make up-ledger`, `smoke-ledger`, `test-e2e`, `test-chaos`, variables, services, layout).
- [ ] **Step 3: Verify and report counts:** `make reset && make up-ledger && make smoke smoke-ledger && make lint test test-int && mvn -B verify && mvn -B -f services/ledger/pom.xml verify && make -C services/ledger failure-test && make test-e2e && make test-chaos`.
- [ ] **Step 4: Commit** `git add loadtest CLAUDE.md README.md .github && git commit -m "docs: sub-project 3 as built, checkout load results" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"`

---

## Open items: not settled by the inputs

The tasks implement the planner's choice in each case. Change it with the owner before the named task.

1. **Part A names** (`EventDraft`, `ImpossibleEventException`, whether `InboxGuard.once` joins a running transaction) are not fixed by the Part A text and were not built yet. A5 has no lease or back-off helper, so Task 21 adds them.
2. **Ledger load-test pass criterion** is not defined by the RFC; Task 18 proposes 0 errors, p95 < 2 s, 1000 payments within 60 s.
3. **Reschedule signal:** `ShowUpserted` has no start time, so Task 1 adds an optional `startsAtUtc` to its schema (Catalog, sub-project 5, must send it).
4. **Report API access from the host:** the RFC gives ledger-service no host port; Tasks 17, 40 and 41 publish `127.0.0.1:8097` through an override only. `?fresh=true` on the integrity report is an addition.
5. **Tracking a left-over authorization:** the RFC says it is voided "tracked like any void" while the payment is `FAILED`; this plan adds `auth_void_status` and escalates with `payment.attention` (Tasks 7, 10, 11).
6. **A well-formed but unusable card token** is recorded as a `failed` payment with `INVALID_TOKEN` rather than answered `422` (both are in the closed list); only a malformed token gets `422`.
7. **Other additions beyond the RFC:** reversing a refund transaction is blocked; `by-booking` also exposes `refundForced` and `topupParked`; reconciliation K2 tolerates a pending release; `booking_flag.trigger` records who cancelled; `saga_state.release_reason`; `wallet_topup.request_hash`.
8. **Currency-mismatch refunds** cannot be executed by an INR-only provider; such a row is left escalated for manual action (Task 26).
9. **`cancelledBy=SYSTEM` and the provider admin login** remain marked provisional in the RFC.
10. **Policy cache** is in memory, so a Booking restart while Payment is down refuses new bookings even if the last copy was under 24 h old.
11. **Webhook redeliver** of a `DEAD` event makes one immediate attempt and does not restart the 24 h schedule.
12. **MailHog** is unmaintained; the design names it, so it is used pinned by digest. A scan finding on it needs an owner decision.
