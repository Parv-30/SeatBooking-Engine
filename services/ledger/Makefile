.PHONY: env up down smoke-test

# Creates .env from the placeholders; an existing .env is kept.
env:
	test -f .env || cp .env.example .env

up: env
	docker compose up -d --build --wait

down:
	docker compose down -v

smoke-test:
	bash smoke.sh
