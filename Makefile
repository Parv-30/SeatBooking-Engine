SHELL := bash
.RECIPEPREFIX := >
.DEFAULT_GOAL := help

COMPOSE := docker compose -f deploy/compose/docker-compose.yml
RACE ?= -race

.PHONY: help env up down reset ps logs smoke

help: ## list targets
> @grep -E '^[a-zA-Z_-]+:.*## ' $(MAKEFILE_LIST) | awk -F':.*## ' '{printf "%-18s %s\n", $$1, $$2}'

env: ## create deploy/compose/.env from the example if it is missing
> @test -f deploy/compose/.env || cp deploy/compose/.env.example deploy/compose/.env

up: env ## start the core profile, create Kafka topics, wait until healthy
> $(COMPOSE) --profile core up -d --wait
> $(COMPOSE) --profile core --profile tools run --rm kafka-init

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
> bash tools/checks/redis.sh
> bash tools/checks/kafka.sh
