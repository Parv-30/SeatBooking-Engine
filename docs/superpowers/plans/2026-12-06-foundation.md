# SeatFlow Foundation Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Stand up the SeatFlow monorepo with a reproducible local infrastructure stack (Postgres with per-service schemas and roles, Redis, Kafka in KRaft mode, Keycloak), the shared versioned event envelope with Go and Java bindings and a schema-compatibility checker, and a CI skeleton, so sub-project 2 (Seat Service and Waiting Room) can start on solid ground.

**Architecture:** One Docker Compose file with a `core` profile. Infrastructure behavior is proven by shell "smoke checks" that run against the live stack (`make smoke`). The event envelope is a JSON Schema (`libs/events/schema`) that is the single contract; a shared set of valid and invalid fixture files is run through both the Go and Java bindings so they cannot drift. A small Go tool compares schemas to a git baseline and fails CI on backward-incompatible changes.

**Tech Stack:** Docker Compose, Postgres 16, Redis 7, Apache Kafka 3.8 (KRaft), Keycloak 26, Go 1.23, Java 21 + Maven, JSON Schema 2020-12, GNU Make, GitHub Actions, Trivy.

**Spec:** `docs/superpowers/specs/2026-12-06-booking-engine-design.md` (revision 2). Project rules: `CLAUDE.md`.

## Global Constraints

- Memory budget is 16 GB total; the `core` profile must stay under roughly 3.5 GB (set `mem_limit` on every container).
- One Postgres container, one database `seatflow`, **one schema per service with separate owner and app roles**; no service may access another service's schema. The `audit_app` role gets `SELECT` and `INSERT` only. Never add UPDATE/DELETE grants for it.
- Redis: AOF with `appendfsync everysec`, `maxmemory-policy noeviction` (holds must never be evicted), password required.
- Kafka: KRaft single node (Redpanda is the fallback, not part of this plan). Topics: `booking.events`, `seat.events`, `payment.events`, `catalog.events`, `admin.actions`.
- Event envelope (exact fields): `eventId, type, version, producer, occurredAt, aggregateId, aggregateSeq, actor{id,role}, correlationId, causationId, traceId, payload`. Envelope schemas are JSON Schema; backward-compatible changes only, otherwise bump `version`.
- Keycloak: OIDC + PKCE (S256), realm roles `customer`, `admin`, `support`; services validate audience `seatflow-api`.
- Go for hot-path services, Java/Spring Boot for transactional services; no third language in a service.
- Structured JSON logs only; no debug prints left behind; no card data anywhere.
- Never commit real secrets. Only clearly-labelled dev placeholders belong in `.env.example`. The real `.env` is gitignored.
- No new dependency without a stated reason (reasons are given inline in each task).
- Commit trailer on every commit: `Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>`.
- Run shell commands and `make` from **Git Bash** (the repo scripts are bash). Compose file path is `deploy/compose/docker-compose.yml`.

## File Structure

```
.gitignore  .gitattributes  .editorconfig  Makefile  README.md
.github/workflows/ci.yml
deploy/compose/docker-compose.yml
deploy/compose/.env.example                (real .env is gitignored)
deploy/compose/postgres/init/01-roles-and-schemas.sh
deploy/compose/kafka/create-topics.sh
deploy/compose/keycloak/realm/seatflow-realm.json
libs/events/go.mod                         Go module "seatflow/libs/events"
libs/events/schema/envelope.v1.json        the contract
libs/events/fixtures/valid/*.json          shared by Go and Java tests
libs/events/fixtures/invalid/*.json
libs/events/envelope.go  schema.go  envelope_test.go
libs/events/compat/compat.go  compat_test.go
libs/events/cmd/schemacheck/main.go
libs/events/java/pom.xml
libs/events/java/src/main/java/dev/seatflow/events/{Actor,Envelope,EnvelopeValidator,InvalidEnvelopeException}.java
libs/events/java/src/test/java/dev/seatflow/events/EnvelopeValidatorTest.java
tools/lib.sh  tools/schema-compat.sh
tools/checks/{postgres,redis,kafka,keycloak}.sh
tools/keycloak/seed-dev-users.sh
services/* web/* loadtest deploy/helm docs/rfcs     (.gitkeep placeholders)
```

---

### Task 1: Toolchain, repository bootstrap and Makefile skeleton

**Files:**
- Create: `.gitignore`, `.gitattributes`, `.editorconfig`, `Makefile`, `README.md`
- Create: `.gitkeep` files in the empty directories listed below

**Interfaces:**
- Produces: `make help`, `make env`; the `COMPOSE` and `RACE` Makefile variables and the `>` recipe prefix used by every later task.

- [ ] **Step 1: Install Go and make (PowerShell)**

```powershell
winget install --id GoLang.Go --exact --silent
winget install --id ezwinports.make --exact --silent
```

Open a **new** Git Bash window (so PATH refreshes), then verify:

Run: `go version && make --version | head -1 && bash --version | head -1 && docker compose version && java -version 2>&1 | head -1 && mvn -v | head -1`
Expected: `go1.23` or newer, `GNU Make 4.x`, bash 5.x, Compose v2+, Java 21, Maven 3.9.x. If `go` or `make` is still missing, restart the terminal; do not continue until all six print.

Note: `go test -race` needs a C compiler on Windows. If none is installed, run tests with `make test RACE=` (CI on Linux still runs with `-race`).

- [ ] **Step 2: Initialise git and write ignore/attribute files**

Run: `cd "D:/backend project" && git init -b main`

Create `.gitignore`:

```gitignore
# secrets and local env (only the example is committed)
.env
!.env.example

# build output and tooling
.tmp/
target/
node_modules/
dist/
*.log
*.exe
.idea/
.vscode/
```

Create `.gitattributes` (shell scripts and mounted configs must keep LF line endings, otherwise they break inside Linux containers):

```gitattributes
* text=auto
*.sh text eol=lf
Makefile text eol=lf
*.yml text eol=lf
*.yaml text eol=lf
*.json text eol=lf
*.go text eol=lf
*.java text eol=lf
*.xml text eol=lf
.env* text eol=lf
```

Create `.editorconfig`:

```ini
root = true

[*]
charset = utf-8
end_of_line = lf
insert_final_newline = true
trim_trailing_whitespace = true

[*.{go,Makefile}]
indent_style = tab

[*.{java,xml,json,yml,yaml,sh,md}]
indent_style = space
indent_size = 2

[*.java]
indent_size = 4
```

- [ ] **Step 3: Create the directory skeleton**

Run:

```bash
for d in services/gateway services/catalog services/booking services/payment services/notification \
         services/seat services/waiting-room services/audit web/site web/admin \
         deploy/helm loadtest docs/rfcs; do
  mkdir -p "$d" && touch "$d/.gitkeep"
done
mkdir -p deploy/compose libs/events tools/checks tools/keycloak
```

- [ ] **Step 4: Write the Makefile skeleton**

Create `Makefile`. It uses `.RECIPEPREFIX := >` so recipe lines start with `>` instead of a TAB (tabs are easily corrupted when copying):

```make
SHELL := bash
.RECIPEPREFIX := >
.DEFAULT_GOAL := help

COMPOSE := docker compose -f deploy/compose/docker-compose.yml
RACE ?= -race

.PHONY: help env

help: ## list targets
> @grep -E '^[a-zA-Z_-]+:.*## ' $(MAKEFILE_LIST) | awk -F':.*## ' '{printf "%-18s %s\n", $$1, $$2}'

env: ## create deploy/compose/.env from the example if it is missing
> @test -f deploy/compose/.env || cp deploy/compose/.env.example deploy/compose/.env
```

- [ ] **Step 5: Write a minimal README**

Create `README.md`:

```markdown
# SeatFlow

High-contention movie/event booking platform. Design: `docs/superpowers/specs/2026-12-06-booking-engine-design.md`.
Project rules for contributors and agents: `CLAUDE.md`.

Run `make help` for the available commands. Quickstart is added once the stack exists (see Task 11 of the foundation plan).
```

- [ ] **Step 6: Verify and commit**

Run: `make help`
Expected: prints `help` and `env` with their descriptions (no "missing separator" error).

Run: `git add -A && git status --short | head -30`
Expected: `CLAUDE.md`, `docs/...`, `.gitignore`, `Makefile`, `.gitkeep` files listed; no `.env`.

```bash
git commit -m "chore: bootstrap monorepo layout, Makefile skeleton and project docs" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"
```

If git reports "Please tell me who you are", ask the user for their git name and email; do not invent them.

---

### Task 2: Compose stack, Postgres schemas and roles

**Files:**
- Create: `deploy/compose/docker-compose.yml`, `deploy/compose/.env.example`
- Create: `deploy/compose/postgres/init/01-roles-and-schemas.sh`
- Create: `tools/lib.sh`, `tools/checks/postgres.sh`
- Modify: `Makefile`

**Interfaces:**
- Produces: compose service `postgres` (profile `core`, host port `127.0.0.1:5432`), database `seatflow`, schemas `seat booking payment catalog audit notification`, roles `<svc>_owner` (runs migrations) and `<svc>_app` (runtime), separate database `keycloak` with role `keycloak`. `tools/lib.sh` helpers `compose`, `ok`, `bad`, `assert_eq`, `assert_succeeds`, `assert_fails`, `finish` used by every check. Make targets `up`, `down`, `reset`, `ps`, `logs`, `smoke`.

- [ ] **Step 1: Write the env example**

Create `deploy/compose/.env.example`. These are local dev placeholders only; the real `.env` is gitignored:

```bash
# Dev-only placeholders. Copy to .env (make env does this). Never reuse in any shared environment.
POSTGRES_USER=seatflow_admin
POSTGRES_PASSWORD=change-me-dev-only-admin
POSTGRES_DB=seatflow

SEAT_OWNER_PASSWORD=change-me-dev-only-seat-owner
SEAT_APP_PASSWORD=change-me-dev-only-seat-app
BOOKING_OWNER_PASSWORD=change-me-dev-only-booking-owner
BOOKING_APP_PASSWORD=change-me-dev-only-booking-app
PAYMENT_OWNER_PASSWORD=change-me-dev-only-payment-owner
PAYMENT_APP_PASSWORD=change-me-dev-only-payment-app
CATALOG_OWNER_PASSWORD=change-me-dev-only-catalog-owner
CATALOG_APP_PASSWORD=change-me-dev-only-catalog-app
AUDIT_OWNER_PASSWORD=change-me-dev-only-audit-owner
AUDIT_APP_PASSWORD=change-me-dev-only-audit-app
NOTIFICATION_OWNER_PASSWORD=change-me-dev-only-notification-owner
NOTIFICATION_APP_PASSWORD=change-me-dev-only-notification-app

KEYCLOAK_DB_PASSWORD=change-me-dev-only-keycloak-db
KEYCLOAK_ADMIN=kcadmin
KEYCLOAK_ADMIN_PASSWORD=change-me-dev-only-kc-admin
DEV_USER_PASSWORD=change-me-dev-only-users

REDIS_PASSWORD=change-me-dev-only-redis
```

- [ ] **Step 2: Write the Postgres init script**

Create `deploy/compose/postgres/init/01-roles-and-schemas.sh`. It runs once, on first creation of the data volume. Owner roles own the schema and run migrations; app roles are what services connect as. `audit_app` is deliberately limited to SELECT and INSERT.

