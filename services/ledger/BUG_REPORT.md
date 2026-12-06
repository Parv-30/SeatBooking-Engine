# Bug Report — Transaction-Controller (Ledger Platform V5)

Date: 2026-12-03
Method: Six parallel read-only review agents (Sonnet), one per area. Every file in all 6 services, the migrations, docker-compose, scripts, chaos scenarios, Keycloak, Prometheus and Grafana was read. The lead reviewer then re-read the source of the items marked ✅ to confirm them. Unmarked items come from agent review and are well-evidenced but not individually re-checked. Items marked *(suspected)* depend on runtime behaviour.

**Build status:** `mvn test-compile` passes. **No integration test can run on this machine**: see B0.

Paths are relative to the repo root. `L/` = `ledger-service/src/main/java/com/ledger/ledgerservice/`, `H/` = `holds-service/.../holdsservice/`, `G/` = `gateway-simulator/.../gatewaysimulator/`, `P/` = `transaction-processor/.../txprocessor/`, `FX/` = `fx-service/.../fxservice/`.

---

## Fix-first summary (money can be created, lost or paid twice)

| # | Bug | Where |
|---|-----|-------|
| C1 ✅ | Any user can debit a seeded clearing account (overdraft-exempt) and mint money | `L/service/TransactionPoster.java:148`, gateway `SecurityConfig` |
| C2 ✅ | No currency check on `POST /transactions`: 1:1 USD→GBP with no FX | `L/service/TransactionPoster.java:125-171` |
| C3 ✅ | FX saga compensates even when leg 1 failed, so a failed transfer *credits* the source | `L/fx/CrossCurrencyTransferService.java:68-78` |
| C4 ✅ | FX expiry check runs before the idempotent leg-2 replay, so recovery pays out twice | `L/fx/CrossCurrencyTransferPoster.java:98-102` |
| C5 ✅ | Hold capture is checked against its own held amount, so most captures fail with 422 | `L/service/TransactionPoster.java:149-154` + `H/service/HoldService.java:77-86` |
| C6 ✅ | Withdrawal timeout sweep: `@Transactional` bypassed by self-call, so failed reversals strand withdrawals | `G/service/WithdrawalTimeoutSweep.java:53,66` |
| C7 ✅ | Withdrawal `confirm()` has no state guard, so a refund can be followed by a payout | `G/service/WithdrawalResolutionService.java:48-63` |
| C8 ✅ | CDC offset advances before the RabbitMQ confirm, and CAPTURED rows are never retried, so events are lost | `P/cdc/OutboxChangeConsumer.java:44-50` |
| C9 ✅ | Simulator deposit endpoints are open to any authenticated user (unlimited deposits) | `api-gateway/.../SecurityConfig.java:32` |

---

## B0. Test environment (blocks every integration test)

**B0 ✅ Testcontainers 1.20.1 cannot talk to Docker Desktop 4.89 / Engine 29.7** — `pom.xml:42`
- All 46 Testcontainers-based tests error with `Could not find a valid Docker environment` (HTTP 400 from `/info`). Only the unit tests run.
- I also tried Testcontainers 1.21.4 (on a scratch copy), `DOCKER_API_VERSION`, the `dockerDesktopLinuxEngine` pipe and `tcp://localhost:2375`. All failed the same way, because the bundled docker-java sends an API version this engine rejects.
- Fix: upgrade to Testcontainers **2.0.x** (docker-java with API negotiation), or pin `api.version` via `~/.docker-java.properties`. Re-run the suite after that; the review below was done without test feedback.

---

## Critical

### C1 ✅ Minting money via clearing accounts (ledger + gateway)
- **Where:** `L/service/TransactionPoster.java:148-155`, `api-gateway/.../SecurityConfig.java:32`
- **Bug:** the funds/holds check is skipped purely by ref prefix (`external-clearing-*`, `fx-clearing-*`). `POST /transactions` only requires `authenticated()`, and it never checks that the caller owns the debit account. This also lets alice debit bob.
- **Exploit:** `{"debitAccountRef":"external-clearing-USD","creditAccountRef":"alice-usd","amountMinor":100000000,"currency":"USD"}`
  - It is zero-sum, so reconciliation never flags it.
  - The same exploit works through `POST /transfers/cross-currency` with `sourceAccountRef: "fx-clearing-USD"`.
- **Fix:** only internal callers (a service role or scope) may touch clearing refs. Add an account-ownership check against the JWT subject. Reject clearing refs in the cross-currency endpoint.

