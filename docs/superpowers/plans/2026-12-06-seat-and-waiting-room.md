# Seat Service and Waiting Room Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Build the Go hot path: a Seat Service (atomic Redis holds, generation fencing, durable Postgres reservations, confirm/release, expiry, show-change handling, live seat feed, outbox events) and a Waiting Room (queue and signed admission leases), then prove it with an early k6 contention test and an invariant check.

**Architecture:** Redis is a front gate that sheds contention (one atomic Lua script per operation); Postgres `seat_booking` is the only source of truth. `ReserveSeats` is a two-stage handoff (Redis `HELD -> RESERVING`, Postgres transaction with `FOR SHARE` on the generation and `show_state` rows, Redis `RESERVED`). A durable `redis_generation` row fences against Redis restarts. Events leave through a transactional outbox relayed to Kafka. Shared plumbing (JSON logs, correlation IDs, JWT/JWKS validation, admission tokens) lives in one small Go library used by both services.

**Tech Stack:** Go 1.23 (toolchain installed is 1.27; `go.mod` keeps `go 1.23`), `jackc/pgx/v5`, `redis/go-redis/v9`, `twmb/franz-go` (Kafka), `coder/websocket`, `golang-jwt/jwt/v5`, `google/uuid`, Redis Lua scripts, Postgres 16, Kafka KRaft, k6.

**Spec:** `docs/superpowers/specs/2026-12-06-booking-engine-design.md` (revision 3), sections 4.1, 4.2, 4.5, 6, 7, 8.3, 11. Accepted design RFC: `docs/rfcs/0001-seat-ownership-and-concurrency.md` (this plan implements it; where they differ, the RFC and spec win). Project rules: `CLAUDE.md`.

## Global Constraints

- Postgres is the final authority on seats. `seat_booking` primary key `(show_id, seat_id)` covers `PENDING_PAYMENT` and `CONFIRMED`. Every release/confirm is conditional on `booking_id` AND `ownership_version`; **no unconditional delete or update of `seat_booking` anywhere**.
- Holds: one Lua script per operation, validate everything first, then write; max 6 seats per hold; one active hold per user per show; `holdId` is a random UUID; hold TTL 5 minutes; on conflict return the exact failing seat IDs.
- Fencing token is `(generation, counter)`. Any Redis `run_id` mismatch bumps `generation` under a Postgres advisory lock; until it finishes every replica fails closed for holds (HTTP 503). Redis down means holds fail closed; **no Postgres fallback that skips the lock**.
- `ReserveSeats` inserts `PENDING_PAYMENT` rows before payment can start; `ConfirmSeats` is idempotent and writes `SeatsConfirmed` to the outbox in the same transaction.
- Every event goes through the transactional outbox; never publish to Kafka from a request handler. Every consumer writes a `processed_event` row (dedupe on `eventId`) in the same transaction as its business change.
- Event envelope fields are exactly: `eventId, type, version, producer, occurredAt, aggregateId, aggregateSeq, actor{id,role}, correlationId, causationId, traceId, payload`. Seat events use topic `seat.events` keyed by `showId`; the Seat Service consumes `catalog.events` and `booking.events`.
- Services re-validate JWTs themselves (Keycloak OIDC, audience `seatflow-api`, roles `customer`/`admin`/`support`). Hot shows require a valid admission token bound to the JWT user and show.
- Responses: `409 SEAT_ALREADY_HELD` (carries failing seat IDs), `429 TOO_MANY_REQUESTS`, `503 SEAT_SERVICE_OVERLOADED` (also generation recovery / Redis down).
- Timeouts on every outbound call; retries only on idempotent calls with exponential backoff and jitter; graceful shutdown drains in-flight work.
- Structured JSON logs only, always with `traceId` and `correlationId`; no `fmt.Println`; no card data anywhere.
- Redis scripts live in versioned `.lua` files with unit tests (`embed`); never inline Lua strings in Go.
- Concurrency and consistency tests run against real Redis and Postgres (the Compose stack from `make up`); never mock the thing being verified. Tests are table-driven and run with `-race` (use `RACE=` only if a C compiler is missing).
- Each service module: separate Go module, DB access only through its own role (`seat_app`, `seat_owner`); migrations run as `seat_owner`, are forward-only, backward-compatible, and applied migrations are never edited.
- No new dependency without the reason stated in the task that adds it. Prefer the standard library.
- Never commit secrets. Dev placeholders only in `.env.example`. Generated dev keys go to the gitignored `.env`.
- Memory: `core` profile budget stays under about 3.5 GB; each new container gets `mem_limit` (Seat 256m, Waiting Room 128m).
- Commit trailer on every commit: `Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>`. Run commands from Git Bash with Go and make on PATH.

## Rulings made while planning (change only with the user)

1. **Hash-tagged keys per show** `{showId}` for all per-show Redis keys (RFC decision 1). The generation key `sf:gen` is global, so Redis Cluster is not supported; the RFC lists cluster operation as a non-goal.
2. **Seat layout source:** Catalog does not exist yet. Seat keeps `show_layout(show_id, layout_version, seat_ids)` and `show_state`, filled by (a) a `catalog.events` consumer implementing the contract in Task 6 and (b) a dev-only seed command. Catalog (sub-project 5) later produces the same events.
3. **Service-to-service auth:** internal endpoints (`ReserveSeats`, `ConfirmSeats`, `ReleaseSeats`) require a JWT with realm role `service` from a Keycloak client-credentials client `seatflow-svc` (added in Task 2).
4. **Integration tests use the Compose stack**, not Testcontainers (saves memory and time on 16 GB; the stack is the thing under test). New target `make test-int`.
5. **Load-test identities:** a test-only token minter signs 10,000 JWTs and admission tokens with a throwaway key; Seat runs with a loadtest Compose override that trusts that JWKS. Production code paths are unchanged.

## File Structure

```
go.mod files:  libs/platform/go.mod  services/seat/go.mod  services/waiting-room/go.mod
               (module paths seatflow/libs/platform, seatflow/services/seat, seatflow/services/waiting-room;
                replace directives point at ../../libs/...; no go.work)
libs/platform/
  logx/        JSON slog handler injecting traceId/correlationId from context
  httpx/       correlation-ID, recover, request-logging middleware; error JSON helper
  authn/       JWKS-cached JWT verification, role checks, user from context
  admission/   Ed25519 admission-token Sign/Verify
  envx/        envelope builder using libs/events (Go binding)
services/seat/
  cmd/seat/main.go                     server wiring, graceful shutdown
  cmd/seat-cli/main.go                 dev-only: seed-show
  internal/config/  internal/db/       env config; pgx pool + migration runner
  migrations/0001_init.sql ...         seat_owner migrations (embedded)
  internal/redisgate/                  Gate + scripts/*.lua (embedded) + tests
  internal/generation/                 run_id check, advisory-lock bump, fail-closed gate
  internal/layout/                     show_layout/show_state store, Redis layout loader
  internal/hold/                       Hold/Renew/Release service + HTTP handlers
  internal/reserve/                    ReserveSeats/ConfirmSeats/ReleaseSeats, recovery worker, expiry sweeper
  internal/outbox/                     outbox writer + Kafka relay
  internal/inbox/                      processed_event helper, catalog/booking consumers
  internal/feed/                       snapshot + WebSocket + Redis pub/sub
services/waiting-room/
  cmd/waiting-room/main.go
  internal/queue/  internal/admit/  internal/api/
libs/events/schema/payloads/           seat.* and catalog.show.* payload schemas + fixtures
loadtest/                              k6 scripts, token minter, invariants.sql, results/
tools/reconcile/                       Go reconciliation (seat part)
deploy/compose/docker-compose.yml      + seat, waiting-room (profile core), docker-compose.loadtest.yml
docs/rfcs/0003-failure-and-recovery.md started here
```

