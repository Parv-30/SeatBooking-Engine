SHELL := bash
.RECIPEPREFIX := >
.DEFAULT_GOAL := help

# SEATFLOW_PROJECT, SEATFLOW_ENV_FILE and SEATFLOW_COMPOSE_OVERRIDE select a second stack, as in tools/lib.sh.
# Every target that uses $(COMPOSE) follows them, but each on its own: whatever is left unset keeps its default, so
# set all three (e.g. `reset` with only SEATFLOW_ENV_FILE still acts on project seatflow).
COMPOSE = docker compose -f deploy/compose/docker-compose.yml $(if $(SEATFLOW_COMPOSE_OVERRIDE),-f "$(SEATFLOW_COMPOSE_OVERRIDE)") $(if $(SEATFLOW_PROJECT),-p "$(SEATFLOW_PROJECT)") $(if $(SEATFLOW_ENV_FILE),--env-file "$(SEATFLOW_ENV_FILE)")
ENV_PATH = $(or $(SEATFLOW_ENV_FILE),deploy/compose/.env)
# make test-e2e: its own throwaway project, env file and override, never the default stack
E2E_PROJECT ?= sf-e2e
E2E_ENV ?= $(CURDIR)/.tmp/e2e.env
# Compose and reconcile prefer these over the env file, so an exported one could point test-e2e at another stack.
E2E_CLEAR := POSTGRES_HOST POSTGRES_HOST_PORT POSTGRES_DB POSTGRES_USER POSTGRES_PASSWORD REDIS_ADDR REDIS_HOST_PORT \
  REDIS_PASSWORD KAFKA_HOST_PORT KEYCLOAK_HOST_PORT SEAT_HOST_PORT WAITING_ROOM_HOST_PORT BOOKING_HOST_PORT \
  PAYMENT_HOST_PORT NOTIFICATION_HOST_PORT AUDIT_HOST_PORT CATALOG_HOST_PORT GATEWAY_HOST_PORT GATEWAY_ALLOWED_ORIGINS FEED_ALLOWED_ORIGINS TMDB_API_KEY CATALOG_SEED_REPUBLISH MAILHOG_HOST_PORT GRAFANA_HOST_PORT PROMETHEUS_HOST_PORT SIM_PUBLIC_HOST_PORT RECONCILE_LEDGER_HOST_PORT \
  SEAT_DB_URL SEAT_APP_PASSWORD RECONCILE_DB_URL RECONCILE_DB_PASSWORD PROVIDER_API_URL PROVIDER_API_KEY \
  RESERVE_HARD_CAP
# The web targets keep the npm cache, Playwright browsers and temp files in the repo (gitignored) on a
# developer machine. In CI (CI is set) the tools' own locations are used.
DEV_CACHE := $(CURDIR)/.tmp/dev-cache
WEB_TARGETS := web-dev admin-dev web-check web-e2e
# private: web-e2e's prerequisites (env, web-env) must not inherit a TEMP that is only created in its recipe.
ifeq ($(CI),)
$(WEB_TARGETS): private export npm_config_cache := $(DEV_CACHE)/npm
$(WEB_TARGETS): private export PLAYWRIGHT_BROWSERS_PATH := $(DEV_CACHE)/ms-playwright
$(WEB_TARGETS): private export TEMP := $(DEV_CACHE)/tmp
$(WEB_TARGETS): private export TMP := $(DEV_CACHE)/tmp
$(WEB_TARGETS): private export TMPDIR := $(DEV_CACHE)/tmp
endif
RACE ?= -race
GO_MODULES := libs/events libs/platform services/seat services/waiting-room services/audit loadtest tools/reconcile tools/devkeys
APP_SERVICES := seat waiting-room booking payment notification audit catalog gateway

.PHONY: web-env web-dev admin-dev web-check web-e2etest-e2ee2e-run e2e-env e2e-guard help env up up-ledger up-realmail mail-guard up-obs smoke-obs down reset ps logs smoke smoke-ledger audit-demo seed-dev-users seed test test-go test-int test-java lint test-alerts schema-compat loadtest reconcile

help: ## list targets
> @grep -E '^[a-zA-Z0-9_-]+:.*## ' $(MAKEFILE_LIST) | awk -F':.*## ' '{printf "%-18s %s\n", $$1, $$2}'