### C2 ✅ No currency validation on transactions
- **Where:** `L/service/TransactionPoster.java:125-171`, `V2__constraint_trigger_zero_sum.sql`, `L/reconciliation/ReconciliationChecks.java:78-84`
- **Bug:** `request.currency()` is never compared with either account's currency. The zero-sum trigger and reconciliation sum `amount_minor` without regard to currency.
- **Exploit:** debit `alice-usd`, credit `alice-gbp`, 10000 USD turns $100 into £100. `"XYZ"` is also accepted.
- **Fix:** return 422 if the request currency differs from either account's currency. Group the trigger and reconciliation by `(transaction_id, currency)`.

### C3 ✅ FX saga compensates a leg that never posted
- **Where:** `L/fx/CrossCurrencyTransferService.java:68-78`, `L/fx/CrossCurrencyTransferPoster.java:116-140`
- **Bug:** one `try` wraps leg 1 and leg 2, and the `catch` always calls `compensate()`. `compensate()` never checks that leg 1 posted. It credits the source from the (exempt) clearing account.
- **Exploit:** a user with $10 transfers $10M. Leg 1 throws InsufficientFunds, compensation credits $10M, and the response says "COMPENSATED".
  - Also triggered by Holds being down, a frozen source, or (suspected) an optimistic-lock collision on the shared clearing row.
- **Fix:** split the try. A leg-1 failure marks the row `FAILED` with no money movement; only a leg-2 failure compensates. Guard `compensate()` with `status == LEG1_POSTED`.

### C4 ✅ Quote-expiry check before the leg-2 idempotent replay
- **Where:** `L/fx/CrossCurrencyTransferPoster.java:98-102`, `L/fx/FxTransferRecoverySweep.java:81-94`
- **Bug:** a crash after leg 2 commits but before the status save leaves the row `LEG1_POSTED`. The quote (60s) has expired by the time the sweep runs (30s threshold plus restart), so `postLeg2` throws "expired" and the sweep compensates. The destination keeps the funds and the source is refunded.
- **Fix:** first look up the `fx-leg2-<id>` transaction. If it exists, mark the row completed. Enforce expiry only when no leg 2 exists.

### C5 ✅ Hold capture blocked by its own hold
- **Where:** `L/service/TransactionPoster.java:149-154`, `H/service/HoldService.java:77-86`
- **Bug:** the capture posts while the hold is still ACTIVE, so the ledger computes `available = balance − held`, which includes this hold.
- **Example:** balance 1000, hold 600, capture 600 gives available 400, so the ledger returns 422 and holds-service returns 500. A full-balance hold can never be captured.
- **Why it was missed:** the tests stub the ledger, and the smoke test captures only 500 out of 5000.
- **Fix:** let the ledger exclude the capturing hold (pass the hold id), or move the amount to a CAPTURING state before posting.

### C6 ✅ Withdrawal timeout sweep has no transaction
- **Where:** `G/service/WithdrawalTimeoutSweep.java:53, 66-75`
- **Bug:** `markTimedOutAndReverse` is package-private and called on `this`, so `@Transactional` is ignored. `save()` commits `TIMED_OUT` before the reversal call.
- **Impact:** if the ledger fails (down, or any non-USD currency per H9), the row is stuck in TIMED_OUT forever. The sweep only selects SUBMITTED rows, so the customer is never refunded. The code comment claiming a rollback is false.
- **Fix:** move the method to another bean (or a public method called through the proxy), lock the row, and also sweep `TIMED_OUT`/`FAILED` rows with `reversal_transaction_id IS NULL`.

### C7 ✅ Withdrawal confirm has no state machine guard
- **Where:** `G/service/WithdrawalResolutionService.java:48-63`
- **Bug:** any existing row is mutated whatever its status.
- **Impact:**
  - REVERSED followed by a late `CONFIRMED`: the customer is both refunded and paid out.
  - CONFIRMED followed by `FAILED`: a refund is posted after a successful payout.
  - Any outcome other than the exact string `"CONFIRMED"` (null, `"confirmed"`) is treated as FAILED and refunds.
- **Fix:** pessimistic lock or `@Version`. Allow only SUBMITTED → CONFIRMED/FAILED; return 409 otherwise. Parse the outcome into an enum and return 400 on unknown values.

