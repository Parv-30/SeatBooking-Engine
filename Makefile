SHELL := bash
.RECIPEPREFIX := >
.DEFAULT_GOAL := help

COMPOSE := docker compose -f deploy/compose/docker-compose.yml
RACE ?= -race
GO_MODULES := libs/events libs/platform services/seat services/waiting-room loadtest tools/reconcile
APP_SERVICES := seat waiting-room booking payment notification

.PHONY: help env up down reset ps logs smoke seed-dev-users test test-go test-int test-java lint schema-compat loadtest reconcile

help: ## list targets
> @grep -E '^[a-zA-Z_-]+:.*## ' $(MAKEFILE_LIST) | awk -F':.*## ' '{printf "%-18s %s\n", $$1, $$2}'

env: ## create deploy/compose/.env if missing; add generated dev keys/secrets that are absent
> @test -f deploy/compose/.env || cp deploy/compose/.env.example deploy/compose/.env
> @f=deploy/compose/.env; \
>  [ -z "$$(tail -c1 $$f)" ] || echo >> $$f; \
>  p=$$(grep -c '^ADMISSION_PRIVATE_KEY_B64=' $$f || true); b=$$(grep -c '^ADMISSION_PUBLIC_KEY_B64=' $$f || true); \
>  if [ "$$p" = 0 ] && [ "$$b" = 0 ]; then go run tools/devkeys/main.go >> $$f; \
>  elif [ "$$p" = 0 ] || [ "$$b" = 0 ]; then echo "ERROR: $$f has only one of ADMISSION_PRIVATE_KEY_B64 / ADMISSION_PUBLIC_KEY_B64; delete both lines and re-run make env" >&2; exit 1; fi; \
>  grep -q '^SVC_CLIENT_SECRET=' $$f || echo 'SVC_CLIENT_SECRET=change-me-dev-only-svc-secret' >> $$f; \
>  for s in booking payment notification; do v="$${s^^}_CLIENT_SECRET"; \
>    grep -q "^$$v=" $$f || echo "$$v=change-me-dev-only-$$s-client-secret" >> $$f; done

up: env ## start the core profile (builds the service images), create topics and dev users
> $(COMPOSE) --profile core up -d --build --wait
> bash tools/keycloak/seed-dev-users.sh

seed-dev-users: ## create dev users customer1/customer2/admin1/support1 in Keycloak
> bash tools/keycloak/seed-dev-users.sh

down: ## stop the stack (data volumes are kept)
> $(COMPOSE) --profile core down

reset: ## stop the stack and DELETE all data volumes
> $(COMPOSE) --profile core down -v

ps: ## show container status
> $(COMPOSE) --profile core ps

logs: ## follow logs (use SVC=name for one service)
> $(COMPOSE) --profile core logs -f $(SVC)

smoke: ## run infrastructure and service checks against the running stack
> bash tools/checks/postgres.sh
> bash tools/checks/redis.sh
> bash tools/checks/kafka.sh
> bash tools/checks/keycloak.sh
> bash tools/checks/seat.sh
> bash tools/checks/waiting-room.sh
> bash tools/checks/booking.sh
> bash tools/checks/payment.sh
> bash tools/checks/notification.sh

test: test-go test-java ## run unit tests in every module
test-go:
> set -e; for m in $(GO_MODULES); do test -f $$m/go.mod || continue; echo "== $$m"; (cd $$m && go test $(RACE) ./...); done

test-int: ## integration tests against the running stack (make up first), then the Java ones (Testcontainers); Go packages run serially (-p 1) as they share one schema; the service containers are stopped meanwhile and restarted after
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
> bash -n tools/lib.sh tools/checks/*.sh tools/keycloak/*.sh tools/schema-compat.sh
> $(COMPOSE) --profile core --profile tools config -q
> $(COMPOSE) -f deploy/compose/docker-compose.loadtest.yml --profile core config -q

schema-compat: ## fail on backward-incompatible event schema changes (BASE=origin/main)
> bash tools/schema-compat.sh $(or $(BASE),origin/main)

loadtest: ## k6 spike on the hot show (k6 runs outside Compose; needs the loadtest override up, a seeded show, see loadtest/README.md). SCRIPT=hot-show.js|waiting-room.js, VUS=, ...
> @command -v k6 >/dev/null || { echo "k6 is not installed (see https://grafana.com/docs/k6/latest/set-up/install-k6/); it runs outside Compose" >&2; exit 1; }
> @f=loadtest/.generated/users.json; if [ ! -f $$f ] || [ -n "$$(find $$f -mmin +90 2>/dev/null)" ]; then echo "minting loadtest tokens (users.json missing or older than 90 minutes)"; (cd loadtest && go run ./tokens); fi
> cd loadtest && k6 run $(or $(SCRIPT),hot-show.js)

reconcile: ## post-run check: loadtest/invariants.sql + Redis-vs-Postgres comparison; exit 1 on any discrepancy (SHOW=id[,id] limits the Redis comparison)
> cd tools/reconcile && go run . $(if $(SHOW),-show $(SHOW),)