env: ## create deploy/compose/.env (or SEATFLOW_ENV_FILE) if missing; add generated dev keys/secrets that are absent
> @test -f "$(ENV_PATH)" || { mkdir -p "$$(dirname "$(ENV_PATH)")" && cp deploy/compose/.env.example "$(ENV_PATH)"; }
> @f="$(ENV_PATH)"; \
>  [ -z "$$(tail -c1 "$$f")" ] || echo >> "$$f"; \
>  p=$$(grep -c '^ADMISSION_PRIVATE_KEY_B64=' "$$f" || true); b=$$(grep -c '^ADMISSION_PUBLIC_KEY_B64=' "$$f" || true); \
>  if [ "$$p" = 0 ] && [ "$$b" = 0 ]; then go run tools/devkeys/main.go >> "$$f"; \
>  elif [ "$$p" = 0 ] || [ "$$b" = 0 ]; then echo "ERROR: $$f has only one of ADMISSION_PRIVATE_KEY_B64 / ADMISSION_PUBLIC_KEY_B64; delete both lines and re-run make env" >&2; exit 1; fi; \
>  grep -q '^TICKET_KEYS_JSON_B64=' "$$f" || go run tools/devkeys/main.go -ticket >> "$$f"; \
>  grep -q '^AUDIT_CHECKPOINT_KEY_B64=' "$$f" || go run tools/devkeys/main.go -audit >> "$$f"; \
>  grep -q '^SVC_CLIENT_SECRET=' "$$f" || echo 'SVC_CLIENT_SECRET=change-me-dev-only-svc-secret' >> "$$f"; \
>  for s in booking payment notification; do v="$${s^^}_CLIENT_SECRET"; \
>    grep -q "^$$v=" "$$f" || echo "$$v=change-me-dev-only-$$s-client-secret" >> "$$f"; done; \
>  grep -q '^RECONCILE_DB_PASSWORD=' "$$f" || echo 'RECONCILE_DB_PASSWORD=change-me-dev-only-reconcile' >> "$$f"
# Ledger secrets are random and written only to .env. Never echo a value.
> @set -e; f="$(ENV_PATH)"; \
>  has() { grep -q "^$$1=" "$$f"; }; \
>  val() { sed -n "s/^$$1=//p" "$$f" | head -n 1 | tr -d '\r'; }; \
>  add() { has $$1 || printf '%s=%s\n' "$$1" "$$2" >> "$$f"; }; \
>  hex() { openssl rand -hex "$$1" | tr -d '\r\n'; }; \
>  pair() { if has $$1; then add $$2 "$$(val $$1)"; elif has $$2; then add $$1 "$$(val $$2)"; \
>    else x="$$(hex 32)"; add $$1 "$$3$$x"; add $$2 "$$3$$x"; fi; }; \
>  for v in GRAFANA_ADMIN_PASSWORD LEDGER_DB_OWNER_PASSWORD LEDGER_DB_APP_PASSWORD LEDGER_DB_SUPERUSER_PASSWORD SIM_DB_PASSWORD SIM_SERVICE_KEY; do \
>    has $$v || { x="$$(hex 32)"; add $$v "$$x"; }; done; \
>  pair PROVIDER_API_KEY LEDGER_MERCHANT_SECRET_KEYS sk_test_k1_; \
>  pair LEDGER_WEBHOOK_SECRETS PROVIDER_WEBHOOK_SECRETS whsec_; \
>  has LEDGER_PUBLISHABLE_KEY || { x="$$(hex 16)"; add LEDGER_PUBLISHABLE_KEY "pk_test_$$x"; }

up: env ## start the core profile (builds the service images), create topics and dev users
> $(COMPOSE) --profile core up -d --build --wait
> bash tools/keycloak/seed-dev-users.sh

up-ledger: env ## core plus the ledger profile (the payment provider), then dev users
> $(COMPOSE) --profile core --profile ledger up -d --build --wait
> bash tools/keycloak/seed-dev-users.sh

up-realmail: env ## core plus ledger, sending REAL mail through Gmail (GMAIL_* in .env); never for tests
> $(COMPOSE) -f deploy/compose/docker-compose.realmail.yml --profile core --profile ledger up -d --build --wait
> bash tools/keycloak/seed-dev-users.sh real

mail-guard: ## fail if the running stack sends real mail
> @bash tools/mail/require-mailhog.sh