---

### Task 1: Platform library (logging, correlation, HTTP middleware) and multi-module build

**Files:**
- Create: `libs/platform/go.mod`, `libs/platform/logx/logx.go`, `logx_test.go`, `libs/platform/httpx/httpx.go`, `httpx_test.go`, `libs/platform/envx/envx.go`, `envx_test.go`
- Modify: `Makefile` (`test-go`, `lint`, new `test-int`), `.github/workflows/ci.yml` (go job loops over modules), `CLAUDE.md` sections 6-7

**Interfaces:**
- Produces: `logx.New(service string) *slog.Logger` (JSON to stdout); `logx.With(ctx, traceID, correlationID) context.Context`; `logx.FromContext(ctx) *slog.Logger` (always carries `traceId`, `correlationId`, `service`).
- Produces: `httpx.Middleware(log *slog.Logger) func(http.Handler) http.Handler` — reads `X-Correlation-Id` and W3C `traceparent` (generates UUID / 16-byte hex when absent), stores them in context, echoes `X-Correlation-Id` on the response, recovers panics to a JSON 500, logs one line per request (method, path template, status, duration ms; never headers or bodies). `httpx.WriteError(w, status int, code, message string, extra map[string]any)`; `httpx.CorrelationFrom(ctx) (trace, corr string)`.
- Produces: `envx.New(producer, typ string, aggregateID string, seq int64, actor Actor, ctx context.Context, payload any) (events.Envelope, error)` building and validating an envelope with the Go binding from `seatflow/libs/events`.

- [ ] **Step 1: Write failing tests.** `logx`: a log line written with a context from `logx.With` contains `traceId`, `correlationId`, `service` keys and is valid JSON. `httpx`: missing headers get generated IDs echoed back; supplied `X-Correlation-Id` is preserved; a handler that panics returns 500 JSON `{"code":"INTERNAL"}` and the process survives; the log line contains no `Authorization` value. `envx`: output validates against `libs/events` schema; unknown actor role fails.
- [ ] **Step 2: Run to verify failure.** `cd libs/platform && go test ./...` fails (packages missing).
- [ ] **Step 3: Implement** the three packages (stdlib `log/slog`, `net/http`, `crypto/rand`; `envx` imports `seatflow/libs/events` via `replace seatflow/libs/events => ../events`).
- [ ] **Step 4: Wire the build for several Go modules.** Makefile: `GO_MODULES := libs/events libs/platform services/seat services/waiting-room` (modules that do not exist yet are skipped with `test -f $$m/go.mod`); `test-go` and `lint` loop over them with `cd $$m && go test $(RACE) ./...` / `go vet ./... && test -z "$$(gofmt -l .)"`. Add `test-int: ## integration tests against the running stack` that runs `go test -tags integration $(RACE) ./...` in each module (stack must be up). Update the CI `go` job with a matrix over the same module list (unit tests only; integration runs in `compose-smoke`, Task 13).
- [ ] **Step 5: Verify.** `make test` and `make lint` pass; CI YAML passes actionlint (`docker run --rm -v "<path>:/repo" -w /repo rhysd/actionlint:latest`, with `MSYS_NO_PATHCONV=1`).
- [ ] **Step 6: Update CLAUDE.md** sections 6 (layout: `libs/platform`) and 7 (`test-int` now exists). Commit: `feat(platform): logging, correlation middleware, envelope builder; multi-module build`.

---

### Task 2: Authentication (JWKS JWT), service identity, admission tokens

**Files:**
- Create: `libs/platform/authn/authn.go`, `authn_test.go`, `libs/platform/admission/admission.go`, `admission_test.go`, `tools/devkeys/main.go`
- Modify: `deploy/compose/keycloak/realm/seatflow-realm.json`, `tools/checks/keycloak.sh`, `Makefile` (`env` target), `deploy/compose/.env.example`

**Interfaces:**
- Produces: `authn.New(cfg Config) (*Verifier, error)` where `Config{Issuer, JWKSURL, Audience string; JWKSRefresh time.Duration; HTTPClient *http.Client}`; `(*Verifier).Middleware(roles ...string) func(http.Handler) http.Handler` (401 on missing/invalid/expired/wrong-audience/wrong-issuer, 403 on role mismatch; `alg=none` and HS* rejected; only RS256/ES256); `authn.UserFrom(ctx) (User, bool)` with `User{ID string; Roles []string}` (ID = JWT `sub`).
- Produces: `admission.Sign(priv ed25519.PrivateKey, c Claims) (string, error)` and `admission.Verify(pub ed25519.PublicKey, token string, now time.Time) (Claims, error)` with `Claims{UserID, ShowID, JTI string; IssuedAt, ExpiresAt time.Time}`, audience fixed to `seat-service`; errors are sentinel values (`ErrExpired`, `ErrBadSignature`, `ErrAudience`).
- Dependency reason: `golang-jwt/jwt/v5` for JOSE parsing correctness (hand-rolled JWT verification is a known foot-gun). Admission tokens use the standard library only (`crypto/ed25519`, compact `base64url(payload).base64url(sig)`).

- [ ] **Step 1: Write failing tests.** authn (httptest JWKS server with a generated RSA key): valid token passes and user is in context; table of rejections (expired, wrong `aud`, wrong `iss`, unsigned, HS256 signed with the public key as secret, unknown `kid` triggers one JWKS refresh then 401, malformed header). Role middleware: `customer` token on an `admin` route -> 403. admission: round trip; tampered payload; expired; wrong audience; token for another user/show is cryptographically valid but the *caller* (Task 7) compares user and show, so `Verify` returns them.
- [ ] **Step 2: Run to verify failure**, **Step 3: implement**, **Step 4: pass.** `cd libs/platform && go test -race ./...`.
- [ ] **Step 5: Dev keys.** `tools/devkeys` (Go, stdlib) prints `ADMISSION_PRIVATE_KEY_B64=` / `ADMISSION_PUBLIC_KEY_B64=` lines. `make env` appends them to `deploy/compose/.env` only if absent (never to `.env.example`). `.env.example` gets commented `# ADMISSION_*` lines explaining they are generated.
- [ ] **Step 6: Keycloak service client.** Add a confidential client `seatflow-svc` (`serviceAccountsEnabled: true`, standard flow off), realm role `service` granted to its service account, audience mapper for `seatflow-api`. The client secret must not be committed: first check that Keycloak 26 realm import substitutes `${ENV}` in `"secret"` and pass `SVC_CLIENT_SECRET` (placeholder `change-me-dev-only-svc-secret` in `.env.example`, forwarded through compose `environment`). If substitution is not supported, ruling: generate the secret at `make up` time via the admin API in `tools/keycloak/seed-dev-users.sh` and write it to `.env`. Record which path was used in the commit message.
- [ ] **Step 7: Extend `tools/checks/keycloak.sh`:** fetch a client-credentials token for `seatflow-svc`, assert role `service` and audience `seatflow-api`; assert a `customer1` token does NOT carry `service`.
- [ ] **Step 8: Verify** `make reset && make up && make smoke && make test` pass. Commit: `feat(platform): JWT verification, admission tokens, service client`.