### C8 ✅ CDC offset committed before the publish is confirmed
- **Where:** `P/cdc/OutboxChangeConsumer.java:44-50`, `P/messaging/PublishRetryService.java:58`
- **Bug:** `publish()` is fire-and-forget, and `markProcessed(record)` runs immediately after it. The retry sweep only handles `PUBLISH_FAILED`.
- **Impact:** a crash, failed confirm write, or shutdown before the confirm leaves the row `CAPTURED` forever. The WAL position is gone, so the event never reaches holds or the gateway. This contradicts the architecture spec step 14.
- **Fix:** wait on `correlationData.getFuture()` before `markProcessed`, or sweep stale `CAPTURED` rows too.

### C9 ✅ Control-plane simulator endpoints open to any user
- **Where:** `api-gateway/.../SecurityConfig.java:27-32`, `application.yml:116-131`
- **Bug:** `/simulator/**`, `/webhooks/**` and `/external-*` fall under `authenticated()`.
- **Impact:** alice can `POST /simulator/deposits` an unlimited amount, or force-fail anyone's withdrawal through `/simulator/withdrawals/{id}/confirm`.
- **Fix:** gate them behind `ROLE_admin` or a service role.

---

## High

### Ledger-service
- **H1. Concurrent transfers on a shared account return 500**
  - **Where:** `L/service/TransactionPoster.java:125-131`, `TransactionService.java:66-74`
  - **Bug:** accounts are preloaded unlocked, then lock-upgraded on `@Version` entities, which throws `ObjectOptimisticLockingFailureException`. That is only handled for idempotency races. Hot clearing accounts (every deposit and FX leg) are hit hardest.
  - **Fix:** don't preload; lock by ref with `ORDER BY id`, or retry.
- **H2. Reconciliation stuck-outbox check sees only the oldest 500 rows forever**
  - **Where:** `L/reconciliation/ReconciliationChecks.java:96-106`
  - **Bug:** `ORDER BY created_at LIMIT 500` with no cursor, and outbox rows are never deleted, so new stuck rows (e.g. from C8) are never detected.
  - **Fix:** use a watermark or a recent window.

### FX
- **H3. Invalid amount leaves the row stuck in `COMPENSATING` forever and returns 500**
  - **Where:** `L/fx/CrossCurrencyTransferService.java:77`
  - **Bug:** amount ≤ 0, or a `destAmountMinor` that truncates to 0, fails leg 1. Compensation then fails on the same CHECK, so the sweep retries every 15s forever.
  - **Fix:** `@Positive` validation, and reject `destAmountMinor <= 0`.
- **H4. Concurrent same-key FX requests return 500**
  - **Where:** `L/fx/CrossCurrencyTransferService.java:44-65`
  - **Bug:** read-then-insert. There is also no request-hash check, so the same key with a different body silently replays the old result.
- **H5. PENDING rows whose leg 1 fails permanently are retried every 15s forever**
  - **Where:** `L/fx/FxTransferRecoverySweep.java:80`
  - **Bug:** there is no `FAILED` transition. The sweep also posts leg 1 even after the quote has expired.
- **H6. No HTTP timeouts on the FX and Frankfurter clients**
  - **Where:** `L/fx/FxServiceClient.java:16`, `FX/config/RestClientConfig.java:12`
  - **Bug:** a hung Frankfurter blocks the single scheduler thread forever, so rates go stale permanently.

### Holds-service
- **H7. Capture completion never re-checks hold state**
  - **Where:** `H/service/HoldPoster.java:96-135`
  - **Bug:** capture races expiry, release, or a second capture across the HTTP call.
  - **Impact:** `held_balance` is decremented twice, and a capture of 60+60 on a 100 hold records `captured=120` and releases 140.
  - **Fix:** a CAPTURING state under a row lock; treat replays as no-ops.
- **H8. Ledger posts but the local completion fails, and nothing recovers it**
  - **Where:** `H/service/HoldService.java:80-85`
  - **Bug:** the hold stays ACTIVE, then the sweep EXPIRES it and emits `hold.released` for money that actually moved.
  - **Fix:** persist the capture intent before the HTTP call, and have a recovery sweep re-drive it.
- **H9. Dedup gate commits before the effect, so a failed apply is lost forever.** This affects both holds and the gateway.
  - **Where:** `H/messaging/LedgerTransactionPostedConsumer.java:42-47`, `G/messaging/LedgerTransactionPostedConsumer.java:61-69`
  - **Bug:** `markProcessedIfNew` commits on its own. If the balance update or withdrawal `submit()` then throws, the redelivery is seen as a duplicate and acked.
  - **Impact:** a lost cache update, or a lost withdrawal row (the customer is debited and the withdrawal is never reversed).
  - **Fix:** run the gate and the effect in one transaction; nack on failure.