up-obs: env ## core plus observability (tracing on); add --profile ledger by hand only if memory allows
> OTEL_ENDPOINT=http://otel-collector:4318 OTEL_JAVA_ENABLED=true GRAFANA_BASE_URL=http://localhost:$${GRAFANA_HOST_PORT:-3000} \
>   $(COMPOSE) --profile core --profile obs up -d --build --wait
> bash tools/keycloak/seed-dev-users.sh

seed-dev-users: ## create dev users customer1/customer2/admin1/support1 in Keycloak
> bash tools/keycloak/seed-dev-users.sh

seed: env ## create missing shows now and send every upcoming show to Seat again (make up first)
> bash tools/seed.sh

down: env ## stop the stack (data volumes are kept)
> $(COMPOSE) --profile core --profile ledger --profile obs down

reset: env ## stop the stack and DELETE all data volumes
> $(COMPOSE) --profile core --profile ledger --profile obs down -v

ps: env ## show container status
> $(COMPOSE) --profile core --profile ledger --profile obs ps

logs: env ## follow logs (use SVC=name for one service)
> $(COMPOSE) --profile core --profile ledger --profile obs logs -f $(SVC)

smoke: env mail-guard ## run infrastructure and service checks against the running stack
> bash tools/checks/postgres.sh
> bash tools/checks/redis.sh
> bash tools/checks/kafka.sh
> bash tools/checks/keycloak.sh
> bash tools/checks/seat.sh
> bash tools/checks/waiting-room.sh
> bash tools/checks/catalog.sh
> bash tools/checks/booking.sh
> bash tools/checks/payment.sh
> bash tools/checks/notification.sh
> bash tools/checks/audit.sh
> bash tools/checks/gateway.sh

smoke-obs: env ## observability checks against the running stack (make up-obs first)
> bash tools/checks/obs.sh

smoke-ledger: env ## payment provider checks against the running core + ledger stack (make up-ledger first)
> bash tools/checks/ledger.sh

# The publishable key, plus the site's addresses where the env file moves a port off the default the site assumes.
web-env: env ## write web/site/.env.local: the card simulator's publishable test key and any moved ports, nothing else
> @val() { sed -n "s/^$$1=//p" "$(ENV_PATH)" | head -n 1 | tr -d '\r'; }; \
>  k="$$(val LEDGER_PUBLISHABLE_KEY)"; [ -n "$$k" ] || { echo "LEDGER_PUBLISHABLE_KEY is missing" >&2; exit 1; }; \
>  { printf 'VITE_LEDGER_PUBLISHABLE_KEY=%s\n' "$$k"; \
>    p="$$(val GATEWAY_HOST_PORT)"; [ -z "$$p" ] || echo "VITE_API_URL=http://localhost:$$p"; \
>    p="$$(val KEYCLOAK_HOST_PORT)"; [ -z "$$p" ] || echo "VITE_KEYCLOAK_AUTHORITY=http://localhost:$$p/realms/seatflow"; \
>    p="$$(val SIM_PUBLIC_HOST_PORT)"; [ -z "$$p" ] || echo "VITE_TOKENIZE_URL=http://127.0.0.1:$$p"; } > web/site/.env.local

web-e2e: env web-env mail-guard ## Playwright sign-up, book and cancel flows on the real stack (make up-ledger seed first)
> mkdir -p "$(DEV_CACHE)/tmp"
> @p="$$(sed -n 's/^DEV_USER_PASSWORD=//p' "$(ENV_PATH)" | head -n 1 | tr -d '\r')"; \
>  m="$$(sed -n 's/^MAILHOG_HOST_PORT=//p' "$(ENV_PATH)" | head -n 1 | tr -d '\r')"; \
>  cd web/site && npm ci && npx playwright install chromium && DEV_USER_PASSWORD="$$p" MAILHOG_HOST_PORT="$$m" npm run e2e

web-dev: ## run the customer site on http://localhost:5173
> mkdir -p "$(DEV_CACHE)/tmp"
> cd web/site && npm ci && npm run dev

admin-dev: ## run the admin console on http://localhost:5174/admin/ (stop web-dev first: npm ci replaces its modules)
> mkdir -p "$(DEV_CACHE)/tmp"
> cd web/site && npm ci && npm run dev:admin

web-check: ## web lint, typecheck, unit tests and build
> mkdir -p "$(DEV_CACHE)/tmp"
> cd web/site && npm ci && npm run lint && npm run typecheck && npm test && npm run build

