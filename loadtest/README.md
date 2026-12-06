# Load tests

k6 runs outside Compose. Nothing here writes result files by itself: results are committed only from real runs (`loadtest/results/`).

## Pieces

| File | Purpose |
|---|---|
| `tokens/` | Token minter (Go module `seatflow/loadtest`). Writes `.generated/jwks.json` and `.generated/users.json` (gitignored): 10,000 customer JWTs (`sub=user-N`, role `customer`, audience `seatflow-api`, 2 h), one `service` JWT and one admission token per user for the hot show. A throwaway RSA key signs the JWTs; the admission private key is read at run time from `ADMISSION_PRIVATE_KEY_B64` or `deploy/compose/.env` and never written anywhere. |
| `hot-show.js` | Scenario B: ramp to `VUS` on one 500-seat hot show, skewed seat choice, hold, internal Reserve (and Confirm with `CONFIRM=1`). Separate counters: `hold_success`, `hold_conflict_409`, `rate_limited_429`, `overloaded_503`, `server_errors_5xx`, trend `hold_latency`. Thresholds: p99 < 150 ms, zero 5xx, all checks pass. |
| `waiting-room.js` | Scenario C: `VUS` users join one queue and poll until admitted; asserts FIFO position monotonicity and an admission rate within +-10% of `ADMIT_PER_SEC` (printed as `ADMISSION RATE: PASS/FAIL`). |
| `invariants.sql` | Six Postgres invariant checks, one row each; every count must be 0. Run by `make reconcile`. |
| `lib.js` | Shared helpers and env configuration. |

## Run

1. Mint tokens (needs `make env` once; Keycloak issuer is taken from `KEYCLOAK_HOST_PORT` in `deploy/compose/.env`):
   `cd loadtest && go run ./tokens -users 10000` (use `-users 200` for a dry run). Pass `-show <uuid>` for another hot show (must be a lower-case UUID).
2. Start the stack with the static-JWKS override (the nginx `jwks` service serves `.generated/jwks.json` over HTTP, which Seat and Waiting Room require):
   `docker compose -f deploy/compose/docker-compose.yml -f deploy/compose/docker-compose.loadtest.yml --profile core up -d --build --wait`
   The issuer stays the Keycloak realm issuer, so the tokens match exactly.  Keycloak dev users are not needed for the load test.
   Only `.generated/jwks.json` is mounted into nginx (never `users.json`, which holds bearer tokens).
   Every mint uses a new RSA key and a random `kid`. Seat and Waiting Room need no restart: on a token with an unknown `kid` they re-fetch the JWKS (at most once per `ForcedRefreshInterval`, default 5 s), so the first requests after a re-mint can get 401 for a few seconds. Wait about 10 s before starting k6 after minting against a running stack.
   `make loadtest` re-mints automatically when `users.json` is missing or older than 90 minutes (tokens live 2 h).
3. Seed the hot show (SEAT_DEV_SEED is set by the override):
   `docker compose -f deploy/compose/docker-compose.yml -f deploy/compose/docker-compose.loadtest.yml exec -T seat /seat-cli seed-show --show 6c0a7f10-0000-4000-8000-000000000500 --seats 500 --hot`
4. Run: `make loadtest VUS=50 RAMP_S=10 HOLD_S=20` (dry run), then `VUS=1000`, then `VUS=10000`. `SCRIPT=waiting-room.js` runs scenario C. All knobs are environment variables (`SEAT_URL`, `WR_URL`, `SHOW`, `SEATS`, `VUS`, `MID_VUS`, `RAMP_S`, `HOLD_S`, `THINK_MS`, `CONFIRM`, `ADMIT_PER_SEC`, `USERS_FILE`).
5. After every run: `make reconcile` (add `SHOW=<id>` to limit the Redis comparison). It must print `RECONCILE OK: 0 discrepancies`. Run it only after the load has drained (all VUs finished, hold TTLs and async cleanups settled); reconciling mid-run reports in-flight holds as discrepancies.

Reading the thresholds: a hold that answers 503 because Redis or the generation gate is unavailable is the intended fail-closed behavior (project-rules.md invariant 5). It is counted in `overloaded_503`, not in `server_errors_5xx`, so it does not trip the zero-5xx threshold; judge it from the `overloaded_503` count and the hold-success latency instead.

The load-test compose override raises the Seat container to `mem_limit: 1g` (`GOMEMLIMIT=900MiB`) and the Waiting Room to `512m` (`GOMEMLIMIT=450MiB`); the core profile keeps 256m/128m. Watch Postgres pool waits in the seat log line `postgres pool` (every 30 s; `emptyAcquire` and `acquireWaitMs` grow when the pool is the bottleneck).

Close heavy applications first and watch memory: 10,000 VUs need several GB on the k6 side. Record bottlenecks honestly in the results file (Redis CPU, Postgres pool, Go scheduler); do not tune silently.

## Reconcile

`make reconcile` runs `invariants.sql` in a read-only transaction and compares every Redis `hold:{show}:*` key with `seat_booking` (names the same booking, directly or through the reservation's hold id). Postgres wins; differences are reported and counted, never repaired. Exit 0 clean, 1 discrepancies, 2 could not run.
