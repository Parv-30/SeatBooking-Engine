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