# The pinned Prometheus image of the obs profile also carries promtool.
PROMTOOL_IMAGE = $(shell sed -n 's/^ *image: \(prom\/prometheus:.*\)$$/\1/p' deploy/compose/docker-compose.yml)
test-alerts: ## promtool unit tests of the three alert rules (needs Docker)
> MSYS_NO_PATHCONV=1 docker run --rm -v "$(CURDIR)/deploy/compose/obs:/r:ro" -w /r --entrypoint promtool $(PROMTOOL_IMAGE) test rules alerts_test.yml

audit-demo: env ## show that a hand-edited audit row is caught (make up and make smoke first); HOLD=seconds keeps the edit
> bash tools/demo/audit-tamper.sh

test: test-go test-java ## run unit tests in every module
test-go:
> set -e; for m in $(GO_MODULES); do test -f $$m/go.mod || continue; echo "== $$m"; (cd $$m && go test $(RACE) ./...); done

test-int: env mail-guard ## integration tests against the running stack (make up first), then the Java ones (Testcontainers); Go packages run serially (-p 1) as they share one schema; the service containers are stopped meanwhile and restarted after
> set -e; \
>  running="$$($(COMPOSE) --profile core ps --status running --services $(APP_SERVICES) | tr '\r\n' '  ')"; \
>  if [ -n "$$(echo $$running)" ]; then echo "stopping $$running during the run (their sweeper, generation manager and relay would race the tests on the same Postgres/Redis)"; $(COMPOSE) --profile core stop $$running; fi; \
>  trap 'if [ -n "$$(echo $$running)" ]; then $(COMPOSE) --profile core up -d --wait $$running; fi' EXIT; \
>  for m in $(GO_MODULES); do test -f $$m/go.mod || continue; echo "== $$m"; (cd $$m && go test -tags integration -p 1 $(RACE) ./...); done
> mvn -B verify

test-java:
> mvn -B -q test

lint: env ## gofmt, go vet, shell syntax and compose validation
> set -e; for m in $(GO_MODULES); do test -f $$m/go.mod || continue; echo "== $$m"; (cd $$m && go vet ./... && test -z "$$(gofmt -l .)"); done
> bash -n tools/lib.sh tools/seed.sh tools/checks/*.sh tools/demo/*.sh tools/keycloak/*.sh tools/mail/*.sh tools/schema-compat.sh tests/chaos/*.sh deploy/compose/ledger-postgres/init/*.sh
> $(COMPOSE) --profile core --profile tools config -q
> $(COMPOSE) --profile core --profile ledger config -q
> $(COMPOSE) --profile core --profile obs config -q
# The rendered config holds secrets: it is only piped into grep, never printed.
> $(COMPOSE) --profile core --profile ledger config --services | grep -x ledger-service > /dev/null
> $(COMPOSE) --profile core --profile ledger config | grep -E '^ +LEDGER_API_LEGACY_ENABLED: "false"$$' > /dev/null
> ! $(COMPOSE) --profile core --profile ledger config | grep -E 'target: 8084$$' > /dev/null
> $(COMPOSE) -f deploy/compose/docker-compose.loadtest.yml --profile core config -q
> $(COMPOSE) -f deploy/compose/docker-compose.reconcile.yml --profile core --profile ledger config -q
> $(COMPOSE) -f deploy/compose/docker-compose.e2e.yml --profile core --profile ledger config -q
> $(COMPOSE) -f deploy/compose/docker-compose.chaos.yml --profile core --profile ledger config -q
> GMAIL_ADDRESS=lint@example.com GMAIL_APP_PASSWORD=lint $(COMPOSE) -f deploy/compose/docker-compose.realmail.yml --profile core config -q
> if docker info > /dev/null 2>&1; then $(MAKE) --no-print-directory test-alerts; else echo "Docker not available: alert rule tests skipped"; fi

test-e2e: ## end-to-end and contract tests plus reconcile on a throwaway stack (project sf-e2e); needs Docker, ~8 GB
> @case "$(E2E_PROJECT)" in sf-e2e*) ;; *) echo "E2E_PROJECT must start with sf-e2e: test-e2e deletes that project's volumes" >&2; exit 1 ;; esac
> @:$(if $(strip $(foreach v,$(E2E_CLEAR),$(findstring command line,$(origin $(v))))),$(error test-e2e takes its settings from E2E_ENV only; do not pass any of: $(E2E_CLEAR)))
> env $(addprefix -u ,$(E2E_CLEAR)) $(MAKE) --no-print-directory e2e-run "SEATFLOW_PROJECT=$(E2E_PROJECT)" "SEATFLOW_ENV_FILE=$(E2E_ENV)" "SEATFLOW_COMPOSE_OVERRIDE=deploy/compose/docker-compose.e2e.yml"

# Before anything writes to the env file: only an sf-e2e project, and never the default stack's env file.
e2e-guard:
> @case "$(SEATFLOW_PROJECT)" in sf-e2e*) ;; *) echo "run make test-e2e" >&2; exit 1 ;; esac
> @f="$(ENV_PATH)"; case "$${f##*/}" in *e2e*.env) ;; *) echo "E2E_ENV must be a file named like *e2e*.env, not $$f" >&2; exit 1 ;; esac; \
>  if [ "$$f" -ef deploy/compose/.env ]; then echo "E2E_ENV must not be deploy/compose/.env" >&2; exit 1; fi