```bash
#!/usr/bin/env bash
# Creates one schema per service with an owner role (migrations) and an app role (runtime).
# Runs only on first initialisation of the data volume (use `make reset` to re-run).
set -euo pipefail

SERVICES="seat booking payment catalog audit notification"

run_sql() {
  psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" "$@"
}

for svc in $SERVICES; do
  upper="$(echo "$svc" | tr '[:lower:]' '[:upper:]')"
  owner_var="${upper}_OWNER_PASSWORD"
  app_var="${upper}_APP_PASSWORD"
  owner_pw="${!owner_var:?$owner_var is not set}"
  app_pw="${!app_var:?$app_var is not set}"

  if [ "$svc" = "audit" ]; then
    table_privs="SELECT, INSERT"
  else
    table_privs="SELECT, INSERT, UPDATE, DELETE"
  fi

  run_sql <<SQL
CREATE ROLE ${svc}_owner LOGIN PASSWORD '${owner_pw}';
CREATE ROLE ${svc}_app LOGIN PASSWORD '${app_pw}';
CREATE SCHEMA ${svc} AUTHORIZATION ${svc}_owner;
REVOKE ALL ON SCHEMA ${svc} FROM PUBLIC;
GRANT USAGE ON SCHEMA ${svc} TO ${svc}_app;
ALTER ROLE ${svc}_owner SET search_path = ${svc};
ALTER ROLE ${svc}_app SET search_path = ${svc};
ALTER DEFAULT PRIVILEGES FOR ROLE ${svc}_owner IN SCHEMA ${svc} GRANT ${table_privs} ON TABLES TO ${svc}_app;
ALTER DEFAULT PRIVILEGES FOR ROLE ${svc}_owner IN SCHEMA ${svc} GRANT USAGE, SELECT ON SEQUENCES TO ${svc}_app;
SQL
done

kc_pw="${KEYCLOAK_DB_PASSWORD:?KEYCLOAK_DB_PASSWORD is not set}"
run_sql -c "CREATE ROLE keycloak LOGIN PASSWORD '${kc_pw}'"
run_sql -c "CREATE DATABASE keycloak OWNER keycloak"
```

- [ ] **Step 3: Write the shared check helpers**

Create `tools/lib.sh`:

```bash
#!/usr/bin/env bash
# Shared helpers for tools/checks/*.sh and tools/keycloak/*.sh. Source this file.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
COMPOSE_FILE="$ROOT/deploy/compose/docker-compose.yml"
ENV_FILE="$ROOT/deploy/compose/.env"
[ -f "$ENV_FILE" ] || ENV_FILE="$ROOT/deploy/compose/.env.example"
set -a
# shellcheck disable=SC1090
. "$ENV_FILE"
set +a

compose() { docker compose -f "$COMPOSE_FILE" "$@"; }

PASS=0
FAIL=0
ok()  { echo "  ok   $1"; PASS=$((PASS + 1)); }
bad() { echo "  FAIL $1"; FAIL=$((FAIL + 1)); }

# assert_eq <name> <expected> <actual>
assert_eq() {
  if [ "$2" = "$3" ]; then ok "$1"; else bad "$1 (expected '$2', got '$3')"; fi
}
# assert_succeeds <name> <command...>
assert_succeeds() {
  local name="$1"; shift
  if "$@" >/dev/null 2>&1; then ok "$name"; else bad "$name (command failed)"; fi
}
# assert_fails <name> <command...>
assert_fails() {
  local name="$1"; shift
  if "$@" >/dev/null 2>&1; then bad "$name (command succeeded but must fail)"; else ok "$name"; fi
}
finish() {
  echo "  -> $PASS passed, $FAIL failed"
  [ "$FAIL" -eq 0 ]
}
```

- [ ] **Step 4: Write the failing Postgres check**

Create `tools/checks/postgres.sh`:

```bash
#!/usr/bin/env bash
. "$(dirname "$0")/../lib.sh"
echo "postgres:"

# pw <service> <OWNER|APP> -> password from the environment
pw() { local v; v="$(echo "$1" | tr '[:lower:]' '[:upper:]')_$2_PASSWORD"; echo "${!v}"; }

# sql_as <role> <password> <sql>: connects over the network, so password (scram) auth is exercised
sql_as() {
  compose exec -T -e PGPASSWORD="$2" postgres \
    psql -h postgres -U "$1" -d "$POSTGRES_DB" -tA -v ON_ERROR_STOP=1 -c "$3" | tr -d '\r'
}

cleanup() {
  for s in audit booking; do
    sql_as "${s}_owner" "$(pw "$s" OWNER)" "DROP TABLE IF EXISTS ${s}.smoke_t" >/dev/null 2>&1 || true
  done
}
trap cleanup EXIT
cleanup

schemas="$(sql_as "$POSTGRES_USER" "$POSTGRES_PASSWORD" \
  "SELECT count(*) FROM information_schema.schemata WHERE schema_name IN ('seat','booking','payment','catalog','audit','notification')")"
assert_eq "all six service schemas exist" "6" "$schemas"

kc_db="$(sql_as "$POSTGRES_USER" "$POSTGRES_PASSWORD" "SELECT count(*) FROM pg_database WHERE datname = 'keycloak'")"
assert_eq "keycloak database exists" "1" "$kc_db"

sql_as audit_owner "$(pw audit OWNER)" "CREATE TABLE audit.smoke_t (id int)" >/dev/null
sql_as booking_owner "$(pw booking OWNER)" "CREATE TABLE booking.smoke_t (id int)" >/dev/null

assert_succeeds "audit_app can INSERT"   sql_as audit_app "$(pw audit APP)" "INSERT INTO audit.smoke_t VALUES (1)"
assert_eq "audit_app can SELECT" "1" "$(sql_as audit_app "$(pw audit APP)" "SELECT count(*) FROM audit.smoke_t")"
assert_fails "audit_app cannot UPDATE"   sql_as audit_app "$(pw audit APP)" "UPDATE audit.smoke_t SET id = 2"
assert_fails "audit_app cannot DELETE"   sql_as audit_app "$(pw audit APP)" "DELETE FROM audit.smoke_t"
assert_fails "audit_app cannot TRUNCATE" sql_as audit_app "$(pw audit APP)" "TRUNCATE audit.smoke_t"

assert_succeeds "booking_app can INSERT and UPDATE its own schema" \
  sql_as booking_app "$(pw booking APP)" "INSERT INTO booking.smoke_t VALUES (1); UPDATE booking.smoke_t SET id = 2"
assert_fails "seat_app cannot read the booking schema" \
  sql_as seat_app "$(pw seat APP)" "SELECT * FROM booking.smoke_t"
assert_fails "wrong password is rejected" \
  sql_as audit_app "wrong-password" "SELECT 1"

finish
```

- [ ] **Step 5: Run the check to verify it fails**

Run: `make env && bash tools/checks/postgres.sh`
Expected: FAIL / error because the stack does not exist yet (`no configuration file provided` or `no such service: postgres`).

- [ ] **Step 6: Write the compose file with Postgres**

Create `deploy/compose/docker-compose.yml`:

```yaml
name: seatflow

services:
  postgres:
    image: postgres:16.4
    profiles: ["core"]
    env_file: .env
    ports:
      - "127.0.0.1:5432:5432"
    volumes:
      - pgdata:/var/lib/postgresql/data
      - ./postgres/init:/docker-entrypoint-initdb.d:ro
    mem_limit: 512m
    healthcheck:
      test: ["CMD-SHELL", "pg_isready -U $${POSTGRES_USER} -d $${POSTGRES_DB}"]
      interval: 5s
      timeout: 3s
      retries: 20

volumes:
  pgdata:
```

- [ ] **Step 7: Add the lifecycle Make targets**

In `Makefile`, replace the `.PHONY: help env` line with the line below, and append the targets after the `env` target:

```make
.PHONY: help env up down reset ps logs smoke
```

```make
up: env ## start the core profile and wait until healthy
> $(COMPOSE) --profile core up -d --wait

down: ## stop the stack (data volumes are kept)
> $(COMPOSE) --profile core down

reset: ## stop the stack and DELETE all data volumes
> $(COMPOSE) --profile core down -v

ps: ## show container status
> $(COMPOSE) --profile core ps

logs: ## follow logs (use SVC=name for one service)
> $(COMPOSE) --profile core logs -f $(SVC)

smoke: ## run infrastructure checks against the running stack
> bash tools/checks/postgres.sh
```

- [ ] **Step 8: Start the stack and run the check**

Run: `make up && make smoke`
Expected: Postgres becomes healthy; output ends with `-> 10 passed, 0 failed`.

If a check fails, read `docker compose -f deploy/compose/docker-compose.yml logs postgres`. The usual cause is the init script not running because an old volume exists: run `make reset && make up`.

- [ ] **Step 9: Commit**

```bash
git add -A
git commit -m "feat(infra): Compose stack with Postgres per-service schemas, roles and smoke check" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"
```

---

### Task 3: Redis with durability and no eviction

**Files:**
- Modify: `deploy/compose/docker-compose.yml`, `Makefile`
- Create: `tools/checks/redis.sh`

**Interfaces:**
- Consumes: `tools/lib.sh` helpers, `REDIS_PASSWORD` from `.env`.
- Produces: compose service `redis` (profile `core`, `127.0.0.1:6379`, password required, AOF everysec, noeviction).

- [ ] **Step 1: Write the failing check**

Create `tools/checks/redis.sh`:

```bash
#!/usr/bin/env bash
. "$(dirname "$0")/../lib.sh"
echo "redis:"

rcli() { compose exec -T redis redis-cli --no-auth-warning -a "$REDIS_PASSWORD" "$@" | tr -d '\r'; }

assert_eq "authenticated PING" "PONG" "$(rcli ping)"

noauth="$(compose exec -T redis redis-cli ping 2>&1 | tr -d '\r' || true)"
case "$noauth" in
  *NOAUTH*) ok "unauthenticated access is rejected" ;;
  *) bad "unauthenticated access was allowed ($noauth)" ;;
esac

assert_eq "AOF persistence enabled" "yes" "$(rcli config get appendonly | tail -1)"
assert_eq "AOF fsync every second" "everysec" "$(rcli config get appendfsync | tail -1)"
assert_eq "no key eviction (holds must never be evicted)" "noeviction" "$(rcli config get maxmemory-policy | tail -1)"

rcli set smoke:key value >/dev/null
assert_eq "SET/GET round trip" "value" "$(rcli get smoke:key)"
rcli del smoke:key >/dev/null

finish
```

Run: `bash tools/checks/redis.sh`
Expected: FAIL (`no such service: redis`).

- [ ] **Step 2: Add Redis to the compose file**

In `deploy/compose/docker-compose.yml`, add this service under `services:` (after `postgres`) and add `redisdata:` under `volumes:`:

```yaml
  redis:
    image: redis:7.4
    profiles: ["core"]
    environment:
      REDIS_PASSWORD: ${REDIS_PASSWORD}
    command:
      - redis-server
      - --appendonly
      - "yes"
      - --appendfsync
      - everysec
      - --maxmemory
      - 256mb
      - --maxmemory-policy
      - noeviction
      - --requirepass
      - ${REDIS_PASSWORD}
    ports:
      - "127.0.0.1:6379:6379"
    volumes:
      - redisdata:/data
    mem_limit: 320m
    healthcheck:
      test: ["CMD-SHELL", "redis-cli --no-auth-warning -a \"$$REDIS_PASSWORD\" ping | grep -q PONG"]
      interval: 5s
      timeout: 3s
      retries: 20
```

```yaml
volumes:
  pgdata:
  redisdata:
```

- [ ] **Step 3: Wire the check into `make smoke`**

In `Makefile`, append to the `smoke` recipe: `> bash tools/checks/redis.sh`

- [ ] **Step 4: Run to verify it passes**