- **H10. Out-of-order `ledger.transaction.posted` overwrites the balance with a stale value**
  - **Where:** `H/messaging/LedgerTransactionPostedApplier.java:48-53`
  - **Bug:** there is no version or sequence check, and republished events do arrive out of order.
- **H11. Available balance is overstated after each capture until the event arrives**
  - **Where:** `H/service/HoldPoster.java:127-130`
  - **Bug:** held is reduced immediately, but posted only drops asynchronously.
  - **Test:** `HoldCaptureIntegrationTest.java:93` asserts the wrong value.
- **H12. No idempotency-conflict detection for holds**
  - **Where:** `H/service/HoldService.java:40-55`
  - **Bug:** the same key with a different body returns the old hold. `HoldIdempotencyConflictException` is never thrown.

### Gateway-simulator
- **H13. Reversals hardcode `external-clearing-{currency}`; only USD is seeded (V7)**
  - **Where:** `G/messaging/LedgerTransactionPostedConsumer.java:63-67`, `G/service/WithdrawalResolutionService.java:80-83`
  - **Bug:** EUR/GBP reversals return 404, which produces a 500 or a stranded row (C6). The event's `creditAccountRef` is also ignored: a client-posted `WITHDRAWAL_EXTERNAL` from A to B (own accounts) gets "refunded" to A from clearing, so B keeps the money.
  - **Fix:** require `creditAccountRef == external-clearing-{ccy}`, and seed EUR/GBP.
- **H14. Any ledger error, including transient ones, marks the deposit REJECTED permanently**
  - **Where:** `G/service/DepositService.java:76-86`
  - **Bug:** the webhook returns 200, so the rail doesn't retry. On a timeout after the ledger committed, the ledger is credited but the gateway says REJECTED.
  - **Fix:** reject only on 4xx; on 5xx or I/O errors, roll back and return 503.

### Transaction-processor
- **H15. Any exception in `handleBatch` permanently kills the Debezium engine**
  - **Where:** `P/cdc/DebeziumEngineLifecycle.java:124-131`
  - **Bug:** `running` stays true, so it cannot restart, and health stays UP. The replication slot then pins WAL on ledger-postgres, so disk grows without bound.
  - **Triggered by:** a RabbitMQ outage (the chaos scenario 01 fault), a processor DB blip, or a bad record.
  - **Fix:** retry inside the batch, add a `CompletionCallback` that restarts the engine, and add a health indicator.

---

## Medium

**Ledger**
- **M1. Reversal state is split across two transactions**
  - **Where:** `L/service/TransactionService.java:126-146`
  - **Bug:** a crash leaves the reversal R itself reversible, so you get a double reversal row and the wrong status.
  - **Fix:** set `reversal_of_transaction_id` in the same transaction.
- **M2. Internal idempotency keys are predictable and share the client namespace**
  - **Where:** `TransactionService.java:142`
  - **Bug:** keys include `admin-reversal-{id}`, `external-deposit-…` and `external-withdrawal-reversal-…`. A client can pre-claim one, so the admin reversal or the compensation gets 409 forever.
- **M3. The idempotency hash omits `transactionType` and `description`, and the `|` join collides**
  - **Where:** `L/service/IdempotencyHasher.java:11-12`
  - **Example:** the refs `"a|b","c"` and `"a","b|c"` hash the same.
- **M4. No Bean Validation anywhere in ledger DTOs**
  - **Bug:**
    - amount ≤ 0 returns 500.
    - A null or long currency returns 500.
    - `Long` overflow on clearing accounts goes unchecked.
    - debit == credit is accepted.
    - A null `accountRef` gives a 409 "Account already exists: null".
    - Anyone can join another user's `accountGroupId`.
    - A bad status filter returns 500.
- **M5. Scheduler threads starve each other**
  - **Where:** `L/reconciliation/ProcessorReconciliationClient.java:29`
  - **Bug:** there is no timeout, and the single scheduler thread is shared with the FX recovery sweep. A hung processor stops FX recovery.
  - **Fix:** add timeouts and `spring.task.scheduling.pool.size >= 2`.
- **M6. Reconciliation never compares `accounts.balance_minor` to the sum of entries, or entry currency to account currency**
  - **Impact:** C2-style drift is invisible.