# The e2e env file is a normal env file plus its own host ports, so it can sit beside the default stack.
e2e-env: e2e-guard env
> @f="$(ENV_PATH)"; for kv in POSTGRES_HOST_PORT=15432 REDIS_HOST_PORT=16379 KAFKA_HOST_PORT=19094 KEYCLOAK_HOST_PORT=18080 \
>  SEAT_HOST_PORT=18090 WAITING_ROOM_HOST_PORT=18091 BOOKING_HOST_PORT=18092 PAYMENT_HOST_PORT=18093 NOTIFICATION_HOST_PORT=18094 \
>  MAILHOG_HOST_PORT=18025 AUDIT_HOST_PORT=18096 CATALOG_HOST_PORT=18098 GATEWAY_HOST_PORT=18088 SIM_PUBLIC_HOST_PORT=18095 RECONCILE_LEDGER_HOST_PORT=18097; do \
>  grep -q "^$${kv%%=*}=" "$$f" || echo "$$kv" >> "$$f"; done

# "//audit" below: Git Bash would rewrite "/audit" into a Windows path; in the container both name the same file.
# Run through test-e2e only. The checkout flows are reconciled before the contract replay, which leaves provider
# charges that no booking owns (and SQL-arranged states) that reconciliation must report.
e2e-run: e2e-env
> @$(COMPOSE) --profile core --profile ledger config | grep -x "name: $(SEATFLOW_PROJECT)" > /dev/null || { echo "Compose did not resolve project $(SEATFLOW_PROJECT); stopping" >&2; exit 1; }
> $(COMPOSE) --profile core --profile ledger down -v --remove-orphans
> $(MAKE) --no-print-directory up-ledger
> mvn -B $(MAVEN_ARGS) -Pe2e -pl tests/e2e-checkout -am verify "-Dit.test=!ContractParityIT" -Dfailsafe.failIfNoSpecifiedTests=false
> $(COMPOSE) --profile core --profile ledger exec -T audit //audit -verify
> $(MAKE) --no-print-directory reconcile
> $(MAKE) --no-print-directory reconcile MONEY=1
> mvn -B $(MAVEN_ARGS) -Pe2e -pl tests/e2e-checkout -am verify -Dit.test=ContractParityIT   # no matching class is a failure

# make test-chaos: failure tests on their own throwaway project (sf-chaos*), env file and override, never the default stack.
# CHAOS_PASSES=3 runs the whole suite three times, each on a fresh stack; ONLY=redis|kafka|crash runs one scenario.
CHAOS_PROJECT ?= sf-chaos
CHAOS_ENV ?= $(CURDIR)/.tmp/chaos.env
CHAOS_PASSES ?= 1
.PHONY: test-chaos chaos-guard chaos-env chaos-run

test-chaos: ## Redis loss, Kafka outage and killed services on a throwaway stack (project sf-chaos, ~8 GB); CHAOS_PASSES=3, ONLY=redis|kafka|crash
> @case "$(CHAOS_PROJECT)" in sf-chaos*) ;; *) echo "CHAOS_PROJECT must start with sf-chaos: test-chaos wipes that project's volumes" >&2; exit 1 ;; esac
> @:$(if $(strip $(foreach v,$(E2E_CLEAR),$(findstring command line,$(origin $(v))))),$(error test-chaos takes its settings from CHAOS_ENV only; do not pass any of: $(E2E_CLEAR)))
> env $(addprefix -u ,$(E2E_CLEAR)) $(MAKE) --no-print-directory chaos-run "SEATFLOW_PROJECT=$(CHAOS_PROJECT)" "SEATFLOW_ENV_FILE=$(CHAOS_ENV)" "SEATFLOW_COMPOSE_OVERRIDE=deploy/compose/docker-compose.chaos.yml"