Run: `make up && make smoke`
Expected: both Postgres and Redis sections end with `0 failed`; Redis section shows `-> 6 passed, 0 failed`.

- [ ] **Step 5: Commit**

```bash
git add -A
git commit -m "feat(infra): add Redis with AOF everysec, noeviction and password" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"
```

---

### Task 4: Kafka (KRaft) and topic creation

**Files:**
- Modify: `deploy/compose/docker-compose.yml`, `Makefile`
- Create: `deploy/compose/kafka/create-topics.sh`, `tools/checks/kafka.sh`

**Interfaces:**
- Produces: compose service `kafka` (profile `core`); in-network bootstrap `kafka:19092`, host bootstrap `localhost:9092`; one-shot service `kafka-init` (profile `tools`) that creates `booking.events`(6 partitions), `seat.events`(6), `payment.events`(6), `catalog.events`(3), `admin.actions`(3). Dead-letter topics are created by each consumer service later, named `dlq.<consumerGroup>`.

- [ ] **Step 1: Write the failing check**

Create `tools/checks/kafka.sh`:

```bash
#!/usr/bin/env bash
. "$(dirname "$0")/../lib.sh"
echo "kafka:"

BIN=/opt/kafka/bin
BS=localhost:19092
kt() { compose exec -T kafka "$BIN/kafka-topics.sh" --bootstrap-server "$BS" "$@" | tr -d '\r'; }

cleanup() { kt --delete --topic smoke.test >/dev/null 2>&1 || true; }
trap cleanup EXIT

topics="$(kt --list)"
for t in booking.events seat.events payment.events catalog.events admin.actions; do
  if echo "$topics" | grep -qx "$t"; then ok "topic $t exists"; else bad "topic $t is missing"; fi
done

parts="$(kt --describe --topic seat.events | grep -o 'PartitionCount: [0-9]*' | grep -o '[0-9]*')"
assert_eq "seat.events has 6 partitions" "6" "$parts"

kt --create --if-not-exists --topic smoke.test --partitions 1 --replication-factor 1 >/dev/null
msg="hello-$$"
echo "$msg" | compose exec -T kafka "$BIN/kafka-console-producer.sh" --bootstrap-server "$BS" --topic smoke.test >/dev/null
got="$(compose exec -T kafka "$BIN/kafka-console-consumer.sh" --bootstrap-server "$BS" \
  --topic smoke.test --from-beginning --max-messages 1 --timeout-ms 20000 2>/dev/null | tr -d '\r')"
assert_eq "produce/consume round trip" "$msg" "$got"

if (echo > /dev/tcp/127.0.0.1/9092) 2>/dev/null; then ok "host listener localhost:9092 reachable"; else bad "host listener localhost:9092 unreachable"; fi

finish
```

Run: `bash tools/checks/kafka.sh`
Expected: FAIL (`service "kafka" is not running`).

- [ ] **Step 2: Write the topic creation script**

Create `deploy/compose/kafka/create-topics.sh`:

```bash
#!/usr/bin/env bash
# Idempotently creates the SeatFlow event topics. Runs in the kafka-init one-shot service.
set -euo pipefail

BIN=/opt/kafka/bin
BS="${KAFKA_BOOTSTRAP:-kafka:19092}"

create() { # name partitions
  "$BIN/kafka-topics.sh" --bootstrap-server "$BS" --create --if-not-exists \
    --topic "$1" --partitions "$2" --replication-factor 1
}

create booking.events 6
create seat.events 6
create payment.events 6
create catalog.events 3
create admin.actions 3
echo "topics ready"
```

- [ ] **Step 3: Add Kafka and kafka-init to the compose file**

Add under `services:` and `kafkadata:` under `volumes:`:

```yaml
  kafka:
    image: apache/kafka:3.8.0
    profiles: ["core"]
    environment:
      CLUSTER_ID: "MkU3OEVBNTcwNTJENDM2Qk"
      KAFKA_NODE_ID: 1
      KAFKA_PROCESS_ROLES: broker,controller
      KAFKA_LISTENERS: PLAINTEXT://:19092,EXTERNAL://:9092,CONTROLLER://:9093
      KAFKA_ADVERTISED_LISTENERS: PLAINTEXT://kafka:19092,EXTERNAL://localhost:9092
      KAFKA_LISTENER_SECURITY_PROTOCOL_MAP: CONTROLLER:PLAINTEXT,PLAINTEXT:PLAINTEXT,EXTERNAL:PLAINTEXT
      KAFKA_CONTROLLER_QUORUM_VOTERS: 1@kafka:9093
      KAFKA_CONTROLLER_LISTENER_NAMES: CONTROLLER
      KAFKA_INTER_BROKER_LISTENER_NAME: PLAINTEXT
      KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR: 1
      KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR: 1
      KAFKA_TRANSACTION_STATE_LOG_MIN_ISR: 1
      KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS: 0
      KAFKA_AUTO_CREATE_TOPICS_ENABLE: "false"
      KAFKA_HEAP_OPTS: "-Xms256m -Xmx512m"
    ports:
      - "127.0.0.1:9092:9092"
    volumes:
      - kafkadata:/var/lib/kafka/data
    mem_limit: 1g
    healthcheck:
      test: ["CMD-SHELL", "/opt/kafka/bin/kafka-broker-api-versions.sh --bootstrap-server localhost:19092 > /dev/null 2>&1"]
      interval: 10s
      timeout: 10s
      retries: 20
      start_period: 20s

  kafka-init:
    image: apache/kafka:3.8.0
    profiles: ["tools"]
    depends_on:
      kafka:
        condition: service_healthy
    entrypoint: ["/bin/bash", "/scripts/create-topics.sh"]
    volumes:
      - ./kafka/create-topics.sh:/scripts/create-topics.sh:ro
    mem_limit: 256m
    restart: "no"
```

```yaml
volumes:
  pgdata:
  redisdata:
  kafkadata:
```

Auto topic creation is disabled on purpose: a typo in a topic name must fail loudly instead of silently creating a new topic.

- [ ] **Step 4: Update `make up` and `smoke`**

In `Makefile`, replace the `up` recipe with:

```make
up: env ## start the core profile, create Kafka topics, wait until healthy
> $(COMPOSE) --profile core up -d --wait
> $(COMPOSE) run --rm kafka-init
```

and append to `smoke`: `> bash tools/checks/kafka.sh`

- [ ] **Step 5: Run to verify it passes**

Run: `make up && make smoke`
Expected: `topics ready` is printed during `make up`; the Kafka section shows 5 topic lines, `seat.events has 6 partitions`, the round trip and the host listener all `ok`, ending `-> 8 passed, 0 failed`.

If Kafka never becomes healthy, run `make logs SVC=kafka` (Ctrl-C to stop). If memory is the problem on this machine, say so to the user; the fallback is Redpanda (not done in this plan).

- [ ] **Step 6: Commit**

```bash
git add -A
git commit -m "feat(infra): add single-node Kafka (KRaft) with event topics" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"
```

---

### Task 5: Keycloak realm, roles, clients and dev users

**Files:**
- Modify: `deploy/compose/docker-compose.yml`, `Makefile`
- Create: `deploy/compose/keycloak/realm/seatflow-realm.json`, `tools/keycloak/seed-dev-users.sh`, `tools/checks/keycloak.sh`

**Interfaces:**
- Produces: compose service `keycloak` on `127.0.0.1:8080` using the `keycloak` database; realm `seatflow` (issuer `http://localhost:8080/realms/seatflow`, pinned via `KC_HOSTNAME` so it is identical inside and outside the Docker network); realm roles `customer`, `admin`, `support`; clients `seatflow-site` (redirect `http://localhost:5173/*`), `seatflow-admin` (redirect `http://localhost:5174/*`, shorter sessions), both public with PKCE S256 required, and `seatflow-dev-cli` (dev-only password grant for checks and tests); every access token carries audience `seatflow-api`. Dev users `customer1`, `admin1`, `support1` with password `$DEV_USER_PASSWORD`, created by `make seed-dev-users`.
- Note: self-registration and default role assignment for new customers belong to the website sub-project; this task only seeds users explicitly.

- [ ] **Step 1: Write the failing check**

Create `tools/checks/keycloak.sh`:

```bash
#!/usr/bin/env bash
. "$(dirname "$0")/../lib.sh"
echo "keycloak:"

KC=http://localhost:8080
REALM_URL="$KC/realms/seatflow"
TOKEN_URL="$REALM_URL/protocol/openid-connect/token"

js() { node -e "$1"; }   # node is used for JSON/JWT decoding so the check needs no jq

issuer="$(curl -fsS "$REALM_URL/.well-known/openid-configuration" | js 'process.stdout.write(JSON.parse(require("fs").readFileSync(0,"utf8")).issuer)')"
assert_eq "realm issuer is pinned" "$REALM_URL" "$issuer"

# access_token_for <username>: password grant on the dev-only client
access_token_for() {
  curl -fsS -X POST "$TOKEN_URL" \
    -d grant_type=password -d client_id=seatflow-dev-cli \
    -d username="$1" -d password="$DEV_USER_PASSWORD" \
    | js 'process.stdout.write(JSON.parse(require("fs").readFileSync(0,"utf8")).access_token)'
}
# claim <jwt> <dot.path>: prints a claim value (arrays joined by commas)
claim() {
  echo "$1" | js '
    const t = require("fs").readFileSync(0,"utf8").trim().split(".")[1];
    const c = JSON.parse(Buffer.from(t,"base64url").toString());
    let v = process.argv[1].split(".").reduce((o,k)=>o==null?o:o[k], c);
    process.stdout.write(Array.isArray(v) ? v.join(",") : String(v));' "$2"
}

customer_token="$(access_token_for customer1)"
admin_token="$(access_token_for admin1)"
support_token="$(access_token_for support1)"

case ",$(claim "$customer_token" realm_access.roles)," in *,customer,*) ok "customer1 has role customer" ;; *) bad "customer1 lacks role customer" ;; esac
case ",$(claim "$customer_token" realm_access.roles)," in *,admin,*) bad "customer1 must not have role admin" ;; *) ok "customer1 does not have role admin" ;; esac
case ",$(claim "$admin_token" realm_access.roles)," in *,admin,*) ok "admin1 has role admin" ;; *) bad "admin1 lacks role admin" ;; esac
case ",$(claim "$support_token" realm_access.roles)," in *,support,*) ok "support1 has role support" ;; *) bad "support1 lacks role support" ;; esac

case ",$(claim "$customer_token" aud)," in *,seatflow-api,*) ok "access token audience includes seatflow-api" ;; *) bad "audience seatflow-api missing" ;; esac
assert_eq "token issuer matches realm" "$REALM_URL" "$(claim "$customer_token" iss)"

AUTH_URL="$REALM_URL/protocol/openid-connect/auth"
base="client_id=seatflow-site&response_type=code&scope=openid&redirect_uri=http%3A%2F%2Flocalhost%3A5173%2Fcallback"
no_pkce="$(curl -s -o /dev/null -w '%{http_code} %{redirect_url}' "$AUTH_URL?$base")"
case "$no_pkce" in *invalid_request*) ok "authorization without PKCE is rejected" ;; *) bad "PKCE not enforced ($no_pkce)" ;; esac
with_pkce="$(curl -s -o /dev/null -w '%{http_code}' "$AUTH_URL?$base&code_challenge=E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM&code_challenge_method=S256")"
assert_eq "authorization with PKCE S256 is accepted" "200" "$with_pkce"

finish
```

Run: `bash tools/checks/keycloak.sh`
Expected: FAIL (curl cannot connect).

- [ ] **Step 2: Write the realm file**

Create `deploy/compose/keycloak/realm/seatflow-realm.json`:

```json
{
  "realm": "seatflow",
  "enabled": true,
  "registrationAllowed": false,
  "accessTokenLifespan": 300,
  "ssoSessionIdleTimeout": 1800,
  "ssoSessionMaxLifespan": 36000,
  "roles": {
    "realm": [
      { "name": "customer", "description": "Ticket buyer" },
      { "name": "admin", "description": "Platform administrator (admin console)" },
      { "name": "support", "description": "Support agent (read-mostly, ticket scanning)" }
    ]
  },
  "clients": [
    {
      "clientId": "seatflow-site",
      "name": "SeatFlow customer site",
      "enabled": true,
      "publicClient": true,
      "standardFlowEnabled": true,
      "directAccessGrantsEnabled": false,
      "redirectUris": ["http://localhost:5173/*"],
      "webOrigins": ["http://localhost:5173"],
      "attributes": { "pkce.code.challenge.method": "S256" },
      "protocolMappers": [
        {
          "name": "seatflow-api-audience",
          "protocol": "openid-connect",
          "protocolMapper": "oidc-audience-mapper",
          "config": {
            "included.custom.audience": "seatflow-api",
            "id.token.claim": "false",
            "access.token.claim": "true"
          }
        }
      ]
    },
    {
      "clientId": "seatflow-admin",
      "name": "SeatFlow admin console",
      "enabled": true,
      "publicClient": true,
      "standardFlowEnabled": true,
      "directAccessGrantsEnabled": false,
      "redirectUris": ["http://localhost:5174/*"],
      "webOrigins": ["http://localhost:5174"],
      "attributes": {
        "pkce.code.challenge.method": "S256",
        "client.session.idle.timeout": "900",
        "client.session.max.lifespan": "7200"
      },
      "protocolMappers": [
        {
          "name": "seatflow-api-audience",
          "protocol": "openid-connect",
          "protocolMapper": "oidc-audience-mapper",
          "config": {
            "included.custom.audience": "seatflow-api",
            "id.token.claim": "false",
            "access.token.claim": "true"
          }
        }
      ]
    },
    {
      "clientId": "seatflow-dev-cli",
      "name": "DEV ONLY: password grant for local checks and tests",
      "enabled": true,
      "publicClient": true,
      "standardFlowEnabled": false,
      "directAccessGrantsEnabled": true,
      "protocolMappers": [
        {
          "name": "seatflow-api-audience",
          "protocol": "openid-connect",
          "protocolMapper": "oidc-audience-mapper",
          "config": {
            "included.custom.audience": "seatflow-api",
            "id.token.claim": "false",
            "access.token.claim": "true"
          }
        }
      ]
    }
  ]
}
```

- [ ] **Step 3: Add Keycloak to the compose file**

Add under `services:`:

```yaml
  keycloak:
    image: quay.io/keycloak/keycloak:26.0.7
    profiles: ["core"]
    command: ["start-dev", "--import-realm"]
    depends_on:
      postgres:
        condition: service_healthy
    environment:
      KC_BOOTSTRAP_ADMIN_USERNAME: ${KEYCLOAK_ADMIN}
      KC_BOOTSTRAP_ADMIN_PASSWORD: ${KEYCLOAK_ADMIN_PASSWORD}
      KC_DB: postgres
      KC_DB_URL: jdbc:postgresql://postgres:5432/keycloak
      KC_DB_USERNAME: keycloak
      KC_DB_PASSWORD: ${KEYCLOAK_DB_PASSWORD}
      KC_HOSTNAME: http://localhost:8080
      KC_HOSTNAME_BACKCHANNEL_DYNAMIC: "true"
      KC_HTTP_ENABLED: "true"
      KC_HEALTH_ENABLED: "true"
      JAVA_OPTS_KC_HEAP: "-Xms192m -Xmx640m"
    ports:
      - "127.0.0.1:8080:8080"
    volumes:
      - ./keycloak/realm:/opt/keycloak/data/import:ro
    mem_limit: 1g
    healthcheck:
      test: ["CMD-SHELL", "exec 3<>/dev/tcp/127.0.0.1/9000 && echo -e 'GET /health/ready HTTP/1.1\\r\\nHost: localhost\\r\\nConnection: close\\r\\n\\r\\n' >&3 && grep -q '\"status\": \"UP\"' <&3"]
      interval: 10s
      timeout: 5s
      retries: 30
      start_period: 60s
```

- [ ] **Step 4: Write the dev user seeding script**

Create `tools/keycloak/seed-dev-users.sh`. It is idempotent (re-running is safe):

```bash
#!/usr/bin/env bash
# Creates dev users customer1/admin1/support1 in realm seatflow. Dev only.
. "$(dirname "$0")/../lib.sh"

kcadm() { compose exec -T keycloak /opt/keycloak/bin/kcadm.sh "$@"; }

kcadm config credentials --server http://localhost:8080 --realm master \
  --user "$KEYCLOAK_ADMIN" --password "$KEYCLOAK_ADMIN_PASSWORD" >/dev/null

seed_user() { # username role
  local u="$1" role="$2"
  # create fails harmlessly if the user already exists
  kcadm create users -r seatflow -s "username=$u" -s enabled=true -s emailVerified=true \
    -s "email=$u@seatflow.local" -s "firstName=Dev" -s "lastName=$u" >/dev/null 2>&1 || true
  kcadm set-password -r seatflow --username "$u" --new-password "$DEV_USER_PASSWORD"
  kcadm add-roles -r seatflow --uusername "$u" --rolename "$role"
  echo "seeded $u ($role)"
}

seed_user customer1 customer
seed_user admin1 admin
seed_user support1 support
```

(`firstName`, `lastName` and `email` are required: Keycloak 24+ rejects direct grants for users with an incomplete profile.)

- [ ] **Step 5: Update Makefile**

Add `seed-dev-users` to `.PHONY`, add the target, make `up` call it, and add the check to `smoke`:

```make
seed-dev-users: ## create dev users customer1/admin1/support1 in Keycloak
> bash tools/keycloak/seed-dev-users.sh
```

Replace the `up` recipe with:

```make
up: env ## start the core profile, create topics and dev users
> $(COMPOSE) --profile core up -d --wait
> $(COMPOSE) run --rm kafka-init
> bash tools/keycloak/seed-dev-users.sh
```

Append to `smoke`: `> bash tools/checks/keycloak.sh`

- [ ] **Step 6: Run to verify it passes**

Run: `make up && make smoke`
Expected: Keycloak takes 40-90 seconds on first start; `seeded customer1 (customer)` etc. printed; the Keycloak section ends `-> 9 passed, 0 failed`.

If "authorization without PKCE is rejected" fails, print the actual response (`curl -s -o /dev/null -w '%{http_code} %{redirect_url}' "<auth url>"`), then adjust the assertion to whatever Keycloak 26 returns for a missing `code_challenge` (some versions return a 400 error page instead of a redirect). The requirement is only that the request without PKCE does not succeed; tell the user if you changed the assertion.

- [ ] **Step 7: Commit**

```bash
git add -A
git commit -m "feat(infra): add Keycloak realm with roles, PKCE clients and dev users" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"
```

---

### Task 6: Event envelope JSON Schema and shared fixtures

**Files:**
- Create: `libs/events/schema/envelope.v1.json`
- Create: `libs/events/fixtures/valid/seat-held.json`, `valid/system-actor.json`
- Create: `libs/events/fixtures/invalid/{missing-causation-id,bad-event-id,unknown-field,version-zero,bad-actor-role,payload-not-object,negative-seq,bad-timestamp}.json`

**Interfaces:**
- Produces: the contract file `libs/events/schema/envelope.v1.json` (draft 2020-12, `$id` `https://seatflow.dev/schemas/envelope.v1.json`, `additionalProperties: false` on the envelope, free-form `payload` object); fixture directories read by the Go test (Task 7) and the Java test (Task 9).

There is no test runner for this task alone; the fixtures are exercised by Tasks 7 and 9 (they must fail there before the bindings exist). Write the files exactly.

- [ ] **Step 1: Write the schema**

Create `libs/events/schema/envelope.v1.json`. Patterns are used alongside `format` so validation does not depend on a library enabling format assertions:

```json
{
  "$schema": "https://json-schema.org/draft/2020-12/schema",
  "$id": "https://seatflow.dev/schemas/envelope.v1.json",
  "title": "SeatFlow event envelope v1",
  "type": "object",
  "additionalProperties": false,
  "required": [
    "eventId", "type", "version", "producer", "occurredAt", "aggregateId",
    "aggregateSeq", "actor", "correlationId", "causationId", "traceId", "payload"
  ],
  "properties": {
    "eventId": {
      "type": "string",
      "format": "uuid",
      "pattern": "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$"
    },
    "type": { "type": "string", "pattern": "^[A-Z][A-Za-z0-9]+$" },
    "version": { "type": "integer", "minimum": 1 },
    "producer": { "type": "string", "minLength": 1 },
    "occurredAt": {
      "type": "string",
      "format": "date-time",
      "pattern": "^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?(Z|[+-]\\d{2}:\\d{2})$"
    },
    "aggregateId": { "type": "string", "minLength": 1 },
    "aggregateSeq": { "type": "integer", "minimum": 0 },
    "actor": {
      "type": "object",
      "additionalProperties": false,
      "required": ["id", "role"],
      "properties": {
        "id": { "type": "string", "minLength": 1 },
        "role": { "enum": ["customer", "admin", "support", "system"] }
      }
    },
    "correlationId": { "type": "string", "minLength": 1 },
    "causationId": { "type": "string", "minLength": 1 },
    "traceId": { "type": "string", "minLength": 1 },
    "payload": { "type": "object" }
  }
}
```

- [ ] **Step 2: Write the valid fixtures**

`libs/events/fixtures/valid/seat-held.json`:

```json
{
  "eventId": "7c9e6679-7425-40de-944b-e07fc1f90ae7",
  "type": "SeatHeld",
  "version": 1,
  "producer": "seat-service",
  "occurredAt": "2026-12-06T10:15:30.123Z",
  "aggregateId": "show-1001",
  "aggregateSeq": 41,
  "actor": { "id": "user-77", "role": "customer" },
  "correlationId": "c-5f1e",
  "causationId": "req-9a2b",
  "traceId": "4bf92f3577b34da6a3ce929d0e0e4736",
  "payload": { "holdId": "h-1", "seatIds": ["A1", "A2"] }
}
```

`libs/events/fixtures/valid/system-actor.json`:

```json
{
  "eventId": "0b3f1c52-96a1-4a7e-8f0c-3d2a1b9c8e10",
  "type": "BookingExpired",
  "version": 2,
  "producer": "booking-service",
  "occurredAt": "2026-12-06T10:20:00+05:30",
  "aggregateId": "booking-55",
  "aggregateSeq": 0,
  "actor": { "id": "booking-sweeper", "role": "system" },
  "correlationId": "c-77aa",
  "causationId": "0b3f1c52-96a1-4a7e-8f0c-3d2a1b9c8e11",
  "traceId": "00f067aa0ba902b7e4f1a3b5c7d9e0f1",
  "payload": {}
}
```

- [ ] **Step 3: Write the invalid fixtures**

Each differs from `seat-held.json` by exactly one defect.

`invalid/missing-causation-id.json` (no `causationId`):

```json
{
  "eventId": "7c9e6679-7425-40de-944b-e07fc1f90ae7", "type": "SeatHeld", "version": 1,
  "producer": "seat-service", "occurredAt": "2026-12-06T10:15:30.123Z",
  "aggregateId": "show-1001", "aggregateSeq": 41,
  "actor": { "id": "user-77", "role": "customer" },
  "correlationId": "c-5f1e", "traceId": "4bf92f3577b34da6a3ce929d0e0e4736",
  "payload": {}
}
```

