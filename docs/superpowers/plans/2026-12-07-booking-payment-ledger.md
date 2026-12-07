# Booking, Payment, Notification and Ledger Integration Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking. This file holds Part A; Part B is detailed in `2026-12-07-booking-payment-ledger-part-b.md` and starts after Part A is finished.

**Goal:** Build the transactional side of SeatFlow: Booking, Payment and Notification (Java) on top of the finished Seat Service, with the Ledger acting as SeatFlow's own payment provider (card only), so that a ticket exists only if the Ledger recorded the payment and refunds follow the slab policy.

**Architecture:** The Ledger (`services/ledger`, SeatFlow's own fork) plays the role of Razorpay plus bank: SeatFlow Payment calls its merchant API with an API key and receives signed webhooks with retries, queries status by key when a webhook is missing, and republishes the outcome onto SeatFlow's Kafka. The Ledger shares no database, queue or topic with SeatFlow and runs in its own Compose profile and network. Booking owns the booking state machine and sagas; Payment owns money records; Notification delivers tickets. Every Java service uses one shared library for the transactional outbox, inbox, JWT validation, service tokens and correlation IDs.

**Tech Stack:** Java 21, Spring Boot 4.1.x (4.1.3 at planning time; 3.x is out of OSS support and 4.0 ends 2026-12-31), Spring Security resource server, Spring JDBC, Flyway, Spring Kafka, Testcontainers 2.x, Maven 3.9; Go (one Seat change); Postgres 16, Redis 7, Kafka KRaft, Keycloak 26; vendored Ledger on Java 21, moved from Spring Boot 3.3.4 to 4.1.x by Task A2b (D13).

**Spec:** `docs/superpowers/specs/2026-12-06-booking-engine-design.md` (revision 4), sections 4.3-4.5, 5, 6, 7, 14, 15. Design RFCs: `docs/rfcs/0001-seat-ownership-and-concurrency.md` (accepted) and `docs/rfcs/0002-booking-and-payment-saga.md` (revision 3). Owner decisions: `.superpowers/sdd/sp3/decisions.md` (authoritative; where they differ from the spec or CLAUDE.md, the decisions win and the document is updated). Scope cuts D19 to D21 (no wallet, Ledger admin screens, customer names in the Ledger or door scanning; no admin cancel, top-up refund or show cancel and reschedule; no standalone Ledger load test; network chaos tests move to sub-project 8): `docs/deferred-scope.md`. Project rules: `CLAUDE.md`.

## Global Constraints

- A booking is `CONFIRMED` only after the Ledger's record of the payment is matched to it. A ticket exists only for a `CONFIRMED` booking.
- Postgres in the Seat Service is the final authority on seats. Booking never writes seat state; it calls `reserve`, `confirm`, `release`.
- Every mutating endpoint is idempotent on a client-supplied key. A gateway or Ledger timeout is retried with the same key, never as a new payment.
- Every event goes through the transactional outbox; no Kafka publish from a request handler. Every consumer writes `processed_event` (keyed `(consumer, event_id)`) in the same transaction as its business change.
- Event envelope is unchanged: `eventId, type, version, producer, occurredAt, aggregateId, aggregateSeq, actor{id,role}, correlationId, causationId, traceId, payload`; `actor.role` stays `customer|admin|support|system`.
- Money is integer paise. `refund = floor(paise * slab% / 100)`. Total refunds never exceed the payment, enforced in Payment and atomically in the Ledger. Key: `refund:{bookingId}`, one refund per booking.
- Slab boundaries (D1): exactly 48 h before the show gives 75%, exactly 12 h gives 75%, exactly 4 h gives 50%.
- No card data in any SeatFlow service, log, event or audit record. The browser tokenizes directly with the gateway-simulator (D4).
- Services validate JWTs and ownership themselves (issuer, audience `seatflow-api`, RS256/ES256 only, realm roles `customer|admin|support|service`).
- One Postgres container, one schema per service, `<svc>_owner` for Flyway and `<svc>_app` at runtime. Migrations are forward-only, backward-compatible (expand/contract, ADR 0001); applied migrations are never edited.
- Timeouts on every outbound call; retries only on idempotent calls with exponential backoff and jitter; graceful shutdown drains requests and consumers.
- Structured JSON logs only, always with `traceId` and `correlationId`; never log request bodies, `Authorization` headers or secrets.
- Concurrency and consistency tests use real Postgres, Redis and Kafka (Testcontainers for Java, the Compose stack for Go). Never mock the thing being verified. Never weaken or delete a test.
- Contract tests are shared fixture files, not Pact (D8).
- Secrets come from environment variables. Only dev placeholders in `.env.example`; real values in the gitignored `.env`.
- Memory: 16 GB machine. `mem_limit` on every container: booking 640m, payment 640m, notification 384m. Do not run the Ledger's standalone stack and the SeatFlow `core` profile at the same time (port and memory clash).
- No new dependency without the reason stated in the task that adds it.
- Commit trailer on every commit: `Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>`. Run commands from Git Bash.

## Rulings made while planning (change only with the user)

1. **Spring Boot 4.1.x** for the three new services. The vendored Ledger keeps its own POM and is not part of the SeatFlow Maven reactor.
2. **Java integration tests use Testcontainers** (CLAUDE.md section 9), unlike the Go modules which use the Compose stack. `*Test` = unit (surefire), `*IT` = integration (failsafe).
3. **One Keycloak client per calling service** (`seatflow-booking`, `seatflow-payment`, `seatflow-notification`), each with role `service`, so internal calls are attributable by `azp`. `seatflow-svc` stays for smoke checks and tests.
4. **Booking payload schemas are opened, with card fields forbidden by name** (`"cardNumber": false` and friends), so the existing `*.extra-field.json` invalid fixtures keep passing unchanged.
5. **D7 uses an attempt token** in the Redis hold record, so only the `ReserveSeats` attempt that moved a hold to `RESERVING` can move it back (RFC 0001 amendment 1).
6. **Java service images** are `eclipse-temurin:21-jre-alpine` pinned by digest (it has `wget` for the healthcheck), non-root.

## File Structure (Part A)

```
pom.xml                         NEW: parent and aggregator for libs/events/java, libs/platform/java, services/{booking,payment,notification}
libs/events/java/               + PayloadValidator (mirror of libs/events/payload.go)
libs/events/schema/payloads/    booking.* opened
libs/platform/java/             NEW artifact dev.seatflow:seatflow-platform
  src/main/java/dev/seatflow/platform/
    web/        correlation filter, request log, error body {code,message}
    security/   resource-server config, role mapping, service-token client
    outbox/     OutboxWriter, OutboxRelay
    inbox/      InboxGuard, Kafka error handling and DLQ
services/booking/               skeleton: application, config, db/migration/V1__messaging.sql, Dockerfile
services/payment/               same shape
services/notification/          same shape
services/seat/internal/         D7: redisgate/scripts/restore_held.lua, reserve.go
services/ledger/                dropped parts removed (web app included), .env.example, parameterised compose, Boot 4.1
docs/ledger/baseline-verification.md
tools/checks/                   booking.sh payment.sh notification.sh
```

## Task order and dependencies

A1 -> A2 -> A2c -> A2b (verify the untouched Ledger, prune and parameterise, rewrite the unpushed history, upgrade). A2c is run separately, by itself, right after A2 and in any case before the first push of `main`. A2b (or its dated D13 scan exception) must also be done before that push: until then the CI `scan` job fails on the Ledger's Spring Boot 3.3.4 dependencies. A3 is independent. A4 -> A5 -> A6 -> A7. A8 depends on A6 only for the compose environment variables and may be done before it.

---

# Part A: executable now

### Task A1: Ledger baseline verification (build, tests, chaos suite)

**Files:**
- Create: `docs/ledger/baseline-verification.md`
- Modify: nothing under `services/ledger` (a failure is recorded and raised, not fixed silently)

**Interfaces:**
- Consumes: `services/ledger` as first imported, unmodified (pre-rewrite commit `26ac55f`, now only in the Task A2c bundle; the import in the current history is `c1d57b3`, already pruned), its `pom.xml`, `Makefile` (`up`, `down`, `smoke-test`, `chaos-test`, `web-test`), `chaos/scenarios/01..09`.
- Produces: a recorded baseline (test counts, pass/fail per chaos scenario, memory, scan findings) that every later Ledger change is compared with. CLAUDE.md section 12 item 7 evidence; the chaos scripts run only here (D11).

- [ ] **Step 1: Preconditions.** `make down` at the repo root (ports 8080, 8090 and 5672 clash). Record `java -version` (21), `mvn -v` (3.9), `docker version`, free RAM.
- [ ] **Step 2: Unit and integration tests.** `mvn -B -f services/ledger/pom.xml verify` (Testcontainers; Docker must run). Record per module: tests run, failures, errors, skipped. A module that reports zero tests run is a failure of this step.
- [ ] **Step 3: Web.** `make -C services/ledger web-test`.
- [ ] **Step 4: Stack and smoke.** `make -C services/ledger up && make -C services/ledger smoke-test`. `fx-service` calls `api.frankfurter.dev`; note if there is no network. Record `docker stats --no-stream`.
- [ ] **Step 5: Chaos.** `make -C services/ledger chaos-test` (01-05), then run `chaos/scenarios/06` to `09` with `bash` from `services/ledger` (the Makefile does not include them). Record each result and duration. A flaky result is run three times and all three are recorded.
- [ ] **Step 6: Security scan.** `MSYS_NO_PATHCONV=1 docker run --rm -v "$(pwd):/repo" aquasec/trivy fs --scanners vuln,secret --severity HIGH,CRITICAL --ignore-unfixed /repo/services/ledger`. Record the count and the affected artifacts. The CI `scan` job covers the whole repo, so any finding here will fail CI once the import is pushed (Task A2b).
The record lists counts, artifacts and file paths only: **never paste a matched secret value** from the scan or from any upstream file into this document.
- [ ] **Step 7: BUG_REPORT.** For each Critical and High item in `services/ledger/BUG_REPORT.md`, record `fixed (test name)`, `fixed (code only, no test)` or `open`.
- [ ] **Step 8: Stop and report** if anything is red. `make -C services/ledger down`. Commit: `docs(ledger): baseline verification of the imported Ledger`.

---

### Task A2: Prune the Ledger fork and parameterise the demo credentials (D10, D11)

> This task ran before scope cut D19 and kept the Ledger's admin screens. A second commit, `d9bd645` (pre-rewrite id; A2c folded both A2 commits into the import `c1d57b3`) `fix(ledger): drop the web app, reconciliation and secret-check gaps`, completes A2: it deletes `services/ledger/web` (with the `web-test` target) and removes a default-login line from `BUG_REPORT.md`. The web steps below are the record of the first commit. A2c removes the web app from history too (`docs/deferred-scope.md`). RabbitMQ stays in the standalone stack only for the simulator's legacy flows; SeatFlow's deployment has none.

All paths below are under `services/ledger/`.

**Delete:**
- `api-gateway/`, `fx-service/`, `holds-service/`, `transaction-processor/`, `chaos/`, `scripts/`, `keycloak-realm/`, `prometheus/`, `grafana/`
- `ledger-postgres-init/` (its only script creates the replication role of the removed processor)
- `docs/` (upstream plans and specs; they carry demo logins, client secrets and password defaults)
- Web: `web/src/pages/app/`, `web/src/pages/Landing.tsx` and `Landing.test.tsx`, `web/src/pages/admin/{AdminHolds,AdminPaymentRail}{,.test}.tsx`, `web/src/accounts/`, `web/src/test/accountsMock.ts`, `web/src/hooks/{signedAmount,useAccountLookup,useAllTransactions,useAvailableBalance,useHolds,useInvalidateBalances,useRecentTransactions}.ts`, `web/src/hooks/useAvailableBalance.test.tsx`

**Create:** `.env.example`, `check-no-literal-secrets.sh`, `smoke.sh`, and three tests under `ledger-service/src/test/java/com/ledger/ledgerservice/`: `service/PostingWithoutHoldsAndOutboxIntegrationTest.java`, `reconciliation/ReconciliationOutboxDisabledIntegrationTest.java`, `api/CrossCurrencyDisabledIntegrationTest.java`

**Modify:**

| File | Change |
|---|---|
| `pom.xml` | modules `ledger-service`, `gateway-simulator` only; drop the `spring-cloud.version` property and BOM import (only the gateway used it) |
| `ledger-service/Dockerfile`, `gateway-simulator/Dockerfile` | remove the `COPY` lines for the POMs of the four deleted modules (the build fails otherwise) |
| `docker-compose.yml` | see below |
| `Makefile` | targets `env`, `up` (`env`, then `docker compose up -d --build --wait`), `down`, `smoke-test` (`bash smoke.sh`), `web-test`; remove `seed-demo`, `chaos-test*` and every call into `scripts/` |
| `README.md` | replace with a short one: what is kept, `make env up smoke-test`, no logins |
| `.gitignore` | drop the Debezium offsets line |
| `ledger-service/src/main/resources/application.yml` | `password: ${DB_PASSWORD}` (no fallback); `holds.enabled: ${HOLDS_ENABLED:true}`, `fx.enabled: ${FX_ENABLED:true}`, `fx.transfer-sweep.enabled: ${FX_TRANSFER_SWEEP_ENABLED:true}`, `ledger.outbox.enabled: ${LEDGER_OUTBOX_ENABLED:true}`. Keep the `holds`, `fx` and `processor` base URLs: their client beans still need them |
| `gateway-simulator/src/main/resources/application.yml` | no fallback for `DB_PASSWORD`, `RABBITMQ_USER`, `RABBITMQ_PASSWORD` |
| `ledger-service/.../service/TransactionPoster.java` | with `holds.enabled=false` use a held balance of 0 without calling `HoldsServiceClient` (the insufficient-funds check on the account balance stays); with `ledger.outbox.enabled=false` skip the outbox insert. `HoldsServiceClient` itself is unchanged |
| `ledger-service/.../reconciliation/ReconciliationChecks.java` | with `ledger.outbox.enabled=false`, `runDbChecks()` returns empty missing-outbox and stale-row lists (so the processor is never called). Same property as the poster |
| `ledger-service/.../api/CrossCurrencyTransferController.java` | `@ConditionalOnProperty(name = "fx.enabled", havingValue = "true", matchIfMissing = true)` |
| `web/src/App.tsx` | remove the imports and routes of every deleted page and `AccountProvider`; `/` and unknown paths redirect to `/admin`; keep `/auth/callback` and the three admin routes (accounts, transactions, reconciliation) |
| `web/src/routes/RequireAdmin.tsx` | render `NotAuthorizedNotice` instead of redirecting to `/app` |
| `web/src/routes/AuthCallback.tsx` | on success go to `/admin`; on failure show an error (redirecting to `/` would loop into login) |
| `web/src/auth/roles.ts`, `roles.test.ts` | remove `landingRouteFor` and its two cases (the behaviour is gone) |
| `web/src/ui/AppShell.tsx`, `index.ts` | remove `USER_NAV` and the holds, payment-rail and metrics entries |
| `web/src/ui/AppShell.test.tsx` | the same assertions against `ADMIN_NAV` |
| `web/src/pages/admin/AdminLayout.tsx`, `AdminLayout.test.tsx` | remove the "View my account" link and its case |

**`docker-compose.yml` after the change** has exactly `ledger-postgres`, `gateway-sim-db`, `rabbitmq`, `ledger-service`, `gateway-simulator`:
- Remove `toxiproxy`: its proxies were created only by `scripts/provision.sh`. `ledger-service` connects to `ledger-postgres:5432`, `gateway-simulator` to `rabbitmq:5672`.
- Remove `processor-postgres`, `fx-db`, `holds-db`, `keycloak`, `api-gateway`, `web`, `prometheus`, `grafana`, their volumes, the Debezium volume, the init-script mount and the logical-replication `command` flags.
- Keep RabbitMQ in the standalone stack: the simulator's legacy flows need it (it stays there, RFC 0002 section 9.8; Part B Task 3).
- `ledger-service` environment: remove the processor, FX, holds and Keycloak variables (keys are fetched lazily, so it starts without Keycloak); set `HOLDS_ENABLED`, `FX_ENABLED`, `FX_TRANSFER_SWEEP_ENABLED`, `LEDGER_OUTBOX_ENABLED` to `"false"`.
- Every password and RabbitMQ user is `${VAR:?}` from `.env` (`make env` copies `.env.example`, which holds placeholders; the root `.gitignore` already ignores `.env`). RabbitMQ gets `RABBITMQ_DEFAULT_USER`/`PASS` from the same variables.
- Healthchecks (`wget` on `/actuator/health`) on both Java services and `depends_on` healthy databases and broker, so `up --wait` means ready.

**Known dead until later (state this in the new README):** the simulator's withdrawal flow relied on the removed processor's events and is not revived (Part B Task 3 can switch the legacy flows off); `ledger-service` has no authentication beyond its loopback-only port until Part B Task 7.

- [ ] **Step 1: Write the failing check, before deleting anything.**
  - Create the **ignored local file** `.superpowers/sdd/sp3/ledger-secret-literals.txt` (repository root; already ignored): one exact string per line, LF endings, no blank lines. Take the client `secret` values and user credential values from `keycloak-realm/ledger-realm.json` and any further demo secrets from `scripts/`, `chaos/lib/`, the README login tables and `docs/`. List only distinctive strings. **Never copy them into a tracked file, a commit message or a report.**
  - `check-no-literal-secrets.sh [--require-literals] [--rev <commit>]` contains no literal. It searches with `git grep` (working tree, or the given commit) and has two layers:
    1. Patterns, over `services/ledger` except `**/src/test/**`, `*.test.ts(x)`, `*.md`, `package-lock.json`, `.env.example` and the script itself: a `PASSWORD`, `PASS` or `SECRET` key in YAML, properties, env, shell or JSON whose value is not a `${VAR}` or `${VAR:?}` reference; any `${...PASSWORD...:default}` or `${...SECRET...:default}`; SQL `PASSWORD '...'`. This layer covers the defaults that are ordinary words, which cannot be searched as strings.
    2. Fixed strings from the local file (`SECRET_LITERALS_FILE` overrides the path), over **all** tracked files. File absent: print that this layer did not run; with `--require-literals`, fail. Reject a file with blank lines or CR characters.
  - Throwaway Testcontainers passwords in `src/test/**` are allowed and stay: they guard only a container that lives for one test class.
  - Run it with `--require-literals`. Both layers must report findings now.
- [ ] **Step 2: Write the failing Java tests** (real Postgres, no holds or processor stub):
  - holds and outbox off: a funded debit posts, an overdraft is still refused, no outbox row is written;
  - outbox off: postings with `created_at` moved back past the 1-minute grace give a `COMPLETED` reconciliation run with no `OUTBOX_MISSING` or stuck finding, and `processor.base-url` points at a closed port;
  - `fx.enabled=false`: `POST /transfers/cross-currency` is 404.
- [ ] **Step 3: Delete, then make the changes in the table.** Existing tests of the kept Java modules are not edited. If a context no longer starts because a removed fallback is unresolved, supply a throwaway value in test resources, never in `src/main`.
- [ ] **Step 4: Write `smoke.sh`** (replaces the deleted scripts): both health endpoints; create two USD accounts; fund one from `external-clearing-USD` (header `X-Internal-Caller`); move money between the two (201, then replay 200); `POST /reconciliation/runs` is `COMPLETED` with zero counts; the cross-currency route is 404.
- [ ] **Step 5: Verify.** `bash services/ledger/check-no-literal-secrets.sh --require-literals` passes; `mvn -B -f services/ledger/pom.xml verify` gives the Task A1 results for the kept modules plus the new tests; `make -C services/ledger web-test` passes (tests and production build); `docker build -f services/ledger/web/Dockerfile services/ledger` succeeds; from a fresh volume `make -C services/ledger down up smoke-test` passes; then `down`.
- [ ] **Step 6: Commit** `chore(ledger): remove unused parts, read credentials from the environment` (A2c used the follow-up commit `d9bd645`, a pre-rewrite id, see the note above).

---

### Task A2b: Ledger modules to Spring Boot 4.1 (D13)

**Files:** `services/ledger/pom.xml`, the `ledger-service` and `gateway-simulator` modules and tests.

**Interfaces:** after A2 and A2c, before any payment feature and before the first push of `main` (the CI `scan` job). Time box: **8 hours of working time** from the start of Step 2. If it is exceeded, stop, record a dated written scan exception (finding, reason, expiry date) and continue on the old line.

- [ ] **Step 1:** Record the start time and the current test counts.
- [ ] **Step 2:** Upgrade; fix Jackson 3 and test changes without weakening a test.
- [ ] **Step 3: Verify** `mvn -B -f services/ledger/pom.xml verify` (same test counts) and the Trivy scan.
- [ ] **Step 4: Commit** `build(ledger): Spring Boot 4.1`.

---

### Task A2c: Keep the demo passwords out of history (D12)

> **Done 2026-12-07; do not run again.** The ids `26ac55f`, `0b27c38` and `d9bd645` below are pre-rewrite and exist only in the local bundle `$HOME/seatflow-before-a2c.bundle`. The import is now `c1d57b3`; the A1 baseline was measured on the old import `26ac55f`.

Run **separately**, right after A2 and **before the first push of `main`**, never as part of another task. It rewrites only unpushed commits. Nothing on `origin` changes, nothing is force-pushed, and this task does not push.

**Preconditions (all must hold; otherwise stop):**
- The owner has agreed to start now and has changed any demo password reused elsewhere.
- No other agent, session or editor is writing to the repository; `git worktree list` shows one worktree and `git stash list` is empty.
- `git status --porcelain` is empty (commit this plan and all work first). Never run `git clean`: it would delete the ignored literal list and `.env`.
- `git fetch origin`, then `git merge-base --is-ancestor origin/main main` succeeds, and `git rev-list --merges origin/main..main` is empty.
- `.superpowers/sdd/sp3/ledger-secret-literals.txt` exists and the A2 check passes on the working tree.
- `git merge-base --is-ancestor d9bd645 main` succeeds (the second A2 commit; if the history was already rewritten, stop).
- Positive control: the verification loop of Step 3, run **before** the rewrite, reports findings.
- No earlier report in the range (A1's in particular) quotes a literal. If one does, stop: the filter below only replaces `services/ledger`.

- [ ] **Step 1: Bundle, outside the repository** (`*.bundle` is not ignored). The bundle holds the literals: keep it local.

```bash
git bundle create "$HOME/seatflow-before-a2c.bundle" main
git bundle verify "$HOME/seatflow-before-a2c.bundle"
export OLD=$(git rev-parse main)
export IMPORT=$(git log --reverse --format=%H origin/main..main -- services/ledger | head -n 1)
export PRUNED=$(git rev-parse --verify 'd9bd645^{commit}')   # second A2 commit: no web app, no default-login line
test -n "$IMPORT" && test -n "$PRUNED"
test -z "$(git ls-tree --name-only "$PRUNED" services/ledger/web)"
```

- [ ] **Step 2: Rewrite.** Every commit from the import up to `d9bd645` gets that commit's `services/ledger` tree, whatever else it changed; later commits keep their own trees on top of it. The import message no longer says "unmodified". Both A2 commits (`0b27c38` and `d9bd645`) change only `services/ledger`, so both become empty and are dropped.

```bash
FILTER_BRANCH_SQUELCH_WARNING=1 git filter-branch --prune-empty \
  --index-filter 'if git merge-base --is-ancestor "$GIT_COMMIT" "$PRUNED" &&
      git rev-parse -q --verify "$GIT_COMMIT:services/ledger" >/dev/null; then
    git rm -r -q --cached services/ledger &&
    git read-tree --prefix=services/ledger/ "$PRUNED:services/ledger"
  fi' \
  --msg-filter 'if [ "$GIT_COMMIT" = "$IMPORT" ]; then
    printf "%s\n" "chore(ledger): import Ledger Platform V6, pruned and parameterised" "" \
      "Vendored fork with unused parts removed and credentials read from the environment." "" \
      "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"
  else cat; fi' \
  -- origin/main..main
```

- [ ] **Step 3: Verify every commit.** A filesystem scan (Trivy `fs`) proves nothing about history and demo strings are not scanner patterns, so it does not count.

```bash
LIT=.superpowers/sdd/sp3/ledger-secret-literals.txt
for c in $(git rev-list origin/main..main); do
  git grep -I -l -F -f "$LIT" "$c" -- . && echo "FAIL literal in $c"
  bash services/ledger/check-no-literal-secrets.sh --require-literals --rev "$c" || echo "FAIL check $c"
done
git log --format=%B origin/main..main | grep -q -F -f "$LIT" && echo "FAIL literal in a message"
git merge-base --is-ancestor origin/main main && echo "origin/main still an ancestor"
test "$(git rev-parse 'main^{tree}')" = "$(git rev-parse "$OLD^{tree}")" && echo "tip tree unchanged"
test -z "$(git log --format=%H origin/main..main -- services/ledger/web)" && echo "web app in no commit"
```

No `FAIL` line, and all three confirmations, are required. On any failure `git reset --hard "$OLD"` (the tree was clean) and report.

- [ ] **Step 4: Clean up and document.** `git update-ref -d refs/original/refs/heads/main`. Replace the `26ac55f` references, and mark the `0b27c38` and `d9bd645` ids in this plan as pre-rewrite (RFC 0002 sections 2 and 9, this plan, `docs/ledger/baseline-verification.md`) with the new import commit id. Also replace `17505b7` (the Spec line of the Part B plan) with its new id: the rewrite renumbers it too. Note there that the A1 baseline was measured on the old commit, which exists only in the local bundle. Commit `docs: update the Ledger import commit references`.
- [ ] **Step 5: Push rule, for whoever pushes later:** only after A2b or its dated D13 exception, and only `git push origin main`. Never `--all`, `--mirror`, `--tags` of old refs, or the bundle.

---

### Task A3: Seat keeps the hold when ReserveSeats fails transiently before commit (D7)

**Current behaviour (`services/seat/internal/reserve/reserve.go`):** after `ToReserving`, every `runTx` error with `unknownCommit == false` calls `abort()`, which deletes the hold keys, so the retry gets `409 HOLD_INVALID`. This includes transient causes (`DB_UNAVAILABLE` from begin, lock, insert, history or outbox; `GENERATION_RECOVERING` when the generation row is missing). Separately, a transport error from `ToReserving` itself may mean the script ran: the hold then stays `RESERVING` and dies after `RESERVING_TTL`.

**Target behaviour:**

| Outcome of an attempt | Hold afterwards |
|---|---|
| Pre-commit `*Error` with status 503 | back to `HELD`, original expiry |
| Transport error from `ToReserving` | back to `HELD` if this attempt had moved it, else untouched |
| Definitive (`SEAT_CONFLICT`, `HOLD_INVALID`, `SHOW_VERSION_MISMATCH`, `SHOW_NOT_BOOKABLE`, `SHOW_NOT_FOUND`, `BOOKING_ID_CONFLICT`, `RESERVATION_EXPIRED`, `INTERNAL`, any non-`*Error`) | aborted, as today |
| Commit outcome unknown | untouched `RESERVING`, as today |
| Process crash | `RESERVING_TTL` frees the keys, as today |
| Original hold expiry passed during the attempt | hold removed |

The hold TTL is never extended. HTTP statuses, codes and `Retry-After` do not change.

**Files:**
- Create: `services/seat/internal/redisgate/scripts/restore_held.lua`
- Modify: `services/seat/internal/redisgate/gate.go`, `scripts/to_reserving.lua`, `internal/reserve/reserve.go`, `gate_test.go`, `reserve_test.go`, `docs/rfcs/0001-seat-ownership-and-concurrency.md` (amendment 1), `docs/rfcs/0003-failure-and-recovery.md` (sections 2.1 and 2.2), `CLAUDE.md` section 4

**Interfaces:**
- `redisgate.Result` gains `Attempt string` (Go side only, `json:"-"`). `ToReserving` keeps its signature, generates a random attempt id, and returns it in `Result.Attempt` **also when it returns an error**.
- New `(*Gate).RestoreHeld(ctx, showID, userID, holdID string, gen int64, attempt string) (Result, error)`; `Result.Err` values: `STALE_GENERATION`, `HOLD_NOT_FOUND`, `NOT_OWNER`, `HOLD_MISMATCH`, `BAD_STATE`, `NOT_ATTEMPT`, `HOLD_LOST`, `EXPIRED`.
- `reserve.Gate` gains `RestoreHeld` (grep for other implementers of the interface).
- Script arguments: `to_reserving.lua` and `restore_held.lua` take `ARGV[6]=attempt`, seat ids from `ARGV[7]` (so `n = #ARGV - 6` and the CSV comparison starts at 7). `holdScript` gets a variadic of extra arguments inserted before the seat ids; the other scripts are unchanged.

`to_reserving.lua`, added after the `ownsAll()` check and before `pexpireAll` (add `'expiresAt'` as the sixth `HMGET` field):

```lua
local pttl = redis.call('PTTL', KEYS[3])
if pttl <= 0 then return fail('HOLD_LOST') end
local t = redis.call('TIME')
local nowMs = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
redis.call('HSET', KEYS[3], 'attempt', ARGV[6],
  'heldUntilMs', string.format('%d', nowMs + pttl), 'heldExpiresAt', rec[6])
```

`restore_held.lua`, after the same generation, owner and seat-list checks as `abort_reserving.lua`, with its `cleanup()` and `to_reserving.lua`'s `ownsAll()`:

```lua
local s = redis.call('HMGET', KEYS[3], 'state', 'attempt', 'heldUntilMs', 'heldExpiresAt')
if s[1] ~= 'RESERVING' then return fail('BAD_STATE') end
if s[2] ~= ARGV[6] then return fail('NOT_ATTEMPT') end
if not ownsAll() then return fail('HOLD_LOST') end
local at = tonumber(s[3])
local t = redis.call('TIME')
if at <= tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000) then
  cleanup()
  return fail('EXPIRED')
end
for i = 1, n do redis.call('PEXPIREAT', KEYS[3 + i], at) end
redis.call('PEXPIREAT', KEYS[3], at)
redis.call('PEXPIREAT', KEYS[2], at)
redis.call('HSET', KEYS[3], 'state', 'HELD', 'expiresAt', s[4])
redis.call('HDEL', KEYS[3], 'attempt', 'heldUntilMs', 'heldExpiresAt')
return cjson.encode({ok = true})
```

`reserve.go` changes:

```go
// transient reports a failure the caller may retry with the same hold.
func transient(err error) bool {
	var e *Error
	return errors.As(err, &e) && e.Status == http.StatusServiceUnavailable
}
```

- After `ToReserving` returns an error: `s.restore(ctx, req, gen, r1.Attempt)`, then return `redisErr` as today.
- After `runTx` returns an error with `!unknownCommit`: if `transient(err)` call `restore` (no feed resync, the seats stay held); else `abort` and `Feed.Resync` as today.
- `restore` mirrors `abort`: `context.WithoutCancel`, `OpTimeout`, best effort, warn on error; on `EXPIRED` call `Feed.Resync`. If it fails, the `RESERVING` TTL is the backstop.
- `finishRedis`: `BAD_STATE` no longer implies "already RESERVED" (a hold can now be `HELD` again). Return early only when `r.OK`, or `r.Err == "BAD_STATE"` and `ActiveHold` reports this hold id with state `RESERVED`; otherwise fall through to `MarkOwnedIf`. If the fall-through was for a hold that `ActiveHold` reports as `HELD` under this hold id, also call `s.dropStaleHold` after `MarkOwnedIf` (`holdRef` of show, hold and user), so the leftover `holdrec` and `uhold` keys do not block the user's next hold until expiry; `Release` leaves the owner markers alone.
- Update the package comment and the `Hooks.BeforeCommit` comment.

- [ ] **Step 1: Write failing gate tests** (`gate_test.go`, real Redis): restore from `RESERVING` gives state `HELD`, the original `expiresAt`, seat/record/user key TTLs no larger than before `ToReserving` and within 2 s of it, `renewals` preserved, temporary fields gone, and `ToReserving` works again; wrong attempt returns `NOT_ATTEMPT` and changes nothing; `HELD` and `RESERVED` return `BAD_STATE`; stale generation refused; a lost seat key returns `HOLD_LOST`; a hold of 200 ms TTL restored after 300 ms returns `EXPIRED` and leaves no keys of this hold.
- [ ] **Step 2: Write failing reserve tests** (`reserve_test.go`; cases 1 to 3 are `TestTransientFailureKeepsHold`, the name RFC 0002 uses):
  1. Real lock timeout: another connection holds `show_state FOR UPDATE`, `TxTimeout=300ms`; `Reserve` returns `503 DB_UNAVAILABLE`, zero rows and zero outbox rows, seats still `HELD`; release the lock, retry with the same `bookingId` succeeds.
  2. Table over `BeforeCommit` returning `*reserve.Error{Status: 503}` with `DB_UNAVAILABLE` and `GENERATION_RECOVERING`: same assertions.
  3. A `Gate` wrapper that runs the real `ToReserving` and then returns an error: `503 REDIS_UNAVAILABLE`, hold back to `HELD`, retry succeeds.
  4. A wrapper whose own `ToReserving` first runs the real one (this plays the other attempt, which must happen inside the call: `Reserve` answers `RESERVE_IN_PROGRESS` earlier if the hold is already `RESERVING`), then returns an error with a different random `Result.Attempt`: the restore gets `NOT_ATTEMPT` and the `RESERVING` state is untouched.
  5. While a hold is kept, another user's `Hold` on the same seats still returns `SEAT_HELD`.
  6. Replay of a committed booking whose hold record was forced back to `HELD`: seat keys become owner markers with the reservation TTL, `holdrec` and `uhold` are gone, and the same user can take a new hold on other seats.
- [ ] **Step 3: Run to verify failure:** `make up`, `cd services/seat && go test -tags integration -p 1 -race ./internal/redisgate/ ./internal/reserve/` with the seat container stopped (as `make test-int` does).
- [ ] **Step 4: Implement.** The existing tests (`TestBeforeCommitFailureRollsBackAndFreesKeys`, `TestRetryWhileReservingIsInFlight`, the conflict and crash tests) must pass **without edits**: they cover the definitive and crash rows of the table.
- [ ] **Step 5: Verify** `make lint test test-int smoke`.
- [ ] **Step 6: Documents.** Mark RFC 0001 amendment 1 implemented (it already describes this design) and add its row to the section 11 matrix. Add RFC 0003 rows linking the new tests. In CLAUDE.md section 4, remove "not yet implemented" from the transient `ReserveSeats` failure bullet.
- [ ] **Step 7: Commit** `fix(seat): keep the hold when ReserveSeats fails transiently before commit`.

---

### Task A4: Open the booking payload schemas and add Java payload validation

**Files:**
- Modify: `libs/events/schema/payloads/booking.{booking-confirmed,booking-failed,payment-resolved,payment-unknown}.v1.json`, `libs/events` payload tests, `services/seat/internal/inbox/booking_consumer_test.go`, `booking_consumer.go` (comment only)
- Create: `libs/events/fixtures/payloads/valid/{BookingConfirmed,BookingFailed,PaymentResolved,PaymentUnknown}.extended.json`, `libs/events/java/src/main/java/dev/seatflow/events/PayloadValidator.java`, `PayloadValidatorTest.java`

**Interfaces:**
- Each of the four schemas: `"additionalProperties": true`; add `"cardNumber": false, "pan": false, "cvv": false, "cvc": false` under `properties`. `required` and `bookingId`/`showId` constraints unchanged; `$id` and version stay v1.
- Java: `PayloadValidator.validate(String eventType, JsonNode payload)` returns a list of errors; an unregistered type is an error. Registry lists the same event types and files as `payloadSchemaFiles` in `libs/events/payload.go`.
- Rollout order: consumers (Seat) are rebuilt before any producer sends new fields.
- Fields added by Part B are added to these files as optional properties; no payload field may carry card or other PII.

- [ ] **Step 1: Write failing tests.** The `extended` fixtures (`bookingId` plus an extra non-sensitive field) are valid in Go and Java; the existing `*.extra-field.json` (they carry `cardNumber`) and other invalid fixtures stay invalid, unchanged. Java: every file in `fixtures/payloads/valid` passes and every file in `invalid` fails, and a test reads the Go registry file and asserts both registries list the same types. Seat booking consumer: an event with an extra field is processed and sets or clears the flag.
- [ ] **Step 2: Run to verify failure:** `cd libs/events && go test ./...`; `mvn -B -f libs/events/java/pom.xml test`.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Verify** `make test schema-compat BASE=HEAD` (must report `ok` for all four), `make test-int`.
- [ ] **Step 5: Commit** `feat(events): open booking payload schemas, validate payloads in Java`.

---

### Task A5: Maven reactor and `libs/platform/java` (web, security, outbox, inbox)

**Files:**
- Create: `pom.xml` (root), `libs/platform/java/pom.xml`, sources and tests under `src/{main,test}/java/dev/seatflow/platform/{web,security,outbox,inbox}`, `src/test/resources/db/messaging.sql`
- Modify: `Makefile` (`test-java` runs `mvn -B -q test` at the root; `test-int` also runs `mvn -B verify`), `.gitattributes` if needed, `CLAUDE.md` sections 6, 7

**Interfaces:**
- Root POM: parent `spring-boot-starter-parent` 4.1.x (latest patch, recorded), Java release 21, modules `libs/events/java`, `libs/platform/java` (services added in A6). `libs/events/java` stays parentless and still builds alone. Check artifact names against the resolved BOM (Boot 4 renamed several starters).
- Dependencies and reasons: `webmvc` (HTTP), `security-oauth2-resource-server` (JWT validation by a maintained library), `jdbc` (outbox and inbox need explicit SQL and `SKIP LOCKED`), `kafka` (relay and consumers), `actuator` (health), Testcontainers (real Postgres and Kafka).
- Jackson: Boot 4 uses Jackson 3 for HTTP; `seatflow-events` uses Jackson 2. They coexist; convert at the boundary by serialised string, never by sharing node types.
- `web.CorrelationFilter`: same rules as `libs/platform/httpx` (accept `X-Correlation-Id` of 1-128 `[A-Za-z0-9._-]`, else new UUID; W3C `traceparent` or new 32-hex trace id; both in MDC as `correlationId`/`traceId`; echo the header; clear MDC after). One log line per request: method, route pattern, status, duration. Error body `{code, message}` for 400/401/403/404/500; 500 never exposes exception text.
- `security.ResourceServerAutoConfiguration`: properties `seatflow.security.{issuer,jwks-url,audience}`; RS256/ES256 only; validates issuer, audience, expiry; `realm_access.roles` to `ROLE_*`. Default rules: health permitted; `/internal/**` requires `ROLE_service`; everything else authenticated. A service may add narrower rules, never a wider default, with **one explicit exemption**: a service may register a single exact method and path that carries its own request authentication. Only Payment uses it, for `POST /v1/provider/webhooks` (HMAC signature, no JWT; RFC 0002 sections 9.7 and 11). The exemption is rejected at startup without a registered signature filter. Internal rules can also require the caller's `azp`.
- `security.ServiceTokenProvider.token()`: client-credentials grant, cached until 30 s before expiry, single flight, connect and read timeouts, secret never logged.
- `outbox.OutboxWriter.add(EventDraft draft, String topic, String key)`: `Propagation.MANDATORY`; validates payload and envelope before taking the `aggregate_seq` lock; assigns `aggregateSeq` per `(producer, aggregateId)` exactly like `services/seat/internal/outbox`; fills `correlationId`/`traceId` from MDC and `causationId` from the draft.
- `outbox.OutboxRelay`: `FOR UPDATE SKIP LOCKED` batches of 200, producer `acks=all` with idempotence, marks only acked rows, backoff with jitter, stops cleanly on shutdown. Header `eventId`.
- `inbox.InboxGuard.once(String consumer, UUID eventId, Runnable change)`: one transaction with the `processed_event` insert; returns false for a duplicate. Kafka listener error handler (RFC 0002 section 10): **transient errors (database, broker, lock, timeout) are retried without limit**, backoff capped at 30 s, offset not committed, stall alerted. Only invalid messages (envelope, schema, unknown version: no retries) and errors the handler marks impossible (3 attempts) go to `<group>.dlq` with the original bytes, then commit.
- `messaging.sql` (copied by each service as `V1__messaging.sql`): `outbox`, `aggregate_seq`, `processed_event(consumer, event_id)` with the columns of the Seat tables and the partial index on unpublished rows.

- [ ] **Step 1: Write failing tests.** Web: header generation, preservation and rejection of an unsafe value; MDC cleared between requests; JSON log line has `traceId`, `correlationId` and no `Authorization` value; 500 body is generic. Security (local JWKS server with a generated key): valid token; table of rejections (expired, wrong audience, wrong issuer, unsigned, HS256 with the public key, unknown `kid`); customer on `/internal/**` is 403, service is allowed; wrong `azp` is 403; the exempt webhook path accepts no token only with a valid signature, and every other path still needs one. Token provider (`ServiceTokenIT`, RFC 0002 F25): cache, refresh before expiry, one request under 20 concurrent callers; token endpoint down: a still valid cached token is returned, without one the call fails retryably and succeeds after recovery. Outbox IT: rollback leaves no row and no sequence gap; concurrent writers of one aggregate get gapless increasing sequences; `add` outside a transaction fails; invalid payload writes nothing. `OutboxRelayIT` (real Kafka): `crashBeforePublish` (RFC 0002 X10: row committed, relay never ran, a new relay publishes it); delivery with key and header; failure between ack and mark redelivers the same `eventId`; two relays never publish one row concurrently. `InboxIT`: duplicate runs once; failing change rolls back the inbox row; poison message lands on the DLQ with its `eventId`; a failure that lasts longer than any retry count (database stopped) never dead-letters and is processed after recovery.
- [ ] **Step 2: Run to verify failure:** `mvn -B verify`.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Verify** `mvn -B verify`, `make lint test`.
- [ ] **Step 5: Commit** `feat(platform-java): correlation, JWT validation, service tokens, outbox and inbox`.

---

### Task A6: Booking, Payment, Notification skeletons, Dockerfiles, Compose wiring, smoke checks

**Files:**
- Create: for each of `services/{booking,payment,notification}`: `pom.xml`, `src/main/java/dev/seatflow/<svc>/<Svc>Application.java`, `src/main/resources/application.yml`, `src/main/resources/db/migration/V1__messaging.sql`, `src/test/java/.../<Svc>ApplicationIT.java`, `Dockerfile`; `tools/checks/{booking,payment,notification}.sh`
- Modify: `pom.xml` (modules), `deploy/compose/docker-compose.yml`, `deploy/compose/.env.example`, `deploy/compose/kafka/create-topics.sh`, `tools/lib.sh` (URLs), `Makefile` (`smoke`, `test-int` stop list, `lint`), `README.md`, `CLAUDE.md` sections 2, 7

**Interfaces:**
- Config per service: `<SVC>_DB_URL` (app role), `<SVC>_MIGRATE_DB_URL` with owner credentials (Flyway, `default-schema=<svc>`), `KEYCLOAK_ISSUER`, `KEYCLOAK_JWKS_URL`, `KAFKA_BROKERS`; client id and secret from Task A8. Hikari `maximum-pool-size`: Booking 20, Payment 20, Notification 5; raise the SeatFlow Postgres `mem_limit` from 512 MB to 768 MB (RFC 0002 section 14.2). `server.shutdown=graceful`. JSON logs (`logging.structured.format.console`) with a `service` field. Actuator exposes health only; readiness depends on Postgres, **not** on Kafka, Keycloak or the Ledger.
- Compose: profile `core`; `depends_on` healthy Postgres, Kafka, `kafka-init`, Keycloak; ports on `127.0.0.1`: `BOOKING_HOST_PORT` 8092, `PAYMENT_HOST_PORT` 8093, `NOTIFICATION_HOST_PORT` 8094; explicit `environment:` entries, never the whole `.env`; `mem_limit` per Global Constraints; `JAVA_TOOL_OPTIONS=-XX:MaxRAMPercentage=60 -XX:+UseSerialGC -Xss512k`; healthcheck `wget -qO- http://127.0.0.1:8080/actuator/health/readiness`.
- Dockerfiles: build context = repo root; build stage `maven:3.9-eclipse-temurin-21`, `mvn -B -pl services/<svc> -am package -DskipTests` (copy every module POM first for layer caching); run stage `eclipse-temurin:21-jre-alpine`, non-root; both images pinned by digest (`docker buildx imagetools inspect`).
- Topics added now: only DLQs of consumer groups that exist in Part A (none). Part B adds each DLQ with its consumer.
- No business endpoints, tables or consumers in this task.

- [ ] **Step 1: Write the smoke checks and ITs first.** Each check: readiness 200; no token on `/v1/probe` is 401; `customer1` token on `/v1/probe` is 404; `customer1` on `/internal/v1/probe` is 403; service token on it is 404; response echoes `X-Correlation-Id`; schema has `flyway_schema_history`, `outbox`, `processed_event`; `<svc>_app` cannot `CREATE TABLE` and cannot select from another service's schema. IT: context starts against Testcontainers Postgres with separate owner and app roles, migrations apply, a second start is a no-op. They fail: nothing exists.
- [ ] **Step 2: Implement** the modules, Dockerfiles and Compose services.
- [ ] **Step 3: Verify** `make reset && make up && make smoke && make test && make test-int && make lint`. Record `docker stats --no-stream` totals in the README; if `core` exceeds 6 GB, stop and report.
- [ ] **Step 4: Documents** (CLAUDE.md sections 2 and 7: services, ports, variables).
- [ ] **Step 5: Commit** `feat(deploy): booking, payment and notification service skeletons`.

---

### Task A7: CI for the Java services

**Files:**
- Modify: `.github/workflows/ci.yml`, `CLAUDE.md` section 14
- Create: `dependency-check-suppressions.xml` only if a finding needs a written, dated reason

**Interfaces:**
- `java` job: `mvn -B verify` at the root (unit and Testcontainers ITs), Maven cache, uploads surefire and failsafe reports on failure.
- `scan-images` matrix: add `booking`, `payment`, `notification`.
- New `dependency-check` job (CLAUDE.md section 11): `org.owasp:dependency-check-maven`, fails at CVSS >= 7, uses the `NVD_API_KEY` repository secret and caches the NVD database. Without the secret it prints a clear warning and is reported as skipped, never as passed.
- `ledger` job: `mvn -B -f services/ledger/pom.xml verify` and `bash services/ledger/check-no-literal-secrets.sh`, only when `services/ledger/**` changed (and on `main`). CI has no literal list, so only the pattern layer runs there and the log says so.
- `compose-smoke`: runs the new smoke checks through `make smoke`; raise `timeout-minutes` to what a measured run needs.

- [ ] **Step 1: Edit the workflow.**
- [ ] **Step 2: Verify** with actionlint (`MSYS_NO_PATHCONV=1 docker run --rm -v "$(pwd):/repo" -w /repo rhysd/actionlint:latest`) and by running each job's commands locally, including the Trivy filesystem scan. Report findings; do not suppress them to get green.
- [ ] **Step 3: Commit** `ci: build, test and scan the Java services and the Ledger`.

---

### Task A8: Keycloak realm changes

**Files:**
- Modify: `deploy/compose/keycloak/realm/seatflow-realm.json`, `deploy/compose/docker-compose.yml` (keycloak and service environment), `deploy/compose/.env.example`, `Makefile` (`env` appends missing secrets), `tools/checks/keycloak.sh`, `README.md`

**Interfaces:**
- Confidential clients `seatflow-booking`, `seatflow-payment`, `seatflow-notification`: service accounts only (no standard flow, no password grant), audience mapper `seatflow-api`, service account with realm role `service`, secrets `${BOOKING_CLIENT_SECRET}`, `${PAYMENT_CLIENT_SECRET}`, `${NOTIFICATION_CLIENT_SECRET}` (same `${ENV}` substitution as `seatflow-svc`).
- No new realm role.
- Customer access tokens carry `sub`, `email` and `name`.
- Realm import runs only on a fresh volume: existing developers must `make reset` (state this in the README and the commit message).

- [ ] **Step 1: Extend `keycloak.sh` first** (fails): each new client gets a token with role `service`, audience `seatflow-api` and its own `azp`; password grant on those clients is refused; `customer1` has `email` and `name`; `customer1` lacks `support`, `admin` and `service`; `support1` lacks `admin`.
- [ ] **Step 2: Implement.**
- [ ] **Step 3: Verify** `make reset && make up && make smoke`.
- [ ] **Step 4: Commit** `feat(keycloak): per-service clients for booking, payment and notification (run make reset)`.

---

# Part B: index (detailed in `2026-12-07-booking-payment-ledger-part-b.md`)

The Part B plan gives files, interfaces, test-first steps and commit messages; implement from it, not from this table. Its "Task order" table maps its tasks to the rows below. Rows are in build order. B3 and B16 were removed by D19 (wallet, Ledger admin view). The last column records what each row depended on when it was outlined.

| # | Task | Content | Must settle first |
|---|---|---|---|
| B1 | Contracts | All new booking, payment and admin-action payload schemas and fixtures (including `PaymentMismatched`), topics and DLQs, shared Ledger API and webhook fixtures (D8); `ledger.events` is not created | event catalog |
| B2 | Ledger merchant payments API | API-key authentication and rotation; create, status, `resolve`, refund, `retry-void`, reports API; replay before validation, row-lock fencing; INR and merchant accounts; booking and correlation metadata; refund cap under row lock; reversal cannot bypass the cap; explicit Flyway numbers | RFC 9.1-9.5 |
| B4 | Card gateway in gateway-simulator | Public tokenize route only (CORS allow-list, rate limit), single-use tokens, authorize, capture, void, refund, key resolve, attempt-numbered keys, failure scenarios (decline, timeout, unknown), no-PAN-in-logs test (D4); voids tracked with retry and escalation | I2 |
| B5 | Ledger signed webhooks | Signature, timestamp and replay window, retries with backoff, dead letter and redelivery | webhook contract |
| B6 | Ledger Compose profile | Own profile and network, no shared databases or queues; `make up-ledger`; `tools/checks/ledger.sh`; memory measurement | I9, topology |
| B15 | **Gate (D11):** provider failure tests | RFC 0002 section 9.0 list, `make -C services/ledger failure-test`. Must pass before B7 or anything else integrates SeatFlow with the Ledger | B2-B6 |
| B7 | Payment service | Schema, payment and refund state machines, booking tombstone, card charge, mismatch refunds (D15), rejected refunds, admin retries, webhook receiver with inbox, status-query sweep, republish through the outbox, refund policy store, refunds to the card | I1, I2, I3 |
| B8 | Booking core | Schema, exhaustive state x event matrix with explicit no-op rows, CreateBooking (idempotent per user), price and policy snapshot (cache under 24 h, D18), pricing port (fixture until Catalog) | I3 |
| B11 | Tickets | Ticket table and issuance (before B9, which issues them), signing keys | I9 |
| B9 | Checkout saga | Seat client with the retry table (including D7), saga leases and sweeps, `PaymentUnknown` emitted ahead of `reserved_until`, ConfirmSeats, compensation, `STALE_OWNERSHIP` as an alert never a success | I1, I4, I5, I6 |
| B10 | Cancellation | Quote and cancel decision, slab calculator (D1), "save, then free" release (D9), compensation, refund obligation sweep | I7 |
| B12 | Notification | Ticket QR and notices via MailHog (added to Compose), inbox, resend safety | notification context contract |
| B13 | Reconciliation, end-to-end, failure matrix | Every `CONFIRMED` booking has seat rows and a Ledger payment; refunds within cap; E2E booking and cancel; extend `tools/reconcile`; RFC 0003 rows linked | failure matrix |
| B14 | Final documentation and verification | CLAUDE.md sections 2, 4, 6, 7, 12 brought up to what was built; rerun Ledger tests and the provider failure tests; checkout load run with results | all of the above |

---

## Open items

No owner question is open (RFC 0002 section 17).

1. **`NVD_API_KEY`** repository secret is needed for Task A7's dependency-check job; the owner creates it.
2. **Ledger baseline:** it was not green (`docs/ledger/baseline-verification.md`). RFC 0002 section 9.0 asks for each failure to be fixed or waived; no waiver by the owner is recorded.
3. **Do not push `main`** before Task A2c (D12) and then Task A2b or its dated D13 scan exception (CI `scan` job); then push only `main`.

## Self-review

- **Coverage of Part A:** Ledger prune and credentials (A2), Boot 4.1 (A2b), history (A2c), Ledger baseline build, tests and chaos (A1), D7 (A3), booking schema opening (A4), Java scaffolding with Flyway, outbox/inbox, JWT and correlation id (A5, A6), Dockerfiles, Compose and smoke checks (A6), Java CI (A7), Keycloak (A8).
- **Decisions D1-D21:** D1 in Global Constraints and B10; D4 in B4; D7 in A3; D8 in A4 and B1; D9 in B10; D10 in A2; D11 in A1 and B15; D12 in A2c; D13 in A2b; D15 in B7; D18 in B8. D19 to D21 are scope cuts; D19 and D20 remove D2, D3, D6, D14, D16, D17 and the admin view of D10. Ledger-as-provider rulings in Architecture, B2, B4-B7.
- **Not yet verified by execution:** the Ledger builds and tests; Boot 4.1 starter names; image digests.