**FX**
- **M7. FX Service errors return 500 from the ledger**
  - **Where:** `L/fx/FxServiceClient.java:30-33`
  - **Bug:** errors are unmapped, and an empty body causes an NPE.
- **M8. Same-currency transfers always fail**
  - **Where:** `FX/sync/RateSyncJob.java:36`
  - **Bug:** no rate-1 pair exists. Reject with 400 or return 1.
- **M9. Destination amount math ignores minor units, truncates without a rounding mode, and overflows silently**
  - **Where:** `L/fx/CrossCurrencyTransferService.java:58-60`
  - **Fix:** use `Currency.getDefaultFractionDigits()`, `HALF_EVEN`, and `longValueExact()`.
- **M10. Unsupported currency is detected only after the row is created**
  - **Where:** `FxClearingAccountsProperties.get` (it returns null)
  - **Impact:** the row gets stuck in COMPENSATING.
- **M11. V6 migration expires every in-flight transfer at deploy time**
  - **Where:** `V6__add_expires_at_to_pending_fx_transfers.sql:1`
  - **Bug:** `DEFAULT now()` makes in-flight transfers instantly expired, so they are compensated.
  - **Fix:** backfill with `created_at + 60s`.
- **M12. Status codes differ from the spec**
  - **Bug:**
    - `GET /rates` for an unknown pair returns 422 (the spec says 404), and the test enforces the wrong value.
    - An in-progress FX replay returns 422.
    - `errorMessage` is lost on replay.
- **M13. `QuoteRequest` is not validated, and `amountMinor` is ignored**

**Holds**
- **M14. Capture is allowed after `expires_at` if the sweep hasn't run yet**
  - **Where:** `H/service/HoldPoster.java:101-106`
- **M15. Ledger 4xx/5xx errors become 500; the ledger client has no timeouts**
  - **Where:** `H/service/LedgerTransactionClient.java`
- **M16. No validation on holds**
  - **Bug:** amount ≤ 0 or a null currency returns 500. A negative `expiresInSeconds` is accepted. A bad status filter returns 500. Currency is never checked.
- **M17. *(suspected)* Lock-order inversion between capture-complete and expire/release can deadlock**
- **M18. Find-or-create race on the `account_balance_cache` insert**
  - **Fix:** use `ON CONFLICT DO NOTHING`.
- **M19. The spec's within-10% re-fetch of the authoritative balance is not implemented**

**Gateway-simulator**
- **M20. Concurrent duplicate webhooks return 500**
  - **Where:** `G/service/DepositService.java:58-68`
  - **Bug:** read-then-insert. Chaos test 07's counter assertion can fail.
- **M21. The ledger HTTP call runs inside the DB transaction with no timeouts**
  - **Impact:** a slow ledger exhausts the Hikari pool.
- **M22. Confirm and sweep race into lost updates (no `@Version`)**
- **M23. A ledger admin reversal plus a gateway reversal double-refunds**
  - **Bug:** different keys, and no `reversal_of_transaction_id` link.
- **M24. `ApiExceptionHandler` doesn't map ledger client errors (generic 500)**

**Transaction-processor**
- **M25. A poison-pill outbox record (null field, bad UUID) wedges CDC on every restart**
  - **Where:** `P/cdc/OutboxEventPayloadMapper.java:28-34`
- **M26. Consumer exceptions leave messages unacked indefinitely (MANUAL ack, no nack or DLQ)**
  - **Where:** `P/messaging/OutboxEventConsumer.java:48-58`
- **M27. Returned (unroutable) messages are marked PUBLISHED**
  - **Bug:** there is no `ReturnsCallback`, and `getReturned()` is ignored.
- **M28. `snapshot.mode=no_data` loses outbox rows written before the slot exists (the provision window)**
- **M29. Tests start the real CDC engine against `localhost:5432` and can steal the dev stack's replication slot**
  - **Fix:** set `cdc.engine.auto-startup: false` in `application-test.yml`.

**Infra / gateway**
- **M30. README says `GET /accounts/{ref}` and `GET /transactions/{id}` are admin-only; the code leaves them open**
  - **Impact:** alice can read bob's balance.
- **M31. All service, DB, RabbitMQ, Keycloak (both with default logins) and Toxiproxy ports bind to 0.0.0.0**
  - **Impact:** the gateway auth can be bypassed from the LAN.
  - **Fix:** use `127.0.0.1:` bindings.