---

### Task 3: Seat module skeleton, migrations, DB test harness

**Files:**
- Create: `services/seat/go.mod`, `internal/config/config.go`, `internal/db/db.go`, `internal/db/migrate.go`, `internal/db/migrate_test.go`, `internal/db/dbtest/dbtest.go`, `migrations/0001_init.sql`
- Modify: `deploy/compose/docker-compose.yml` is NOT touched yet (Task 13)

**Interfaces:**
- Produces: `config.Load() (Config, error)` from env (`SEAT_DB_URL` for app role, `SEAT_MIGRATE_DB_URL` for owner role, `REDIS_ADDR`, `REDIS_PASSWORD`, `KAFKA_BROKERS`, `KEYCLOAK_ISSUER`, `KEYCLOAK_JWKS_URL`, `ADMISSION_PUBLIC_KEY_B64`, `LISTEN_ADDR`, tunables with defaults: `HOLD_TTL=5m`, `RESERVE_BASE=10m`, `RESERVE_HARD_CAP=15m`, `RESERVING_TTL=10s`, `MAX_SEATS=6`).
- Produces: `db.Open(ctx, url) (*pgxpool.Pool, error)`; `db.Migrate(ctx, ownerURL string) error` (embedded `migrations/*.sql`, `schema_migrations(version)` table in the `seat` schema, each file applied in one transaction, lexical order, skips applied, refuses if an applied file's checksum changed).
- Produces (test helper): `dbtest.Pool(t) *pgxpool.Pool` that migrates, connects as `seat_app`, and truncates all seat tables at test start (tests in one package run serially: `t.Setenv` guard, `-p 1` documented).
- Dependency reason: `jackc/pgx/v5` (the de-facto Go Postgres driver with pooling, advisory locks, and `FOR UPDATE SKIP LOCKED` support).

`0001_init.sql` (tables in schema `seat`, created by `seat_owner`; `seat_app` gets DML through the default privileges from the foundation):

```sql
CREATE TABLE redis_generation (
  id          boolean PRIMARY KEY DEFAULT true CHECK (id),   -- single row
  generation  bigint  NOT NULL,
  run_id      text    NOT NULL,
  updated_at  timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE show_state (
  show_id       text PRIMARY KEY,
  show_version  bigint NOT NULL,
  status        text   NOT NULL CHECK (status IN ('OPEN','CLOSED','CANCELLED')),
  hot           boolean NOT NULL DEFAULT false,
  feed_version  bigint NOT NULL DEFAULT 0,
  updated_at    timestamptz NOT NULL DEFAULT now()
);
CREATE SEQUENCE ownership_seq;   -- source of ownership_version: unique, never reused
CREATE TABLE show_layout (
  show_id        text PRIMARY KEY REFERENCES show_state(show_id),
  layout_version bigint NOT NULL,
  seat_ids       text[] NOT NULL
);
CREATE TABLE seat_booking (
  show_id           text   NOT NULL,
  seat_id           text   NOT NULL,
  booking_id        text   NOT NULL,
  ownership_version bigint NOT NULL,
  status            text   NOT NULL CHECK (status IN ('PENDING_PAYMENT','CONFIRMED')),
  reserved_until    timestamptz NOT NULL,
  PRIMARY KEY (show_id, seat_id)
);
CREATE INDEX seat_booking_booking_idx ON seat_booking (booking_id);
CREATE INDEX seat_booking_expiry_idx  ON seat_booking (reserved_until) WHERE status = 'PENDING_PAYMENT';
CREATE TABLE seat_hold_history (
  id                bigserial PRIMARY KEY,
  show_id           text NOT NULL,
  seat_id           text NOT NULL,
  booking_id        text NOT NULL,
  ownership_version bigint NOT NULL,
  transition        text NOT NULL,   -- RESERVED, CONFIRMED, RELEASED, EXPIRED
  reason            text,
  at                timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE booking_hold_flag (        -- fed by booking.events (PAYMENT_UNKNOWN); sweeper skips these
  booking_id  text PRIMARY KEY,
  payment_unknown boolean NOT NULL,
  updated_at  timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE processed_event (
  event_id uuid PRIMARY KEY,
  consumer text NOT NULL,
  at       timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE outbox (
  id            bigserial PRIMARY KEY,
  event_id      uuid NOT NULL UNIQUE,
  topic         text NOT NULL,
  key           text NOT NULL,
  aggregate_id  text NOT NULL,
  aggregate_seq bigint NOT NULL,
  body          jsonb NOT NULL,
  created_at    timestamptz NOT NULL DEFAULT now(),
  published_at  timestamptz
);
CREATE INDEX outbox_unpublished_idx ON outbox (id) WHERE published_at IS NULL;
```

- [ ] **Step 1: Write failing tests (integration tag).** `migrate_test.go` (`//go:build integration`): migrations apply on an empty schema; running twice is a no-op; editing an applied file's content (simulated via a test migration source) is refused with a clear error; `seat_app` cannot `CREATE TABLE`; the primary key rejects a second `(show_id, seat_id)` row.
- [ ] **Step 2: Run** `cd services/seat && go test -tags integration ./internal/db/...` — fails. **Step 3: implement.** **Step 4: pass** with the stack up.
- [ ] **Step 5: Commit** `feat(seat): module, config, migrations, db harness`.

---

### Task 4: Redis gate — Lua scripts and wrapper

**Files:**
- Create: `services/seat/internal/redisgate/gate.go`, `gate_test.go` (tag `integration`), `scripts/hold.lua`, `renew.lua`, `release.lua`, `to_reserving.lua`, `to_reserved.lua`, `abort_reserving.lua`
- Dependency reason: `redis/go-redis/v9` (official client; supports `redis.NewScript` with EVALSHA fallback).

**Key schema** (`S` = showId, hash-tagged so one show's keys share a slot):
`sf:gen` (global current generation, set only by the generation manager), `layout:{S}` (SET of seat IDs), `ctr:{S}` (counter), `hold:{S}:<seatId>` (JSON `{"h":holdId,"u":userId}` with TTL), `holdrec:{S}:<holdId>` (HASH: `userId, showVersion, seats, createdAt, expiresAt, generation, state, renewals`), `uhold:{S}:<userId>` (holdId, same TTL).

**Interfaces:**
- Produces: `redisgate.New(rdb *redis.Client) *Gate`; `type Result struct{ OK bool; Err string; FailedSeats []string; Counter int64 }`.
- `(*Gate).Hold(ctx, p HoldParams) (Result, error)` with `HoldParams{ShowID, UserID, HoldID string; SeatIDs []string; ShowVersion int64; Generation int64; TTL time.Duration; MaxSeats int; Now time.Time}`. Error codes in `Result.Err`: `STALE_GENERATION`, `LAYOUT_NOT_LOADED`, `CAP_EXCEEDED`, `DUPLICATE_SEAT`, `UNKNOWN_SEAT`, `ACTIVE_HOLD_EXISTS`, `SEAT_HELD` (with `FailedSeats`).
- `Renew(ctx, showID, userID, holdID string, gen int64, ttl time.Duration)`, `Release(ctx, showID, userID, holdID string, gen int64)`, `ToReserving(ctx, showID, userID, holdID string, gen int64, ttl time.Duration) (Result, error)`, `ToReserved(ctx, showID, userID, holdID string, gen int64, until time.Time)`, `AbortReserving(ctx, showID, userID, holdID string, gen int64)`.
- `(*Gate).LoadLayout(ctx, showID string, seatIDs []string) error`, `(*Gate).SeatStates(ctx, showID string, seatIDs []string) (map[string]string, error)` (one `MGET`, returns `FREE` or `HELD` per seat; the feed overlays Postgres state), `(*Gate).SetGeneration(ctx, gen int64) error`.
- Scripts return a JSON string decoded into `Result`.

`scripts/hold.lua` (complete):

```lua
-- KEYS[1]=sf:gen KEYS[2]=layout:{S} KEYS[3]=ctr:{S} KEYS[4]=uhold:{S}:<user> KEYS[5]=holdrec:{S}:<holdId>
-- KEYS[6..]=hold:{S}:<seat> (same order as ARGV seat ids)
-- ARGV[1]=expectedGen ARGV[2]=userId ARGV[3]=holdId ARGV[4]=ttlMs ARGV[5]=nowMs
-- ARGV[6]=maxSeats ARGV[7]=showVersion ARGV[8..]=seatIds
local function fail(code, seats)
  return cjson.encode({ok = false, err = code, seats = seats})
end
local gen = redis.call('GET', KEYS[1])
if (not gen) or gen ~= ARGV[1] then return fail('STALE_GENERATION') end
if redis.call('EXISTS', KEYS[2]) == 0 then return fail('LAYOUT_NOT_LOADED') end
local n = #ARGV - 7
if n < 1 or n > tonumber(ARGV[6]) then return fail('CAP_EXCEEDED') end
local seen = {}
for i = 1, n do
  local s = ARGV[7 + i]
  if seen[s] then return fail('DUPLICATE_SEAT') end
  seen[s] = true
  if redis.call('SISMEMBER', KEYS[2], s) == 0 then return fail('UNKNOWN_SEAT') end
end
if redis.call('EXISTS', KEYS[4]) == 1 then return fail('ACTIVE_HOLD_EXISTS') end
local failed = {}
for i = 1, n do
  if redis.call('EXISTS', KEYS[5 + i]) == 1 then failed[#failed + 1] = ARGV[7 + i] end
end
if #failed > 0 then return fail('SEAT_HELD', failed) end
-- all checks passed: write (no early return below this line)
local val = cjson.encode({h = ARGV[3], u = ARGV[2]})
local ttl = tonumber(ARGV[4])
for i = 1, n do redis.call('SET', KEYS[5 + i], val, 'PX', ttl) end
local ctr = redis.call('INCR', KEYS[3])
redis.call('HSET', KEYS[5], 'userId', ARGV[2], 'showVersion', ARGV[7], 'seats', table.concat(ARGV, ',', 8),
  'createdAt', ARGV[5], 'expiresAt', tostring(tonumber(ARGV[5]) + ttl), 'generation', ARGV[1],
  'state', 'HELD', 'renewals', '0')
redis.call('PEXPIRE', KEYS[5], ttl)
redis.call('SET', KEYS[4], ARGV[3], 'PX', ttl)
return cjson.encode({ok = true, counter = ctr})
```

The other scripts follow the same pattern (first `GET sf:gen` check; `holdrec` must exist, `userId` must match, `generation` must match; every seat key must still hold `{h=holdId}` before any state change): `renew.lua` (state `HELD`, `renewals == 0`, extend all keys, set `renewals=1`), `release.lua` (delete only seat keys whose value has this `holdId`, then `holdrec` and `uhold`), `to_reserving.lua` (`HELD -> RESERVING`, `PEXPIRE` all keys to `RESERVING_TTL`), `to_reserved.lua` (`RESERVING -> RESERVED`, `PEXPIRE` all keys to the reservation deadline), `abort_reserving.lua` (same cleanup as `release.lua`, allowed from `RESERVING`).

- [ ] **Step 1: Write failing tests** (`integration`; real Redis; each test uses a unique `showID` and `FLUSHDB`-free cleanup by key prefix). Table-driven cases for `Hold`: success returns a counter, sets all keys with the TTL, writes the record and `uhold`; each validation error (stale generation, missing `sf:gen`, layout not loaded, 0 seats, 7 seats, duplicate seat, unknown seat, user already holding); conflict returns exactly the failing seats and **writes nothing** (assert no new keys and counter unchanged); two different users, overlapping seat sets, 200 goroutines each: exactly one winner per seat and no partial holds (every winner's seats all belong to it). State machine: `Renew` once ok, second renew fails; `ToReserving` from `RESERVED` fails; `Release` with the wrong `holdId` deletes nothing; a seat key reassigned to another hold is never deleted by the old hold's `Release`.
- [ ] **Step 2: Run to verify failure**, **Step 3: implement** (`//go:embed scripts/*.lua`, one `redis.NewScript` per file, KEYS ordering as documented above), **Step 4: pass** with `-race`.
- [ ] **Step 5: Commit** `feat(seat): redis gate lua scripts with integration tests`.

---

### Task 5: Generation manager (fencing and fail-closed gate)

**Files:**
- Create: `services/seat/internal/generation/generation.go`, `generation_test.go` (`integration`)

**Interfaces:**
- Consumes: `redisgate.Gate`, `pgxpool.Pool`, `*redis.Client`.
- Produces: `generation.New(pool, rdb, gate, log, cfg) *Manager`; `(*Manager).Run(ctx)` (startup check, then every `GEN_CHECK_INTERVAL` default 2 s); `(*Manager).Current() (gen int64, ok bool)` — `ok` is false while recovery is in progress or Redis is unreachable (callers answer 503); `(*Manager).Ready() bool` for the readiness probe.

Algorithm (all in `Check(ctx)`): read Redis `INFO server` `run_id`; read the `redis_generation` row (insert `generation=1` when absent). If `run_id` equals the stored one and `sf:gen` in Redis equals the stored generation: ready. Otherwise mark not-ready, take `pg_advisory_lock(<fixed key>)`, re-read the row, and if still mismatched, in **one transaction** bump `generation = generation + 1` and store the new `run_id`; then `SET sf:gen <generation>` and clear the per-show layout keys marker so layouts are reloaded (Task 6), release the lock, mark ready. A replica that loses the lock race re-reads and simply adopts the new value. Any Redis error marks not-ready (fail closed).

- [ ] **Step 1: Write failing tests.** Fresh DB: first `Check` creates generation 1 and sets `sf:gen`. Simulated Redis restart (`DEBUG RELOAD` is not enough; use `FLUSHALL` plus a changed `run_id` check hook — `Manager` takes an injectable `RunIDFunc` defaulting to `INFO server`; tests pass a func returning a new value): generation increments exactly once even when 5 managers (separate instances, same DB) run `Check` concurrently; old-generation `Hold` then returns `STALE_GENERATION`; `Current` is `ok=false` while the advisory lock is held by the test's own connection; Redis unreachable (stopped via an invalid client address) -> `ok=false`, no panic.
- [ ] **Step 2-4: fail, implement, pass** (`-race`).
- [ ] **Step 5: Commit** `feat(seat): generation fencing with advisory-lock bump`.

---

### Task 6: Show layout, show state, catalog consumer, dev seed

**Files:**
- Create: `services/seat/internal/layout/layout.go`, `layout_test.go`, `internal/inbox/inbox.go`, `inbox_test.go`, `internal/inbox/catalog_consumer.go`, `catalog_consumer_test.go`, `cmd/seat-cli/main.go`, `libs/events/schema/payloads/catalog.show-upserted.v1.json`, `catalog.show-cancelled.v1.json`, fixtures

**Interfaces:**
- Produces: `layout.Store` with `Upsert(ctx, tx pgx.Tx, s ShowSnapshot) error` (`ShowSnapshot{ShowID string; ShowVersion int64; Status string; Hot bool; LayoutVersion int64; SeatIDs []string}`), `Get(ctx, showID) (ShowSnapshot, error)`, `EnsureLoaded(ctx, gate, showID)` (loads Redis `layout:{S}` from Postgres; used lazily by Hold and after a generation bump).
- Produces: `inbox.Do(ctx, pool, consumer string, eventID uuid.UUID, fn func(tx pgx.Tx) error) (processed bool, err error)` — inserts the `processed_event` row and runs `fn` in one transaction; a duplicate `eventID` returns `processed=false, nil` without running `fn`.
- Event contracts consumed from `catalog.events`: `ShowUpserted` payload `{showId, showVersion, status, hot, layoutVersion, seatIds[]}` and `ShowCancelled` payload `{showId, showVersion, reason}`. Older `showVersion` than the stored one is ignored (reorder protection). Handling takes `show_state` `FOR UPDATE` (serializes with in-flight `ReserveSeats`), writes new state, then invalidates outstanding Redis holds for the show (`SCAN` keys `hold:{S}:*`, `holdrec:{S}:*`, `uhold:{S}:*` and delete; reload `layout:{S}`).
- `seat-cli seed-show --show S --seats 500 --hot` inserts show state + layout (rows `A1..`) and is refused unless `SEAT_DEV_SEED=1`.
- Payload schemas are JSON Schema files under `libs/events/schema/payloads/`; `make schema-compat` must pass and the Go binding gets payload fixtures validated in `libs/events` tests (extend the fixture test to walk `fixtures/payloads`).

- [ ] **Step 1: Write failing tests (integration).** inbox: same `eventID` twice runs `fn` once; `fn` error rolls back the inbox row so a retry runs it; two concurrent calls with one `eventID`: exactly one runs. Catalog consumer (feed it envelope bytes directly through `Handle(ctx, msg)`, no Kafka needed): upsert creates state+layout; a lower `showVersion` is ignored; a bump invalidates an existing hold (hold keys gone, later `Hold` with the old `showVersion` is rejected in Task 7); cancel sets `status=CANCELLED`; duplicate `eventId` is a no-op; an envelope failing schema validation is rejected (returned error, nothing written).
- [ ] **Step 2-4: fail, implement, pass.** The Kafka loop (franz-go consumer group `seat-service-catalog`, manual commit after `inbox.Do`, retry with backoff then `<group>.dlq` topic) is a thin wrapper added in Task 10 with the relay; this task tests `Handle` directly.
- [ ] **Step 5: Commit** `feat(seat): show layout/state store, inbox, catalog event handling`.

---

### Task 7: Hold, Renew, Release HTTP API

**Files:**
- Create: `services/seat/internal/hold/service.go`, `service_test.go`, `handlers.go`, `handlers_test.go`, `internal/api/router.go`, `cmd/seat/main.go`

**Interfaces:**
- `POST /v1/shows/{showId}/holds` body `{seatIds[], showVersion}` headers: `Authorization: Bearer <jwt>` (role `customer`), `Idempotency-Key` (required), `X-Admission-Token` (required iff show is hot). Success `201 {holdId, expiresAt, seatIds, fencing:{generation,counter}}`. Same user + same `Idempotency-Key` + same body within the hold's life returns the original response (stored in Redis `idem:{S}:<user>:<key>` with the hold TTL; a different body for the same key is `422`).
- `POST /v1/shows/{showId}/holds/{holdId}/renew` and `DELETE /v1/shows/{showId}/holds/{holdId}`; owner check is object-level (a different user's JWT -> `404`, not `403`, to avoid probing).
- Error mapping: `409 SEAT_ALREADY_HELD {seatIds:[failing]}`, `409 ACTIVE_HOLD_EXISTS`, `400` for `CAP_EXCEEDED/DUPLICATE_SEAT/UNKNOWN_SEAT/validation`, `409 SHOW_VERSION_MISMATCH` (request `showVersion` != `show_state.show_version`), `403 ADMISSION_REQUIRED`/`ADMISSION_INVALID` (bad signature, expired, user or show mismatch, JWT user != token user), `429`, `503 SEAT_SERVICE_OVERLOADED` when `generation.Current` is not ok or Redis errors.
- Per-show concurrency bound: a semaphore of `HOLD_CONCURRENCY_PER_SHOW` (default 512) around the Redis call; over the bound -> `503` immediately (never queue unboundedly). Per-user rate limit: token bucket 5/s (Redis-free, in-memory) -> `429`.
- Server: stdlib `net/http` (Go 1.22 pattern routing); `/healthz` (always 200 when the process runs) and `/readyz` (200 only when Postgres and Redis ping and `generation.Ready()`); graceful shutdown on SIGTERM draining in-flight requests (`http.Server.Shutdown` with 15 s) then stopping workers.
- Hold emits `SeatHeld`/`SeatHoldReleased` events through the outbox (Task 10 wires the writer; this task defines the calls behind an `Events` interface with an in-memory test double ONLY for handler unit tests; the integration test in Task 10 uses the real writer).

- [ ] **Step 1: Write failing tests.** Handler unit tests (httptest, fake `Gate` interface) for validation, auth (401/403), admission matrix (hot vs not hot; wrong user; wrong show; expired), idempotent replay, `404` for another user's hold, status-code mapping above. Integration tests (real Redis/Postgres/Keycloak-free: `authn` verifier pointed at an httptest JWKS): 100 users race 10 seats -> exactly the winners' holds exist, each loser got `409` with exactly the contested seats; `-race`.
- [ ] **Step 2-4: fail, implement, pass.**
- [ ] **Step 5: Commit** `feat(seat): hold/renew/release API with admission and fail-closed behavior`.

---

### Task 8: ReserveSeats (two-stage handoff) and recovery worker

**Files:**
- Create: `services/seat/internal/reserve/reserve.go`, `reserve_test.go`, `recovery.go`, `recovery_test.go`

**Interfaces:**
- `POST /internal/v1/reservations` (role `service`) body `{bookingId, showId, holdId, userId, showVersion, fencing:{generation,counter}, deadline}` -> `200 {bookingId, seats:[{seatId, ownershipVersion}], reservedUntil}`; conflict -> `409 {code:"SEAT_CONFLICT", seatIds:[...]}`; stale hold/generation -> `409 HOLD_INVALID`; outdated show version -> `409 SHOW_VERSION_MISMATCH`; Redis/generation not ready -> `503`.
- Idempotent by `bookingId`: if rows already exist for this booking, return them unchanged (still `200`).
- `reserve.Service.Reserve(ctx, req) (Result, error)`.

Core Postgres transaction (this exact shape; `ownership_version` comes from the per-show counter so it is never reused):

```sql
-- inside one transaction (READ COMMITTED is sufficient: the FOR SHARE locks serialize with generation bumps and show changes)
SELECT generation FROM redis_generation WHERE id FOR SHARE;                 -- must equal req.fencing.generation
SELECT show_version, status FROM show_state WHERE show_id = $1 FOR SHARE;    -- must equal req.showVersion, status OPEN
-- idempotency: if rows exist for this booking_id, return them
-- allocate versions: one nextval('ownership_seq') per seat (no row lock needed)
INSERT INTO seat_booking (show_id, seat_id, booking_id, ownership_version, status, reserved_until)
VALUES ($1,$2,$3,$4,'PENDING_PAYMENT', now() + $5::interval);
-- unique violation (23505) => rollback, report all conflicting seat ids by SELECT
INSERT INTO seat_hold_history (...,'RESERVED');
INSERT INTO outbox (...SeatsReserved...);
```

Ruling: `ownership_version` comes from one global Postgres sequence (`ownership_seq`, created in `0001`), not a per-show counter as RFC 0001 words it. The invariant (unique, never reused) holds, and reservations then need only `FOR SHARE` on `show_state`, so they do not serialize against each other. Record this as an erratum in RFC 0001 in this task's commit.

Handoff order in `Reserve`: (1) `gate.ToReserving` (maps `HOLD_INVALID`); (2) Postgres transaction above; (3) on commit `gate.ToReserved(until=reservedUntil)`; on any failure before commit `gate.AbortReserving` (best effort; the 10 s `RESERVING` TTL is the backstop). The deadline in the request is clamped to `now + RESERVE_HARD_CAP`.

Recovery worker (`recovery.go`): `RebuildRedis(ctx, showID)` after a generation bump or startup — for every `PENDING_PAYMENT` and `CONFIRMED` row of the show, write the seat key `hold:{S}:<seat>` with value `{"h":"booking:<id>","u":""}` and TTL to `reserved_until` (CONFIRMED: no TTL) so the seat map and `Hold` conflict checks stay correct; runs once per show per generation, tracked by Redis key `rebuilt:{S}` = generation.

- [ ] **Step 1: Write failing tests (integration, real stack).** Happy path writes `PENDING_PAYMENT` rows, history, outbox `SeatsReserved`, and Redis state `RESERVED` with keys TTL ~ deadline. Idempotent retry returns identical versions and writes no extra rows. Fault injection by a `Hooks` struct in the service (`AfterToReserving`, `BeforeCommit`, `AfterCommit` returning an error or `panic`-simulated crash by cancelling the context): crash after `ToReserving` -> after 10 s TTL (test sets `RESERVING_TTL=300ms`) keys freed and no PG rows; crash after commit before `ToReserved` -> PG rows exist, retry of `Reserve` returns success and fixes Redis; `BeforeCommit` failure -> no rows, Redis keys freed. Conflict: two bookings reserve overlapping seats (different holds forced by writing rows directly): loser gets all conflicting seats and leaves no partial rows. Fencing: after a generation bump the old token is `HOLD_INVALID`; outdated `showVersion` rejected; show `CANCELLED` rejected. **Race test:** 50 goroutines, each with its own hold on a random 1-3 seat subset of 30 seats (holds created by the Redis gate, so only non-overlapping holds exist at once), plus extra forced-overlap reserves; afterwards assert the invariant SQL (no `(show_id, seat_id)` has more than one row — trivially true by PK — and `count(seat_booking) == sum(seats of successful Reserve results)`).
- [ ] **Step 2-4: fail, implement, pass.** `RebuildRedis` tests: wipe Redis, bump generation, rebuild -> a `Hold` on a reserved seat returns `SEAT_HELD`.
- [ ] **Step 5: Commit** `feat(seat): ReserveSeats two-stage handoff and redis recovery`.

---

### Task 9: ConfirmSeats, ReleaseSeats, expiry sweeper

**Files:**
- Create: `services/seat/internal/reserve/confirm.go`, `confirm_test.go`, `release.go`, `release_test.go`, `sweeper.go`, `sweeper_test.go`, `internal/inbox/booking_consumer.go`, `booking_consumer_test.go`

**Interfaces:**
- `POST /internal/v1/reservations/{bookingId}/confirm` -> `200` (all seats confirmed now or already) or `409 RESERVATION_LOST` (any seat missing or owned by another version). Statement: `UPDATE seat_booking SET status='CONFIRMED' WHERE booking_id=$1 AND ownership_version = ANY($2) AND status='PENDING_PAYMENT'`; success when `rowsAffected + alreadyConfirmed == seatCount`; writes history `CONFIRMED` and outbox `SeatsConfirmed` in the same transaction; clears `reserved_until` effect by setting it to `'infinity'`.
- `DELETE /internal/v1/reservations/{bookingId}` body `{ownershipVersions: {seatId: version}, reason}` -> conditional delete per seat `WHERE show_id=$1 AND seat_id=$2 AND booking_id=$3 AND ownership_version=$4`; history `RELEASED`; outbox `SeatsReleased`; Redis key cleanup best effort only if the key value still names this booking. Releasing a `CONFIRMED` seat is allowed only with reason `CANCELLED` (booking cancel flow) and still conditional.
- Sweeper: `Sweep(ctx)` every `SWEEP_INTERVAL` (default 5 s) selects expired `PENDING_PAYMENT` rows `FOR UPDATE SKIP LOCKED LIMIT 200`, skips rows whose booking has `booking_hold_flag.payment_unknown = true` unless `reserved_until + hard cap` passed, deletes conditionally, history `EXPIRED`, outbox `SeatsExpired`. Booking consumer (`booking.events`): `PaymentUnknown` sets the flag; `PaymentResolved`/`BookingConfirmed`/`BookingFailed` clears it; all through `inbox.Do`.
- Dependency note: none new.

- [ ] **Step 1: Write failing tests (integration).** Confirm: idempotent (twice -> ok, one `SeatsConfirmed` outbox row... the event is written only on the first transition; second call writes no new event); confirm of an expired-and-released reservation -> `RESERVATION_LOST`; confirm with wrong version -> lost. Release: wrong `ownership_version` deletes nothing and returns `409 STALE_OWNERSHIP`; **delayed release after rebook** (seat released, rebooked by booking B with a new version, the old release replayed) leaves B untouched; release of confirmed seat without reason `CANCELLED` refused. Sweeper: expired rows deleted once with two sweeper instances running concurrently (no double history rows); `payment_unknown` rows are skipped until the hard cap; sweeper never touches `CONFIRMED`.
- [ ] **Step 2-4: fail, implement, pass.**
- [ ] **Step 5: Commit** `feat(seat): confirm, conditional release, expiry sweeper`.

---

### Task 10: Outbox writer, Kafka relay, consumers wiring, payload schemas

**Files:**
- Create: `services/seat/internal/outbox/outbox.go`, `outbox_test.go`, `relay.go`, `relay_test.go`, `internal/inbox/kafka.go`, `libs/events/schema/payloads/seat.*.v1.json` (`SeatHeld`, `SeatHoldReleased`, `SeatsReserved`, `SeatsConfirmed`, `SeatsReleased`, `SeatsExpired`) + fixtures
- Dependency reason: `twmb/franz-go` — pure-Go Kafka client with transactional-friendly producing, consumer groups and no cgo (keeps `CGO_ENABLED=0` static builds and Windows development simple).

**Interfaces:**
- `outbox.Writer.Add(ctx, tx pgx.Tx, e events.Envelope, topic, key string) error` — assigns `aggregateSeq` per `(producer, aggregateId)` with `INSERT ... ON CONFLICT` on a small `aggregate_seq(producer, aggregate_id, seq)` table (migration `0003`; the increment happens inside the caller's transaction so seq is gapless per aggregate for committed events). Hold events (Redis-only operations, no Postgres transaction) are written in their own short transaction after the Redis success; if the process crashes between Redis success and that commit the event is lost but state is not (documented: hold events are informational; reservations and confirms, which matter, are atomic with their state).
- `relay.Relay.Run(ctx)`: loop `SELECT ... FROM outbox WHERE published_at IS NULL ORDER BY id LIMIT 200 FOR UPDATE SKIP LOCKED`, produce to Kafka (key = `showId`, header `eventId`), mark `published_at` after the broker acks, in the same transaction; at-least-once, consumers dedupe on `eventId`. Backoff with jitter on broker errors; metrics counter of unpublished rows (log field now, Prometheus later).
- `inbox.RunConsumer(ctx, brokers, group, topics, handle)` with retry (3 attempts, exponential backoff), then produce to `<group>.dlq` and commit.

- [ ] **Step 1: Write failing tests (integration, real Kafka).** Reserve then relay: the event appears on `seat.events` with the schema-valid envelope (validated by `libs/events`), key = showId; kill the relay mid-batch (context cancel after produce, before mark) and restart: the event is delivered again with the same `eventId` (at-least-once) and a test consumer using `inbox.Do` processes it once; two relay instances never deliver the same row concurrently within one run (`SKIP LOCKED`); a poison message (handler error 4 times) lands on the DLQ topic with the original `eventId` intact; `aggregateSeq` is strictly increasing per show across concurrent reservations (query the outbox).
- [ ] **Step 2: Add payload schemas and fixtures;** `make schema-compat` and the extended fixture test pass.
- [ ] **Step 3-5: implement, pass, commit** `feat(seat): outbox, kafka relay, consumer loop, payload schemas`.

---

### Task 11: Live seat feed (snapshot, WebSocket, cross-replica)

**Files:**
- Create: `services/seat/internal/feed/feed.go`, `feed_test.go`, `ws.go`, `ws_test.go`
- Dependency reason: `coder/websocket` — maintained, context-aware, small; the standard library has no WebSocket server.

**Interfaces:**
- `GET /v1/shows/{showId}/seats` -> `{showVersion, feedVersion, seats:[{seatId, state}]}` where `state` is `AVAILABLE | HELD | RESERVED | CONFIRMED` (Redis `SeatStates` overlaid with Postgres `seat_booking`; Postgres wins any disagreement).
- `GET /v1/shows/{showId}/feed` (WebSocket; JWT required) streams `{feedVersion, seatId, state}` messages. `feedVersion` comes from Redis `INCR feedver:{S}` performed by the code path that changes seat state (hold, release, reserve, confirm, expiry) and published on Redis pub/sub channel `feed:{S}`; every replica subscribes and forwards to its local sockets. A client that sees a version gap re-fetches the snapshot. Slow consumers: bounded per-socket buffer (256); overflow closes the socket with code 1013 ("try again") rather than blocking the publisher.
- The feed is never read by any hold/reserve decision.

- [ ] **Step 1: Write failing tests.** Snapshot reflects a hold, a reservation and a confirmed seat; Postgres overrides a stale Redis value; two Feed instances (two replicas in one test) both deliver a hold made through the other; versions strictly increase per show; a slow client is disconnected without delaying a fast client; the WebSocket requires a valid JWT (401 before upgrade).
- [ ] **Step 2-4: fail, implement, pass.** Feed publishing failure never fails the hold (log and continue).
- [ ] **Step 5: Commit** `feat(seat): live seat feed with snapshot and cross-replica pub/sub`.

---

### Task 12: Waiting Room service

**Files:**
- Create: `services/waiting-room/go.mod`, `internal/queue/queue.go`, `queue_test.go`, `internal/admit/scheduler.go`, `scheduler_test.go`, `internal/api/handlers.go`, `handlers_test.go`, `cmd/waiting-room/main.go`

**Redis keys** (all `wr:{S}:...`): `q` ZSET (member `userId`, score = server time in microseconds at join), `hb` ZSET (member `userId`, score = last heartbeat ms), `lease:<userId>` (JSON `{jti,exp}` with TTL), `revoked:<jti>`.

**Interfaces:**
- `POST /v1/shows/{showId}/queue` (role `customer`): join; one entry per user per show (`ZADD NX`); rate limit 2 joins/s per user; returns `{position, estimatedWaitSeconds}`. Re-joining after abandonment is allowed only after `REJOIN_COOLDOWN` (default 10 s).
- `GET /v1/shows/{showId}/queue/me`: current position or, once admitted, `{admitted:true, admissionToken, expiresAt}`; each call is also the heartbeat.
- `DELETE /v1/shows/{showId}/queue/me`: leave.
- Scheduler (one leader per show via a Redis lock `wr:{S}:leader` with a 5 s renewing lease): every 100 ms pops up to `ADMIT_PER_SEC/10` users with `ZPOPMIN` whose heartbeat is fresher than `HEARTBEAT_TTL` (default 15 s; stale entries are dropped), issues an Ed25519 admission token (Task 2 `admission.Sign`; `aud=seat-service`, TTL 10 min, `jti` random), stores `lease:<userId>`. Queue lifetime cap `QUEUE_MAX_AGE` (default 2 h). FIFO only: no client-controlled priority field exists anywhere in the API.
- `DELETE /internal/v1/shows/{showId}/leases/{userId}` (role `service`) revokes a lease (abandon or completed booking) by writing `revoked:<jti>`; Seat checks revocation with one `EXISTS` on the hot path only for hot shows.

- [ ] **Step 1: Write failing tests (integration, real Redis).** Join twice -> one entry, same position; positions are FIFO by server time even when clients send different timestamps (the API ignores any client time); 1,000 concurrent joins -> 1,000 distinct positions, none duplicated; scheduler admits at the configured rate (assert count after fixed ticks with an injectable clock); stale heartbeat dropped before admission; two scheduler instances for one show -> only the leader admits (no user admitted twice); issued tokens verify with the public key and are bound to user and show; revoked lease rejected by the revocation check; leave removes the entry.
- [ ] **Step 2-4: fail, implement, pass.**
- [ ] **Step 5: Commit** `feat(waiting-room): queue, heartbeat, admission leases`.

---

### Task 13: Containers, Compose services, CI integration job

**Files:**
- Create: `services/seat/Dockerfile`, `services/waiting-room/Dockerfile`, `deploy/compose/docker-compose.loadtest.yml`
- Modify: `deploy/compose/docker-compose.yml`, `deploy/compose/.env.example`, `.github/workflows/ci.yml`, `tools/checks/` (new `seat.sh`, `waiting-room.sh`), `Makefile` (`smoke`), `README.md`, `CLAUDE.md`

**Interfaces / requirements:**
- Multi-stage Dockerfiles: Go build stage with `CGO_ENABLED=0`, final stage `gcr.io/distroless/static-debian12:nonroot`; build context is the repo root (the services use `replace` directives to `libs/`); build args pinned. Trivy `scan` must stay green (base image HIGH CVEs count).
- Compose: services `seat` and `waiting-room` in profile `core`, `depends_on` healthy Postgres/Redis/Kafka/Keycloak, `mem_limit` 256m / 128m, env from `.env`, ports bound to `127.0.0.1` (8081 -> avoid the local `KEYCLOAK_HOST_PORT` collision: use `SEAT_HOST_PORT` default 8090, `WAITING_ROOM_HOST_PORT` default 8091), healthcheck on `/readyz`. Seat runs migrations on start with the owner URL, then drops to the app URL.
- `docker-compose.loadtest.yml` overrides: `KEYCLOAK_JWKS_URL` to a static JWKS file mounted from `loadtest/.generated/`, `SEAT_DEV_SEED=1`, higher `HOLD_CONCURRENCY_PER_SHOW`. Never part of `core`.
- Smoke checks `tools/checks/seat.sh`: `/readyz` 200; unauthenticated hold -> 401; `customer1` token holds `A1` on a seeded non-hot show -> 201; second user same seat -> 409 with `A1` listed; `service` token reserve -> 200; confirm -> 200; replay confirm -> 200; release of confirmed without reason -> refused. `waiting-room.sh`: join -> position, admission after the rate window, token verifies on a hot-show hold.
- CI: the `compose-smoke` job additionally runs `make test-int` after `make smoke` (integration tests hit the live stack) and uploads Go test output on failure; `go` job stays unit-only.

- [ ] **Step 1: Write the smoke checks first** (they fail: services not in Compose yet). **Step 2: Add Dockerfiles and Compose services**, `make up` brings everything healthy. **Step 3:** `make reset && make up && make smoke && make test && make test-int && make lint` all pass; record the new memory total from `docker stats` in the README (budget check against 3.5 GB). **Step 4:** actionlint the workflow. **Step 5:** update README quick start and CLAUDE.md sections 2/6/7. Commit: `feat(deploy): seat and waiting-room services in compose, smoke checks, CI integration`.

---

### Task 14: Invariants, reconciliation, early k6 test, results

**Files:**
- Create: `loadtest/invariants.sql`, `loadtest/tokens/main.go` (token minter), `loadtest/hot-show.js`, `loadtest/waiting-room.js`, `loadtest/README.md`, `loadtest/results/2026-12-<date>-seat-spike.md`, `tools/reconcile/main.go`, `tools/reconcile/reconcile_test.go`, `docs/rfcs/0003-failure-and-recovery.md`
- Modify: `Makefile` (`loadtest`, `reconcile`), `CLAUDE.md` section 7

**Interfaces:**
- `loadtest/tokens`: writes `loadtest/.generated/{jwks.json, users.json}` (10,000 user JWTs signed by a throwaway RSA key with `sub=user-N`, role `customer`, audience `seatflow-api`, 2 h expiry; one admission token per user for the hot show; one `service` JWT). `.generated/` is gitignored.
- `invariants.sql` (run as `seat_owner`/`seat_app` read-only): (1) no duplicate `(show_id, seat_id)` (defense in depth beyond the PK; query counts groups with count>1); (2) `count(seat_booking) = count(distinct (show_id, seat_id))`; (3) every `seat_booking` row has a `seat_hold_history` `RESERVED` entry with the same `(booking_id, ownership_version)` and no later `RELEASED/EXPIRED`; (4) no `CONFIRMED` row has `reserved_until` in the past without being `infinity`; (5) outbox rows exist for every history row (events not lost); (6) `ownership_version` unique across `seat_booking`. Output is one row per check with a violation count; the target exits non-zero if any count is > 0.
- `tools/reconcile` (Go): compares Redis `hold:{S}:*` keys against Postgres (every Redis seat key for a reserved/confirmed seat must name the same booking; Postgres wins, mismatches are reported and counted, never auto-fixed) and runs `invariants.sql`; `make reconcile` prints discrepancies and exits 1 if any.
- `hot-show.js` (k6): scenario B. Ramp 0 -> 1,000 -> 10,000 VUs over stages, each VU picks 1-3 random seats of a 500-seat show (skewed so a small hot core of seats gets most traffic), calls Hold with its pre-minted tokens, and on 201 calls the internal Reserve with the `service` token; records separate counters/trends: `hold_success`, `hold_conflict_409`, `rate_limited_429`, `overloaded_503`, `server_errors_5xx`, `hold_latency` (p50/p95/p99), so contention is never mixed with errors. Thresholds: `hold_latency p(99) < 150`, `server_errors_5xx == 0` rate, checks pass. Run at 1,000 VUs first and 10,000 second.
- `waiting-room.js`: scenario C, 10,000 VUs join, assert FIFO position monotonicity sample and admission rate within +-10% of configured.
- Early RFC 0003 start: table of every dependency (Redis, Postgres, Kafka, Keycloak, the Seat process, the relay, the sweeper) x workflow step (hold, reserve, confirm, release, expiry, feed) listing the expected behavior and the test that proves it; rows for steps not yet built are marked `pending` with the owning sub-project. The Redis-loss, Postgres-loss and kill-mid-reserve rows must link to the Task 8 tests that already exist.

- [ ] **Step 1: Write `invariants.sql` and `tools/reconcile` with tests first** (tests insert deliberately inconsistent rows and expect each check to flag it; a clean database reports zero).
- [ ] **Step 2: Token minter and k6 scripts.** Dry run: `make up`, bring the loadtest override, seed one hot show with 500 seats via `seat-cli seed-show`, run k6 at 50 VUs and verify the counters appear and `make reconcile` is clean.
- [ ] **Step 3: Real runs.** 1,000 VUs then 10,000 VUs (k6 runs outside Compose; close heavy applications first; watch memory). After each run execute `make reconcile`. Pass condition from the spec: reconciliation reports zero discrepancies and hold p99 < 150 ms with no 5xx. If latency misses, record the numbers honestly in the results file with the bottleneck found (Redis CPU, Postgres pool, Go scheduler), do not tune silently.
- [ ] **Step 4: Results file.** Date, git SHA, machine (RAM/CPU), VUs, duration, throughput, p50/p95/p99, 409/429/503/5xx counts, wins per seat count (== 500 seats confirmed at most), reconciliation output pasted verbatim. Commit it only when it comes from a real run; an unrun placeholder is not acceptable.
- [ ] **Step 5: Update CLAUDE.md section 7** (`loadtest`, `reconcile` targets now exist) and add `docs/rfcs/0003-failure-and-recovery.md`. Commit: `test(loadtest): hot-show spike, invariants, reconciliation, first results`.

---

## Self-review

- **Spec coverage:** admission lease (T2, T12), hold Lua and caps (T4, T7), generation fencing (T5), two-stage `ReserveSeats` and recovery (T8), idempotent confirm and conditional release (T9), expiry with payment-unknown skip (T9), show-change handling (T6), outbox/inbox/DLQ (T10), live feed (T11), observability fields (T1), k6 + reconciliation + zero-duplicates proof (T14), failure and recovery RFC start (T14). Items deliberately left to later sub-projects: Booking-side callers, Catalog event producer, Prometheus metrics endpoints, HPA (sub-project 8), audit consumption (sub-project 4).
- **Open items to confirm in execution, not guess:** Keycloak `${ENV}` substitution for the `seatflow-svc` secret (T2 step 6 has the fallback); global `ownership_version` sequence versus the RFC's "per-show" wording (T8 ruling; record as RFC erratum); whether Kafka `compose-smoke` timing on the CI runner needs a larger `timeout-minutes`.
- **Type/name consistency:** `Gate` method names and `Result` fields are defined once in T4 and reused in T5, T7, T8; `inbox.Do` defined in T6, used in T9, T10; `outbox.Writer.Add` defined in T10 and called from T7/T8/T9 through an interface introduced in T7 (the integration tests in T10 swap in the real writer).