`invalid/bad-event-id.json` (`"eventId": "not-a-uuid"`):

```json
{
  "eventId": "not-a-uuid", "type": "SeatHeld", "version": 1,
  "producer": "seat-service", "occurredAt": "2026-12-06T10:15:30.123Z",
  "aggregateId": "show-1001", "aggregateSeq": 41,
  "actor": { "id": "user-77", "role": "customer" },
  "correlationId": "c-5f1e", "causationId": "req-9a2b", "traceId": "4bf92f3577b34da6a3ce929d0e0e4736",
  "payload": {}
}
```

`invalid/unknown-field.json` (extra top-level `foo`):

```json
{
  "eventId": "7c9e6679-7425-40de-944b-e07fc1f90ae7", "type": "SeatHeld", "version": 1,
  "producer": "seat-service", "occurredAt": "2026-12-06T10:15:30.123Z",
  "aggregateId": "show-1001", "aggregateSeq": 41,
  "actor": { "id": "user-77", "role": "customer" },
  "correlationId": "c-5f1e", "causationId": "req-9a2b", "traceId": "4bf92f3577b34da6a3ce929d0e0e4736",
  "payload": {}, "foo": "bar"
}
```

`invalid/version-zero.json` (`"version": 0`):

```json
{
  "eventId": "7c9e6679-7425-40de-944b-e07fc1f90ae7", "type": "SeatHeld", "version": 0,
  "producer": "seat-service", "occurredAt": "2026-12-06T10:15:30.123Z",
  "aggregateId": "show-1001", "aggregateSeq": 41,
  "actor": { "id": "user-77", "role": "customer" },
  "correlationId": "c-5f1e", "causationId": "req-9a2b", "traceId": "4bf92f3577b34da6a3ce929d0e0e4736",
  "payload": {}
}
```

`invalid/bad-actor-role.json` (`"role": "superuser"`):

```json
{
  "eventId": "7c9e6679-7425-40de-944b-e07fc1f90ae7", "type": "SeatHeld", "version": 1,
  "producer": "seat-service", "occurredAt": "2026-12-06T10:15:30.123Z",
  "aggregateId": "show-1001", "aggregateSeq": 41,
  "actor": { "id": "user-77", "role": "superuser" },
  "correlationId": "c-5f1e", "causationId": "req-9a2b", "traceId": "4bf92f3577b34da6a3ce929d0e0e4736",
  "payload": {}
}
```

`invalid/payload-not-object.json` (`"payload": "text"`):

```json
{
  "eventId": "7c9e6679-7425-40de-944b-e07fc1f90ae7", "type": "SeatHeld", "version": 1,
  "producer": "seat-service", "occurredAt": "2026-12-06T10:15:30.123Z",
  "aggregateId": "show-1001", "aggregateSeq": 41,
  "actor": { "id": "user-77", "role": "customer" },
  "correlationId": "c-5f1e", "causationId": "req-9a2b", "traceId": "4bf92f3577b34da6a3ce929d0e0e4736",
  "payload": "text"
}
```

`invalid/negative-seq.json` (`"aggregateSeq": -1`):

```json
{
  "eventId": "7c9e6679-7425-40de-944b-e07fc1f90ae7", "type": "SeatHeld", "version": 1,
  "producer": "seat-service", "occurredAt": "2026-12-06T10:15:30.123Z",
  "aggregateId": "show-1001", "aggregateSeq": -1,
  "actor": { "id": "user-77", "role": "customer" },
  "correlationId": "c-5f1e", "causationId": "req-9a2b", "traceId": "4bf92f3577b34da6a3ce929d0e0e4736",
  "payload": {}
}
```

`invalid/bad-timestamp.json` (`"occurredAt": "2026-12-06 10:15:30"`, no `T`, no zone):

```json
{
  "eventId": "7c9e6679-7425-40de-944b-e07fc1f90ae7", "type": "SeatHeld", "version": 1,
  "producer": "seat-service", "occurredAt": "2026-12-06 10:15:30",
  "aggregateId": "show-1001", "aggregateSeq": 41,
  "actor": { "id": "user-77", "role": "customer" },
  "correlationId": "c-5f1e", "causationId": "req-9a2b", "traceId": "4bf92f3577b34da6a3ce929d0e0e4736",
  "payload": {}
}
```

- [ ] **Step 4: Sanity-check the JSON parses**

Run: `for f in libs/events/schema/*.json libs/events/fixtures/*/*.json; do node -e 'JSON.parse(require("fs").readFileSync(process.argv[1],"utf8"))' "$f" || echo "BAD $f"; done`
Expected: no output (all files are well-formed JSON).

- [ ] **Step 5: Commit**

```bash
git add -A
git commit -m "feat(events): add envelope v1 JSON Schema and shared valid/invalid fixtures" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"
```

---

### Task 7: Go binding for the envelope

**Files:**
- Create: `libs/events/go.mod`, `libs/events/schema.go`, `libs/events/envelope.go`, `libs/events/envelope_test.go`
- Modify: `Makefile`

**Interfaces:**
- Consumes: `libs/events/schema/envelope.v1.json`, `libs/events/fixtures/*`.
- Produces (package `events`, import path `seatflow/libs/events`): `type Actor struct{ ID, Role string }`; `type Envelope struct{ EventID string; Type string; Version int; Producer string; OccurredAt time.Time; AggregateID string; AggregateSeq int64; Actor Actor; CorrelationID, CausationID, TraceID string; Payload json.RawMessage }`; `func Validate(raw []byte) error`; `func Parse(raw []byte) (Envelope, error)`. Make targets `test`, `test-go`, `lint`.
- Dependency reason: `github.com/santhosh-tekuri/jsonschema/v5` because the Go standard library has no JSON Schema validator and the schema is the contract.

- [ ] **Step 1: Initialise the module**

Run:

```bash
cd libs/events
cat > go.mod <<'EOF'
module seatflow/libs/events

go 1.23
EOF
cd ../..
```

- [ ] **Step 2: Write the failing test**

Create `libs/events/envelope_test.go`:

```go
package events

import (
	"os"
	"path/filepath"
	"testing"
	"time"
)

func fixtureFiles(t *testing.T, dir string) []string {
	t.Helper()
	files, err := filepath.Glob(filepath.Join("fixtures", dir, "*.json"))
	if err != nil {
		t.Fatalf("glob fixtures/%s: %v", dir, err)
	}
	if len(files) == 0 {
		t.Fatalf("no fixtures found in fixtures/%s (a vacuous pass is not allowed)", dir)
	}
	return files
}

func TestValidFixturesPass(t *testing.T) {
	for _, f := range fixtureFiles(t, "valid") {
		f := f
		t.Run(filepath.Base(f), func(t *testing.T) {
			raw, err := os.ReadFile(f)
			if err != nil {
				t.Fatal(err)
			}
			if err := Validate(raw); err != nil {
				t.Fatalf("expected valid, got: %v", err)
			}
		})
	}
}

func TestInvalidFixturesRejected(t *testing.T) {
	for _, f := range fixtureFiles(t, "invalid") {
		f := f
		t.Run(filepath.Base(f), func(t *testing.T) {
			raw, err := os.ReadFile(f)
			if err != nil {
				t.Fatal(err)
			}
			if err := Validate(raw); err == nil {
				t.Fatal("expected a validation error, got nil")
			}
		})
	}
}

func TestValidateRejectsMalformedJSON(t *testing.T) {
	if err := Validate([]byte(`{not json`)); err == nil {
		t.Fatal("expected an error for malformed JSON")
	}
}

func TestParseExposesFields(t *testing.T) {
	raw, err := os.ReadFile(filepath.Join("fixtures", "valid", "seat-held.json"))
	if err != nil {
		t.Fatal(err)
	}
	env, err := Parse(raw)
	if err != nil {
		t.Fatalf("Parse: %v", err)
	}
	if env.Type != "SeatHeld" || env.Version != 1 || env.Producer != "seat-service" {
		t.Errorf("unexpected header fields: %+v", env)
	}
	if env.AggregateID != "show-1001" || env.AggregateSeq != 41 {
		t.Errorf("unexpected aggregate fields: %+v", env)
	}
	if env.Actor.ID != "user-77" || env.Actor.Role != "customer" {
		t.Errorf("unexpected actor: %+v", env.Actor)
	}
	if env.CausationID != "req-9a2b" || env.CorrelationID != "c-5f1e" {
		t.Errorf("unexpected tracing ids: %+v", env)
	}
	want := time.Date(2026, 12, 6, 10, 15, 30, 123000000, time.UTC)
	if !env.OccurredAt.Equal(want) {
		t.Errorf("OccurredAt = %v, want %v", env.OccurredAt, want)
	}
	if string(env.Payload) == "" {
		t.Error("payload should be preserved as raw JSON")
	}
}

func TestParseRejectsInvalid(t *testing.T) {
	raw, err := os.ReadFile(filepath.Join("fixtures", "invalid", "bad-actor-role.json"))
	if err != nil {
		t.Fatal(err)
	}
	if _, err := Parse(raw); err == nil {
		t.Fatal("Parse must reject an invalid envelope")
	}
}
```

- [ ] **Step 3: Run the test to verify it fails**

Run: `cd libs/events && go test ./... ; cd ../..`
Expected: FAIL to compile with `undefined: Validate` and `undefined: Parse`.

- [ ] **Step 4: Implement schema loading and validation**

Create `libs/events/schema.go`:

```go
package events

import (
	"bytes"
	_ "embed"
	"encoding/json"
	"fmt"
	"sync"

	"github.com/santhosh-tekuri/jsonschema/v5"
)

const envelopeSchemaURL = "https://seatflow.dev/schemas/envelope.v1.json"

//go:embed schema/envelope.v1.json
var envelopeSchemaJSON []byte

var (
	compileOnce    sync.Once
	envelopeSchema *jsonschema.Schema
	compileErr     error
)

func compiledSchema() (*jsonschema.Schema, error) {
	compileOnce.Do(func() {
		c := jsonschema.NewCompiler()
		c.Draft = jsonschema.Draft2020
		if err := c.AddResource(envelopeSchemaURL, bytes.NewReader(envelopeSchemaJSON)); err != nil {
			compileErr = err
			return
		}
		envelopeSchema, compileErr = c.Compile(envelopeSchemaURL)
	})
	return envelopeSchema, compileErr
}

// Validate checks raw JSON against the v1 envelope schema.
func Validate(raw []byte) error {
	sch, err := compiledSchema()
	if err != nil {
		return fmt.Errorf("compile envelope schema: %w", err)
	}
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.UseNumber()
	var doc any
	if err := dec.Decode(&doc); err != nil {
		return fmt.Errorf("invalid JSON: %w", err)
	}
	if err := sch.Validate(doc); err != nil {
		return fmt.Errorf("envelope invalid: %w", err)
	}
	return nil
}
```

Create `libs/events/envelope.go`:

```go
// Package events holds the SeatFlow event envelope contract and its Go binding.
package events

import (
	"encoding/json"
	"fmt"
	"time"
)

// Actor identifies who caused an event. Role is one of customer, admin, support, system.
type Actor struct {
	ID   string `json:"id"`
	Role string `json:"role"`
}

// Envelope is the versioned wrapper carried by every Kafka event.
type Envelope struct {
	EventID       string          `json:"eventId"`
	Type          string          `json:"type"`
	Version       int             `json:"version"`
	Producer      string          `json:"producer"`
	OccurredAt    time.Time       `json:"occurredAt"`
	AggregateID   string          `json:"aggregateId"`
	AggregateSeq  int64           `json:"aggregateSeq"`
	Actor         Actor           `json:"actor"`
	CorrelationID string          `json:"correlationId"`
	CausationID   string          `json:"causationId"`
	TraceID       string          `json:"traceId"`
	Payload       json.RawMessage `json:"payload"`
}

// Parse validates raw against the envelope schema and decodes it.
func Parse(raw []byte) (Envelope, error) {
	if err := Validate(raw); err != nil {
		return Envelope{}, err
	}
	var env Envelope
	if err := json.Unmarshal(raw, &env); err != nil {
		return Envelope{}, fmt.Errorf("decode envelope: %w", err)
	}
	return env, nil
}
```

- [ ] **Step 5: Fetch the dependency and run the tests**

Run: `cd libs/events && go mod tidy && go test ./... -v ; cd ../..`
Expected: PASS. `go.sum` is created; subtests `seat-held.json` and `system-actor.json` pass, and all eight invalid fixtures are reported as rejected.

If an invalid fixture is *accepted*, the schema is too loose: fix `envelope.v1.json`, never the test.

- [ ] **Step 6: Add Make targets**

In `Makefile`, add `test test-go test-java lint` to `.PHONY` and append:

```make
test: test-go test-java ## run unit tests in every module
test-go:
> cd libs/events && go test $(RACE) ./...

test-java:
> mvn -B -q -f libs/events/java/pom.xml test

lint: ## gofmt, go vet, shell syntax and compose validation
> cd libs/events && go vet ./... && test -z "$$(gofmt -l .)"
> bash -n tools/lib.sh tools/checks/*.sh tools/keycloak/*.sh tools/schema-compat.sh
> $(COMPOSE) --profile core --profile tools config -q
```

(`tools/schema-compat.sh` is created in Task 8; `make lint` is first run at the end of Task 8.)

- [ ] **Step 7: Verify and commit**

Run: `make test-go`
Expected: PASS (use `make test-go RACE=` if there is no C compiler).

```bash
git add -A
git commit -m "feat(events): Go envelope binding validated against the shared schema fixtures" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"
```

---

### Task 8: Schema compatibility checker

**Files:**
- Create: `libs/events/compat/compat.go`, `libs/events/compat/compat_test.go`
- Create: `libs/events/cmd/schemacheck/main.go`, `tools/schema-compat.sh`
- Modify: `Makefile`

**Interfaces:**
- Produces: `compat.Check(oldRaw, newRaw []byte) ([]string, error)` returning human-readable violations (empty slice means backward compatible); CLI `schemacheck -base <dir> -new <dir>` exiting 1 on any violation or removed schema file; `tools/schema-compat.sh [baseRef]` (default `origin/main`) comparing `libs/events/schema` to a git ref; Make target `schema-compat`.
- Rules (conservative, documented in the code): removing a property, changing a `type`, adding a new required property, narrowing or adding an `enum`, closing `additionalProperties`, raising a minimum bound or lowering a maximum bound, adding or changing a `pattern` are all violations. Adding an optional property or widening an enum is allowed.

- [ ] **Step 1: Write the failing test**

Create `libs/events/compat/compat_test.go`:

```go
package compat

import (
	"strings"
	"testing"
)

const base = `{
  "type": "object",
  "required": ["a"],
  "properties": {
    "a": {"type": "string", "minLength": 1},
    "b": {"enum": ["x", "y"]},
    "n": {"type": "object", "properties": {"inner": {"type": "integer", "minimum": 0}}}
  }
}`

func TestCheck(t *testing.T) {
	tests := []struct {
		name       string
		newSchema  string
		wantSubstr string // empty means compatible
	}{
		{"identical", base, ""},
		{"add optional property", `{"type":"object","required":["a"],"properties":{"a":{"type":"string","minLength":1},"b":{"enum":["x","y"]},"n":{"type":"object","properties":{"inner":{"type":"integer","minimum":0}}},"c":{"type":"string"}}}`, ""},
		{"widen enum", `{"type":"object","required":["a"],"properties":{"a":{"type":"string","minLength":1},"b":{"enum":["x","y","z"]},"n":{"type":"object","properties":{"inner":{"type":"integer","minimum":0}}}}}`, ""},
		{"remove property", `{"type":"object","required":["a"],"properties":{"a":{"type":"string","minLength":1},"n":{"type":"object","properties":{"inner":{"type":"integer","minimum":0}}}}}`, "property removed"},
		{"add required property", `{"type":"object","required":["a","b"],"properties":{"a":{"type":"string","minLength":1},"b":{"enum":["x","y"]},"n":{"type":"object","properties":{"inner":{"type":"integer","minimum":0}}}}}`, "required"},
		{"change type", `{"type":"object","required":["a"],"properties":{"a":{"type":"integer","minLength":1},"b":{"enum":["x","y"]},"n":{"type":"object","properties":{"inner":{"type":"integer","minimum":0}}}}}`, "type changed"},
		{"narrow enum", `{"type":"object","required":["a"],"properties":{"a":{"type":"string","minLength":1},"b":{"enum":["x"]},"n":{"type":"object","properties":{"inner":{"type":"integer","minimum":0}}}}}`, "enum"},
		{"add enum where none existed", `{"type":"object","required":["a"],"properties":{"a":{"type":"string","minLength":1,"enum":["q"]},"b":{"enum":["x","y"]},"n":{"type":"object","properties":{"inner":{"type":"integer","minimum":0}}}}}`, "enum"},
		{"close additionalProperties", `{"type":"object","additionalProperties":false,"required":["a"],"properties":{"a":{"type":"string","minLength":1},"b":{"enum":["x","y"]},"n":{"type":"object","properties":{"inner":{"type":"integer","minimum":0}}}}}`, "additionalProperties"},
		{"raise minimum", `{"type":"object","required":["a"],"properties":{"a":{"type":"string","minLength":1},"b":{"enum":["x","y"]},"n":{"type":"object","properties":{"inner":{"type":"integer","minimum":5}}}}}`, "minimum"},
		{"add maxLength", `{"type":"object","required":["a"],"properties":{"a":{"type":"string","minLength":1,"maxLength":10},"b":{"enum":["x","y"]},"n":{"type":"object","properties":{"inner":{"type":"integer","minimum":0}}}}}`, "maxLength"},
		{"add pattern", `{"type":"object","required":["a"],"properties":{"a":{"type":"string","minLength":1,"pattern":"^x"},"b":{"enum":["x","y"]},"n":{"type":"object","properties":{"inner":{"type":"integer","minimum":0}}}}}`, "pattern"},
		{"nested property removed", `{"type":"object","required":["a"],"properties":{"a":{"type":"string","minLength":1},"b":{"enum":["x","y"]},"n":{"type":"object","properties":{}}}}`, "n.inner: property removed"},
	}
	for _, tc := range tests {
		tc := tc
		t.Run(tc.name, func(t *testing.T) {
			violations, err := Check([]byte(base), []byte(tc.newSchema))
			if err != nil {
				t.Fatalf("Check error: %v", err)
			}
			if tc.wantSubstr == "" {
				if len(violations) != 0 {
					t.Fatalf("expected compatible, got violations: %v", violations)
				}
				return
			}
			joined := strings.Join(violations, "\n")
			if !strings.Contains(joined, tc.wantSubstr) {
				t.Fatalf("expected a violation containing %q, got: %v", tc.wantSubstr, violations)
			}
		})
	}
}

func TestCheckRejectsBadJSON(t *testing.T) {
	if _, err := Check([]byte(`{`), []byte(`{}`)); err == nil {
		t.Fatal("expected error for malformed old schema")
	}
	if _, err := Check([]byte(`{}`), []byte(`{`)); err == nil {
		t.Fatal("expected error for malformed new schema")
	}
}
```

- [ ] **Step 2: Run to verify it fails**

Run: `cd libs/events && go test ./compat/ ; cd ../..`
Expected: FAIL to compile (`undefined: Check`).

- [ ] **Step 3: Implement the checker**

Create `libs/events/compat/compat.go`:

```go
// Package compat decides whether a JSON Schema change is backward compatible
// for the subset of keywords SeatFlow event schemas use. It is deliberately
// conservative: anything that could make a previously valid document invalid
// is reported as a violation.
package compat

import (
	"encoding/json"
	"fmt"
	"reflect"
	"sort"
)

// Check compares an old schema with a new one and returns the list of
// backward-incompatible changes. An empty slice means compatible.
func Check(oldRaw, newRaw []byte) ([]string, error) {
	var oldDoc, newDoc map[string]any
	if err := json.Unmarshal(oldRaw, &oldDoc); err != nil {
		return nil, fmt.Errorf("old schema: %w", err)
	}
	if err := json.Unmarshal(newRaw, &newDoc); err != nil {
		return nil, fmt.Errorf("new schema: %w", err)
	}
	var out []string
	walk("$", oldDoc, newDoc, &out)
	return out, nil
}

func walk(path string, o, n map[string]any, out *[]string) {
	add := func(format string, args ...any) {
		*out = append(*out, path+": "+fmt.Sprintf(format, args...))
	}

	if !reflect.DeepEqual(o["type"], n["type"]) {
		add("type changed from %v to %v", o["type"], n["type"])
	}
	if !reflect.DeepEqual(o["pattern"], n["pattern"]) {
		add("pattern changed from %v to %v", o["pattern"], n["pattern"])
	}

	// properties: nothing may disappear; recurse into the ones that remain.
	oldProps, _ := o["properties"].(map[string]any)
	newProps, _ := n["properties"].(map[string]any)
	for _, name := range sortedKeys(oldProps) {
		newProp, ok := newProps[name]
		if !ok {
			*out = append(*out, fmt.Sprintf("%s.%s: property removed", path, name))
			continue
		}
		walkAny(path+"."+name, oldProps[name], newProp, out)
	}

	// required: no name may be newly required.
	oldReq := stringSet(o["required"])
	for _, name := range sortedSet(stringSet(n["required"])) {
		if !oldReq[name] {
			add("%q became required", name)
		}
	}

	// enum: values may only be added, and an enum may not appear where none existed.
	oldEnum, oldHasEnum := o["enum"].([]any)
	newEnum, newHasEnum := n["enum"].([]any)
	switch {
	case newHasEnum && !oldHasEnum:
		add("enum added where none existed")
	case oldHasEnum && newHasEnum:
		for _, v := range oldEnum {
			if !containsValue(newEnum, v) {
				add("enum value %v removed", v)
			}
		}
	}

	// additionalProperties: may not be closed.
	if isFalse(n["additionalProperties"]) && !isFalse(o["additionalProperties"]) {
		add("additionalProperties closed")
	}

	// bounds: minimums may not rise, maximums may not fall; neither may be introduced.
	for _, k := range []string{"minimum", "minLength", "minItems"} {
		nv, nHas := num(n, k)
		ov, oHas := num(o, k)
		if nHas && (!oHas || nv > ov) {
			add("%s tightened (old %v, new %v)", k, ov, nv)
		}
	}
	for _, k := range []string{"maximum", "maxLength", "maxItems"} {
		nv, nHas := num(n, k)
		ov, oHas := num(o, k)
		if nHas && (!oHas || nv < ov) {
			add("%s tightened (old %v, new %v)", k, ov, nv)
		}
	}

	// array items
	if oi, ok := o["items"].(map[string]any); ok {
		if ni, ok := n["items"].(map[string]any); ok {
			walk(path+"[]", oi, ni, out)
		}
	}
}

func walkAny(path string, o, n any, out *[]string) {
	om, oOK := o.(map[string]any)
	nm, nOK := n.(map[string]any)
	if oOK && nOK {
		walk(path, om, nm, out)
		return
	}
	if !reflect.DeepEqual(o, n) {
		*out = append(*out, path+": schema changed shape")
	}
}

func num(m map[string]any, k string) (float64, bool) {
	v, ok := m[k].(float64)
	return v, ok
}

func isFalse(v any) bool {
	b, ok := v.(bool)
	return ok && !b
}

func containsValue(list []any, v any) bool {
	for _, x := range list {
		if reflect.DeepEqual(x, v) {
			return true
		}
	}
	return false
}

func stringSet(v any) map[string]bool {
	set := map[string]bool{}
	list, _ := v.([]any)
	for _, x := range list {
		if s, ok := x.(string); ok {
			set[s] = true
		}
	}
	return set
}

func sortedSet(set map[string]bool) []string {
	keys := make([]string, 0, len(set))
	for k := range set {
		keys = append(keys, k)
	}
	sort.Strings(keys)
	return keys
}

func sortedKeys(m map[string]any) []string {
	keys := make([]string, 0, len(m))
	for k := range m {
		keys = append(keys, k)
	}
	sort.Strings(keys)
	return keys
}
```

- [ ] **Step 4: Run to verify it passes**

Run: `cd libs/events && go test ./compat/ -v ; cd ../..`
Expected: PASS for all 13 table cases plus `TestCheckRejectsBadJSON`.

- [ ] **Step 5: Write the CLI**

Create `libs/events/cmd/schemacheck/main.go`:

```go
// Command schemacheck fails when schemas in -new are not backward compatible with -base.
package main

import (
	"flag"
	"fmt"
	"os"
	"path/filepath"

	"seatflow/libs/events/compat"
)

func main() {
	baseDir := flag.String("base", "", "directory with the baseline *.json schemas")
	newDir := flag.String("new", "", "directory with the candidate *.json schemas")
	flag.Parse()
	if *baseDir == "" || *newDir == "" {
		fmt.Fprintln(os.Stderr, "usage: schemacheck -base <dir> -new <dir>")
		os.Exit(2)
	}

	files, err := filepath.Glob(filepath.Join(*baseDir, "*.json"))
	if err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(2)
	}

	failed := false
	for _, baseFile := range files {
		name := filepath.Base(baseFile)
		oldRaw, err := os.ReadFile(baseFile)
		if err != nil {
			fmt.Fprintln(os.Stderr, err)
			os.Exit(2)
		}
		newRaw, err := os.ReadFile(filepath.Join(*newDir, name))
		if os.IsNotExist(err) {
			fmt.Printf("FAIL %s: schema file removed\n", name)
			failed = true
			continue
		}
		if err != nil {
			fmt.Fprintln(os.Stderr, err)
			os.Exit(2)
		}
		violations, err := compat.Check(oldRaw, newRaw)
		if err != nil {
			fmt.Fprintf(os.Stderr, "%s: %v\n", name, err)
			os.Exit(2)
		}
		if len(violations) == 0 {
			fmt.Printf("ok   %s\n", name)
			continue
		}
		failed = true
		for _, v := range violations {
			fmt.Printf("FAIL %s %s\n", name, v)
		}
	}
	if failed {
		fmt.Println("backward-incompatible schema change: add a new versioned schema file instead")
		os.Exit(1)
	}
}
```

- [ ] **Step 6: Write the git-baseline wrapper**

Create `tools/schema-compat.sh`:

```bash
#!/usr/bin/env bash
# Compares libs/events/schema against a git ref (default origin/main).
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"

BASE_REF="${1:-origin/main}"
SCHEMA_PATH="libs/events/schema"

if ! git cat-file -e "${BASE_REF}:${SCHEMA_PATH}" 2>/dev/null; then
  echo "schema-compat: no baseline at ${BASE_REF}:${SCHEMA_PATH}; nothing to compare"
  exit 0
fi

# Relative paths on purpose: avoids Git Bash -> Windows path translation problems.
rm -rf .tmp/schema-base
mkdir -p .tmp/schema-base
git archive "$BASE_REF" "$SCHEMA_PATH" | tar -x -C .tmp/schema-base
(cd libs/events && go run ./cmd/schemacheck -base "../../.tmp/schema-base/${SCHEMA_PATH}" -new schema)
```

Add to `Makefile` (and add `schema-compat` to `.PHONY`):

```make
schema-compat: ## fail on backward-incompatible event schema changes (BASE=origin/main)
> bash tools/schema-compat.sh $(or $(BASE),origin/main)
```

- [ ] **Step 7: Prove the end-to-end behavior**

The repo has commits but no `origin`; use `HEAD` as the baseline.

Run: `make schema-compat BASE=HEAD`
Expected: `ok   envelope.v1.json` (the working tree equals HEAD; if `HEAD` lacks the schema folder because it was not yet committed, commit first via Step 8 then re-run).

Now prove it fails on a breaking change. Run:

```bash
cp libs/events/schema/envelope.v1.json .tmp/envelope.bak
node -e 'const fs=require("fs");const p="libs/events/schema/envelope.v1.json";const j=JSON.parse(fs.readFileSync(p,"utf8"));delete j.properties.traceId;fs.writeFileSync(p,JSON.stringify(j,null,2))'
make schema-compat BASE=HEAD; echo "exit=$?"
cp .tmp/envelope.bak libs/events/schema/envelope.v1.json
git status --short libs/events/schema
```

Expected: `FAIL envelope.v1.json $.traceId: property removed`, the incompatibility message, `exit=2` from make (the Go tool exited 1), and `git status` prints nothing for the schema folder after restoring.

- [ ] **Step 8: Lint, commit**

Run: `make lint`
Expected: PASS (gofmt clean, vet clean, shell scripts parse, compose config valid). If `gofmt -l` lists files, run `gofmt -w libs/events` and re-run.

```bash
git add -A
git commit -m "feat(events): backward-compatibility checker for event schemas with git baseline wrapper" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"
```

---

### Task 9: Java binding for the envelope

**Files:**
- Create: `libs/events/java/pom.xml`
- Create: `libs/events/java/src/main/java/dev/seatflow/events/{Actor,Envelope,InvalidEnvelopeException,EnvelopeValidator}.java`
- Create: `libs/events/java/src/test/java/dev/seatflow/events/EnvelopeValidatorTest.java`

**Interfaces:**
- Consumes: `libs/events/schema/` (packaged as classpath `schema/`) and `libs/events/fixtures/` (test classpath `fixtures/`), via Maven resource directories.
- Produces (package `dev.seatflow.events`): `record Actor(String id, String role)`; `record Envelope(String eventId, String type, int version, String producer, Instant occurredAt, String aggregateId, long aggregateSeq, Actor actor, String correlationId, String causationId, String traceId, JsonNode payload)`; `EnvelopeValidator.validate(String json): List<String>` (empty means valid) and `EnvelopeValidator.parse(String json): Envelope` (throws `InvalidEnvelopeException` carrying the error list).
- Dependency reasons: `jackson-databind` + `jackson-datatype-jsr310` (JSON and `Instant`), `com.networknt:json-schema-validator` (the JSON Schema validator for Java), JUnit 5 (tests).
- Build tool: Maven (installed locally; Gradle is not). No wrapper yet.

- [ ] **Step 1: Write the POM**

Create `libs/events/java/pom.xml`:

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
  <modelVersion>4.0.0</modelVersion>

  <groupId>dev.seatflow</groupId>
  <artifactId>seatflow-events</artifactId>
  <version>0.1.0-SNAPSHOT</version>
  <name>seatflow-events</name>

  <properties>
    <maven.compiler.release>21</maven.compiler.release>
    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
    <jackson.version>2.17.2</jackson.version>
  </properties>

  <dependencies>
    <dependency>
      <groupId>com.fasterxml.jackson.core</groupId>
      <artifactId>jackson-databind</artifactId>
      <version>${jackson.version}</version>
    </dependency>
    <dependency>
      <groupId>com.fasterxml.jackson.datatype</groupId>
      <artifactId>jackson-datatype-jsr310</artifactId>
      <version>${jackson.version}</version>
    </dependency>
    <dependency>
      <groupId>com.networknt</groupId>
      <artifactId>json-schema-validator</artifactId>
      <version>1.5.1</version>
    </dependency>
    <dependency>
      <groupId>org.junit.jupiter</groupId>
      <artifactId>junit-jupiter</artifactId>
      <version>5.10.3</version>
      <scope>test</scope>
    </dependency>
  </dependencies>

  <build>
    <resources>
      <resource>
        <directory>../schema</directory>
        <targetPath>schema</targetPath>
      </resource>
    </resources>
    <testResources>
      <testResource>
        <directory>../fixtures</directory>
        <targetPath>fixtures</targetPath>
      </testResource>
    </testResources>
    <plugins>
      <plugin>
        <groupId>org.apache.maven.plugins</groupId>
        <artifactId>maven-surefire-plugin</artifactId>
        <version>3.2.5</version>
      </plugin>
    </plugins>
  </build>
</project>
```

- [ ] **Step 2: Write the failing test**

Create `libs/events/java/src/test/java/dev/seatflow/events/EnvelopeValidatorTest.java`:

```java
package dev.seatflow.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class EnvelopeValidatorTest {

    private static List<Path> fixtures(String dir) throws Exception {
        URL url = EnvelopeValidatorTest.class.getResource("/fixtures/" + dir);
        assertNotNull(url, "fixtures/" + dir + " must be on the test classpath");
        try (Stream<Path> files = Files.list(Path.of(url.toURI()))) {
            return files.filter(p -> p.toString().endsWith(".json")).sorted().toList();
        }
    }

    @Test
    void validFixturesPass() throws Exception {
        List<Path> files = fixtures("valid");
        assertFalse(files.isEmpty(), "a vacuous pass is not allowed");
        for (Path file : files) {
            List<String> errors = EnvelopeValidator.validate(Files.readString(file));
            assertEquals(List.of(), errors, file.getFileName().toString());
        }
    }

    @Test
    void invalidFixturesAreRejected() throws Exception {
        List<Path> files = fixtures("invalid");
        assertFalse(files.isEmpty(), "a vacuous pass is not allowed");
        for (Path file : files) {
            List<String> errors = EnvelopeValidator.validate(Files.readString(file));
            assertFalse(errors.isEmpty(), file.getFileName() + " should have been rejected");
        }
    }

    @Test
    void malformedJsonIsReportedNotThrown() {
        List<String> errors = EnvelopeValidator.validate("{not json");
        assertFalse(errors.isEmpty());
    }

    @Test
    void parseExposesFields() throws Exception {
        Path file = fixtures("valid").stream()
                .filter(p -> p.getFileName().toString().equals("seat-held.json"))
                .findFirst().orElseThrow();
        Envelope env = EnvelopeValidator.parse(Files.readString(file));
        assertEquals("SeatHeld", env.type());
        assertEquals(1, env.version());
        assertEquals("seat-service", env.producer());
        assertEquals("show-1001", env.aggregateId());
        assertEquals(41L, env.aggregateSeq());
        assertEquals("user-77", env.actor().id());
        assertEquals("customer", env.actor().role());
        assertEquals("req-9a2b", env.causationId());
        assertEquals(Instant.parse("2026-12-06T10:15:30.123Z"), env.occurredAt());
        assertTrue(env.payload().isObject());
    }

    @Test
    void parseRejectsInvalidEnvelope() throws Exception {
        Path file = fixtures("invalid").stream()
                .filter(p -> p.getFileName().toString().equals("bad-actor-role.json"))
                .findFirst().orElseThrow();
        InvalidEnvelopeException ex = assertThrows(
                InvalidEnvelopeException.class, () -> EnvelopeValidator.parse(Files.readString(file)));
        assertFalse(ex.errors().isEmpty());
    }
}
```

- [ ] **Step 3: Run to verify it fails**

Run: `mvn -B -q -f libs/events/java/pom.xml test`
Expected: FAIL with compilation errors (`cannot find symbol EnvelopeValidator`, `Envelope`, `InvalidEnvelopeException`). The first run downloads dependencies and takes a minute.

- [ ] **Step 4: Implement the types**

Create `libs/events/java/src/main/java/dev/seatflow/events/Actor.java`:

```java
package dev.seatflow.events;

/** Who caused an event. Role is one of customer, admin, support, system. */
public record Actor(String id, String role) {}
```

Create `libs/events/java/src/main/java/dev/seatflow/events/Envelope.java`:

```java
package dev.seatflow.events;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;

/** Versioned wrapper carried by every Kafka event. Mirrors schema/envelope.v1.json. */
public record Envelope(
        String eventId,
        String type,
        int version,
        String producer,
        Instant occurredAt,
        String aggregateId,
        long aggregateSeq,
        Actor actor,
        String correlationId,
        String causationId,
        String traceId,
        JsonNode payload) {}
```

Create `libs/events/java/src/main/java/dev/seatflow/events/InvalidEnvelopeException.java`:

```java
package dev.seatflow.events;

import java.util.List;

/** Thrown by {@link EnvelopeValidator#parse(String)} when the JSON violates the envelope schema. */
public class InvalidEnvelopeException extends IllegalArgumentException {
    private final List<String> errors;

    public InvalidEnvelopeException(List<String> errors) {
        super("invalid event envelope: " + String.join("; ", errors));
        this.errors = List.copyOf(errors);
    }

    public List<String> errors() {
        return errors;
    }
}
```

Create `libs/events/java/src/main/java/dev/seatflow/events/EnvelopeValidator.java`:

```java
package dev.seatflow.events;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.List;

/** Validates and parses event envelopes against schema/envelope.v1.json. Thread-safe. */
public final class EnvelopeValidator {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true)
            .configure(DeserializationFeature.ADJUST_DATES_TO_CONTEXT_TIME_ZONE, false);

    private static final JsonSchema SCHEMA = loadSchema();

    private EnvelopeValidator() {}

    private static JsonSchema loadSchema() {
        JsonSchemaFactory factory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012);
        try (InputStream in = EnvelopeValidator.class.getResourceAsStream("/schema/envelope.v1.json")) {
            if (in == null) {
                throw new IllegalStateException("schema/envelope.v1.json is not on the classpath");
            }
            return factory.getSchema(in);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Returns the validation errors; an empty list means the document is a valid envelope. */
    public static List<String> validate(String json) {
        JsonNode tree;
        try {
            tree = MAPPER.readTree(json);
        } catch (JsonProcessingException e) {
            return List.of("invalid JSON: " + e.getOriginalMessage());
        }
        if (tree == null) {
            return List.of("invalid JSON: empty document");
        }
        return SCHEMA.validate(tree).stream().map(ValidationMessage::getMessage).sorted().toList();
    }

    /** Validates and decodes; throws {@link InvalidEnvelopeException} when invalid. */
    public static Envelope parse(String json) {
        List<String> errors = validate(json);
        if (!errors.isEmpty()) {
            throw new InvalidEnvelopeException(errors);
        }
        try {
            return MAPPER.readValue(json, Envelope.class);
        } catch (JsonProcessingException e) {
            throw new InvalidEnvelopeException(List.of("decode failed: " + e.getOriginalMessage()));
        }
    }
}
```

- [ ] **Step 5: Run to verify it passes**

Run: `mvn -B -q -f libs/events/java/pom.xml test`
Expected: PASS (5 tests, 0 failures). If `validFixturesPass` fails with a message about `occurredAt` pattern, double-check the double-escaped backslashes in the schema's `pattern`; if an invalid fixture is accepted, fix the schema (never the test) and re-run both the Go and Java suites.

- [ ] **Step 6: Run both bindings together and commit**

Run: `make test RACE=`
Expected: Go and Java suites both pass (drop `RACE=` if a C compiler is installed).

```bash
git add -A
git commit -m "feat(events): Java envelope binding validated against the shared schema fixtures" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"
```

---

### Task 10: CI skeleton (GitHub Actions)

**Files:**
- Create: `.github/workflows/ci.yml`

**Interfaces:**
- Consumes: `make` targets `lint`, `test-go`, `test-java`, `up`, `smoke`, `down`; `tools/schema-compat.sh`.
- Produces: jobs `go`, `java`, `schema-compat` (pull requests only), `compose-smoke`, `scan`.

- [ ] **Step 1: Write the workflow**

Create `.github/workflows/ci.yml`:

```yaml
name: ci

on:
  push:
    branches: [main]
  pull_request:

concurrency:
  group: ci-${{ github.ref }}
  cancel-in-progress: true

permissions:
  contents: read

jobs:
  go:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
      - uses: actions/setup-go@v5
        with:
          go-version-file: libs/events/go.mod
          cache-dependency-path: libs/events/go.sum
      - name: lint
        working-directory: libs/events
        run: |
          go vet ./...
          test -z "$(gofmt -l .)"
      - name: test (race)
        working-directory: libs/events
        run: go test -race ./...
      - name: govulncheck
        working-directory: libs/events
        run: go run golang.org/x/vuln/cmd/govulncheck@latest ./...

  java:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
      - uses: actions/setup-java@v4
        with:
          distribution: temurin
          java-version: "21"
          cache: maven
      - name: test
        run: mvn -B -f libs/events/java/pom.xml verify

  schema-compat:
    if: github.event_name == 'pull_request'
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
        with:
          fetch-depth: 0
      - uses: actions/setup-go@v5
        with:
          go-version-file: libs/events/go.mod
          cache-dependency-path: libs/events/go.sum
      - name: compare schemas with the target branch
        run: bash tools/schema-compat.sh "origin/${{ github.base_ref }}"

  compose-smoke:
    runs-on: ubuntu-latest
    timeout-minutes: 20
    steps:
      - uses: actions/checkout@v4
      - name: start the core stack
        run: make up
      - name: infrastructure smoke checks
        run: make smoke
      - name: dump logs on failure
        if: failure()
        run: docker compose -f deploy/compose/docker-compose.yml --profile core logs --no-color --tail=200
      - name: stop the stack
        if: always()
        run: make reset

  scan:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
      - name: Trivy filesystem scan (vulnerabilities and secrets)
        uses: aquasecurity/trivy-action@0.28.0
        with:
          scan-type: fs
          scanners: vuln,secret
          severity: HIGH,CRITICAL
          ignore-unfixed: true
          exit-code: "1"
```

- [ ] **Step 2: Validate what can be validated locally**

Run: `node -e 'console.log("yaml ok")' && docker run --rm -v "$PWD:/repo" -w /repo rhysd/actionlint:latest 2>&1 | tail -20`
Expected: no output from actionlint (no findings). If Docker cannot pull the image, say so; the workflow then remains unverified until the first push.

Do not claim CI passes: GitHub Actions cannot be run locally. The first push to GitHub is the real test; tell the user which jobs to look at.

- [ ] **Step 3: Commit**

```bash
git add -A
git commit -m "ci: add GitHub Actions skeleton (go, java, schema-compat, compose-smoke, scan)" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"
```

---

### Task 11: Documentation, CLAUDE.md sync and full verification

**Files:**
- Modify: `README.md`, `CLAUDE.md` (sections 6, 7 and 9 commands/layout), `docs/superpowers/specs/2026-12-06-booking-engine-design.md` (only if reality diverged)

**Interfaces:**
- Consumes: everything above.
- Produces: an accurate README quickstart and CLAUDE.md that matches the repository, plus a recorded memory measurement.

- [ ] **Step 1: Clean-slate full run**

Run: `make reset && make up && make smoke && make test RACE= && make lint && make schema-compat BASE=HEAD`
Expected: every command succeeds; the four smoke sections report `0 failed`. If any step fails, fix the cause (do not weaken a check) and re-run the whole sequence from `make reset`.

- [ ] **Step 2: Measure memory**

Run: `docker stats --no-stream --format "table {{.Name}}\t{{.MemUsage}}"`
Expected: four containers (postgres, redis, kafka, keycloak) with a combined usage well under 3.5 GB. Record the numbers for the README.

- [ ] **Step 3: Rewrite the README**

Replace `README.md` with the following, filling in the measured memory figures from Step 2 where marked `<measured>`:

````markdown
# SeatFlow

High-contention movie/event booking platform. Design: `docs/superpowers/specs/2026-12-06-booking-engine-design.md`.
Project rules for contributors and agents: `CLAUDE.md`.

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

Memory (core profile, measured with `docker stats`): <measured>.

## Layout

See `CLAUDE.md` section 6. The `obs` and `ledger` Compose profiles arrive in sub-projects 4 and 3.

## Event contract

`libs/events/schema/envelope.v1.json` is the contract. Go and Java bindings are tested against the same fixtures in
`libs/events/fixtures`. Run `make schema-compat` before opening a PR; backward-incompatible changes need a new schema version.
````

- [ ] **Step 4: Sync CLAUDE.md**

Open `CLAUDE.md` and make these edits (read the current text first; keep everything else):

1. Section 6 (repository layout): under `/libs` change the `events` line to
   `/events  JSON Schema envelope, fixtures, Go module (seatflow/libs/events), Java module (libs/events/java, Maven), schema compat checker`
   and add `/tools` entries `checks/ (infrastructure smoke checks), keycloak/ (dev user seeding), schema-compat.sh`.
2. Section 7 "Commands": replace the fenced command list with:

   ```
   make up            # core profile: Postgres, Redis, Kafka (+topics), Keycloak (+dev users)
   make down          # stop (keeps data)
   make reset         # stop and delete data volumes
   make smoke         # infrastructure checks (tools/checks/*.sh)
   make test          # Go + Java unit tests (RACE= to disable -race without a C compiler)
   make lint          # gofmt, go vet, shell syntax, compose validation
   make schema-compat # event schema backward-compatibility vs BASE (default origin/main)
   ```

   followed by: "Targets `up-obs`, `up-ledger`, `test-int`, `seed`, `loadtest`, `reconcile` are added by later sub-projects; do not stub them earlier."
3. Section 7 / per-language defaults: change "Gradle or Maven wrapper ... whichever the repo uses" to "Java: Maven (`mvn -B -f <module>/pom.xml verify`); no wrapper yet."
4. Add one line to section 7: "Makefile recipes use `.RECIPEPREFIX := >` (not tabs); run `make` from Git Bash."

- [ ] **Step 5: Compare the spec with reality**

Check that nothing built contradicts `docs/superpowers/specs/2026-12-06-booking-engine-design.md` section 13 sub-project 1. If something diverged (for example Redpanda was needed, or a topic name changed), edit the spec and list the divergence in the commit message; if nothing diverged, leave the spec untouched.

- [ ] **Step 6: Final commit**

```bash
git add -A
git commit -m "docs: README quickstart, CLAUDE.md commands and layout synced with the foundation" -m "Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>"
git log --oneline
```

Expected: eleven-ish commits, one per task, working tree clean (`git status --short` prints nothing).

Foundation is done when: `make reset && make up && make smoke && make test && make lint` passes from a clean state, the CI workflow file exists, and CLAUDE.md matches the repository. Next: write the Seat Ownership and Concurrency RFC (`docs/rfcs/`), then the sub-project 2 plan.