- **M32. The `host.docker.internal` issuer breaks on Linux Docker Engine (no `extra_hosts: host-gateway`)**
- **M33. Chaos scenario 08 fails on every run after the first**
  - **Bug:** it filters only by a reused account, so the output becomes `REVERSEDSUBMITTED`.
- **M34. `smoke-test.sh` is not re-runnable**
  - **Bug:** `ON CONFLICT DO NOTHING` drains `smoke-a`. On the 6th run it exits silently through `curl -sf` and `set -e`.
- **M35. The ledger's default port is 8080 (`application.yml:2`, Dockerfile `EXPOSE 8080`), but every client expects 8090**
  - **Impact:** it clashes with the gateway when run outside compose.

---

## Low

- **Ledger:**
  - The admin-reversal retry returns 409, but the spec says it should replay.
  - An empty holds response causes an NPE (500, not a fail-closed 503).
  - The missing-outbox check skips REVERSED transactions.
  - The zero-sum trigger is INSERT-only, with no append-only guard.
  - One malformed transaction breaks the `GET /transactions` list.
- **FX:**
  - Staleness uses 2× the interval and the local sync time, and historical lookups are always "stale".
  - `expiresAt` comes from the FX clock but is checked against the ledger clock.
  - `consumed_at` is never set.
  - Compensation metric names differ from the spec.
  - `LEG2_POSTED`/`FAILED` statuses are unused, and the sweep index is missing.
- **Holds:**
  - Capture ignores `Idempotency-Key`.
  - The outbox publisher has no confirms, and no queue is bound to `holds.#`, so events are dropped.
  - Event payloads lack the captured amount and currency.
  - There is no `CHECK (held_balance_minor >= 0)`.
  - There is no DLQ.
- **Gateway-sim:**
  - No DTO validation (null `externalReference` returns 500; null currency becomes `external-clearing-null`).
  - A REJECTED deposit still returns 201/200.
  - The outbox publisher is dead code (nothing writes the outbox).
  - The timeout counter counts skipped rows.
  - Events without the `outboxEventId` header are silently dropped.
- **Processor:**
  - `PublishRetryService` is unbounded, re-sends in-flight rows, and can downgrade PUBLISHED to FAILED.
  - `CdcProgress.last_lsn` is always null and heartbeats are ignored.
  - A null `outboxEventIds` returns 500, and there is no size cap.
  - `DUPLICATE_IGNORED` is never set.
  - The executor is not awaited on shutdown.
- **Gateway / infra:**
  - `HEAD` bypasses the GET-only admin matchers (leaking `Content-Length`).
  - The smoke admin assertion `!= 403` passes on 401 and 500.
  - Chaos 01 adds its toxic after the post, so it may not test the outage.
  - `provision.sh` swallows errors and falsely reports healthy.
  - The README says gateway-sim calls the ledger through the gateway; it calls it directly.
  - `KC_HOSTNAME_PORT` is ignored on Keycloak 25.
  - The Grafana datasource has no `uid: Prometheus`.

---

## Test-suite problems (tests that pass while bugs exist)

- `HoldCaptureIntegrationTest`:
  - its ledger stub always succeeds, which hides C5;
  - it asserts the overstated balance (H11).
- `WithdrawalResolutionServiceIntegrationTest`:
  - it uses `external-clearing-EUR`, which doesn't exist;
  - it treats re-reversing a REVERSED row as expected (it encodes C7).
- `WithdrawalTimeoutSweepIntegrationTest`: covers only the happy path, so C6 is never exercised.
- No tests at all for:
  - FX leg-1 failure (C3);
  - a crash after leg 2 with an expired quote (C4);
  - clearing refs as the source (C1);
  - currency mismatch (C2);
  - concurrent transfers with different keys (H1);
  - more than 500 outbox rows (H2);
  - RabbitMQ down during CDC (C8/H15);
  - gateway admin gates and route precedence.
- `RateControllerIntegrationTest` enforces 422 where the spec says 404.
- `RateSyncJobIntegrationTest` depends on method order (shared container).
- `AccountRepositoryLockingIntegrationTest` proves nothing about serialization and re-seeds fixed refs.
- `AccountBalanceCacheLockingIntegrationTest` re-implements the lock inline instead of calling production code.
- *(suspected)* Scheduled sweeps and jobs are enabled during tests, which can cause flakiness (FX recovery race test, reconciliation cleanup).