chaos-guard:
> @case "$(SEATFLOW_PROJECT)" in sf-chaos*) ;; *) echo "run make test-chaos" >&2; exit 1 ;; esac
> @f="$(ENV_PATH)"; case "$${f##*/}" in *chaos*.env) ;; *) echo "CHAOS_ENV must be a file named like *chaos*.env, not $$f" >&2; exit 1 ;; esac; \
>  if [ "$$f" -ef deploy/compose/.env ]; then echo "CHAOS_ENV must not be deploy/compose/.env" >&2; exit 1; fi

# Its own host ports (3xxxx), so it can sit beside the default stack and the e2e stack.
chaos-env: chaos-guard env
> @f="$(ENV_PATH)"; for kv in POSTGRES_HOST_PORT=35432 REDIS_HOST_PORT=36379 KAFKA_HOST_PORT=39094 KEYCLOAK_HOST_PORT=38080 \
>  SEAT_HOST_PORT=38090 WAITING_ROOM_HOST_PORT=38091 BOOKING_HOST_PORT=38092 PAYMENT_HOST_PORT=38093 NOTIFICATION_HOST_PORT=38094 \
>  MAILHOG_HOST_PORT=38025 AUDIT_HOST_PORT=38096 CATALOG_HOST_PORT=38098 GATEWAY_HOST_PORT=38088 SIM_PUBLIC_HOST_PORT=38095 RECONCILE_LEDGER_HOST_PORT=38097; do \
>  grep -q "^$${kv%%=*}=" "$$f" || echo "$$kv" >> "$$f"; done

# Run through test-chaos only: tests/chaos/run.sh starts the stack of each pass, runs the scenarios and reconciles after each.
chaos-run: chaos-env
> @$(COMPOSE) --profile core --profile ledger config | grep -x "name: $(SEATFLOW_PROJECT)" > /dev/null || { echo "Compose did not resolve project $(SEATFLOW_PROJECT); stopping" >&2; exit 1; }
> CHAOS_PASSES="$(CHAOS_PASSES)" ONLY="$(ONLY)" bash tests/chaos/run.sh

schema-compat: ## fail on backward-incompatible event schema changes (BASE=origin/main)
> bash tools/schema-compat.sh $(or $(BASE),origin/main)

loadtest: mail-guard ## k6 spike on the hot show (k6 runs outside Compose; needs the loadtest override up, a seeded show, see loadtest/README.md). SCRIPT=hot-show.js|waiting-room.js, VUS=, ...
> @command -v k6 >/dev/null || { echo "k6 is not installed (see https://grafana.com/docs/k6/latest/set-up/install-k6/); it runs outside Compose" >&2; exit 1; }
> @f=loadtest/.generated/users.json; if [ ! -f $$f ] || [ -n "$$(find $$f -mmin +90 2>/dev/null)" ]; then echo "minting loadtest tokens (users.json missing or older than 90 minutes)"; (cd loadtest && go run ./tokens); fi
> cd loadtest && k6 run $(or $(SCRIPT),hot-show.js)

# The binary is built and then run, not "go run", which turns every failure into exit 1: the tool exits 1 on
# a discrepancy and 2 when it could not run. It is built into .tmp/ (gitignored). MONEY=1 first publishes
# ledger-service on loopback, unless PROVIDER_API_URL (environment or env file) names another provider.
PUBLISH_LEDGER = grep -qs '^PROVIDER_API_URL=' "$(ENV_PATH)" || $(COMPOSE) -f deploy/compose/docker-compose.reconcile.yml --profile core --profile ledger up -d --no-deps --no-build --wait ledger-service

reconcile: $(if $(MONEY),$(if $(PROVIDER_API_URL)$(SEATFLOW_ENV_FILE),,env)) ## post-run check: seats (SHOW=id[,id]) or, with MONEY=1, money and bookings (K1-K10); exit 1 discrepancy, 2 could not run
> $(if $(MONEY),$(if $(PROVIDER_API_URL),,$(PUBLISH_LEDGER)))
> @go build -C tools/reconcile -o ../../.tmp/reconcile.exe . || exit 2; ./.tmp/reconcile.exe $(if $(MONEY),-money,$(if $(SHOW),-show $(SHOW),))
