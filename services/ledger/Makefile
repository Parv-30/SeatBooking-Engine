.PHONY: env up down smoke-test failure-test

# Creates .env from the placeholders. An existing .env keeps its values and only gains the
# variables it does not have yet.
env:
	test -f .env || cp .env.example .env
	@grep -E '^[A-Za-z_][A-Za-z0-9_]*=' .env.example | tr -d '\r' | while IFS= read -r line; do \
	  grep -q "^$${line%%=*}=" .env && continue; \
	  if [ -n "$$(tail -c1 .env)" ]; then echo >> .env; fi; \
	  printf '%s\n' "$$line" >> .env; \
	  echo "added $${line%%=*} to .env"; \
	done

up: env
	docker compose up -d --build --wait

down:
	docker compose down -v

smoke-test:
	bash smoke.sh

# Provider failure tests (the Task 17 gate): kills and stops containers, in a Compose project of its own
# (t17fail, never "seatflow"). See failure/run.sh and docs/ledger/provider-failure-tests.md.
failure-test:
	bash failure/run.sh
