# Load tests

[Back to the main README](../README.md) · [Latest results](results/2026-12-15-after-fixes.md) · [Hot-show runs and first 2026-12-15 checkout runs](results/2026-12-15-final-load-tests.md) · [Earlier checkout run](results/2026-12-13-checkout.md)

Status (2026-12-15, after the Payment, Booking and Seat fixes, commit `dd07a27`): the checkout was rerun at 500, 1,000 and 2,000 VUs and in the 1,000-VU burst, all with zero reconcile discrepancies (`make reconcile`, `MONEY=1` and a Postgres-to-Redis seat check). Pay to `CONFIRMED` median is 1.6 s at 500 VUs, 8.7 s at 1,000 and 18.7 s in the burst, and the burst no longer produces conflicts (500 holds for 500 seats, none failed). Hold p99 < 150 ms is met at 500 and 1,000 VUs and missed in the burst and at 2,000 VUs; the next bottleneck is Payment to the Ledger. The hot-show hold runs (500 to 10,000 VUs) are from the earlier run: p99 < 150 ms holds up to 500 VUs (1,000 VUs once of two), not above. See the results files.

k6 runs outside Compose. Nothing here writes result files by itself: results are committed only from real runs (`loadtest/results/`).

## Pieces

| File | Purpose |
|---|---|
| `tokens/` | Token minter (Go module `seatflow/loadtest`). Writes `.generated/jwks.json` and `.generated/users.json` (gitignored): 10,000 customer JWTs (`sub=user-N`, role `customer`, audience `seatflow-api`, `name` and `email` claims, 2 h), one `service` JWT and one admission token per user for the hot show. A throwaway RSA key signs the JWTs; the admission private key is read at run time from `ADMISSION_PRIVATE_KEY_B64` or the env file (`SEATFLOW_ENV_FILE`, else `deploy/compose/.env`) and never written anywhere. When Keycloak answers, its realm keys are added to `jwks.json` (`-merge-jwks`, `none` to skip), so that real service tokens still verify against it. |
| `hot-show.js` | Scenario B: ramp to `VUS` on one 500-seat hot show, skewed seat choice, hold, internal Reserve (and Confirm with `CONFIRM=1`). Separate counters: `hold_success`, `hold_conflict_409`, `rate_limited_429`, `overloaded_503`, `server_errors_5xx`, trend `hold_latency`. Thresholds: p99 < 150 ms, zero 5xx, all checks pass. |
| `waiting-room.js` | Scenario C: `VUS` users join one queue and poll until admitted; asserts FIFO position monotonicity and an admission rate within +-10% of `ADMIT_PER_SEC` (printed as `ADMISSION RATE: PASS/FAIL`). |
| `checkout.js` | Scenario D: each VU holds 1-2 seats on the 500-seat show, creates a booking, tokenizes at the simulator, pays by card and polls until the booking is final. Trends `hold_latency`, `create_latency`, `reserved_latency`, `confirm_latency`; one `outcome_*` counter per VU. Thresholds: hold p99 < 150 ms, zero 5xx, no unfinished booking, at least one `CONFIRMED`. |
| `pricing-loadtest.json` | Booking's prices for the 500-seat show (and `show-demo-1`), mounted by the load-test override. The load test seeds Seat with `seat-cli` and prices from this file, not from Catalog. |
| `invariants.sql` | Six Postgres invariant checks, one row each; every count must be 0. Run by `make reconcile`. |
| `lib.js` | Shared helpers and env configuration. |

## Run (hot-show.js, waiting-room.js)

1. Mint tokens (needs `make env` once; Keycloak issuer is taken from `KEYCLOAK_HOST_PORT` in `deploy/compose/.env`):
   `cd loadtest && go run ./tokens -users 10000` (use `-users 200` for a dry run). Pass `-show <uuid>` for another hot show (must be a lower-case UUID).
2. Start the stack with the static-JWKS override (the nginx `jwks` service serves `.generated/jwks.json` over HTTP, which Seat and Waiting Room require):
   `docker compose -f deploy/compose/docker-compose.yml -f deploy/compose/docker-compose.loadtest.yml --profile core up -d --build --wait`
   The issuer stays the Keycloak realm issuer, so the tokens match exactly.  Keycloak dev users are not needed for the load test.
   The override also points Booking at this JWKS; that matters only for the checkout run below.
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

## Checkout run (checkout.js)

Results: `results/2026-12-13-checkout.md` (50 and 500 VUs).

Run it on a throwaway Compose project, never on `seatflow`. The commands (Git Bash, repository root) use the e2e override for separate host ports and image tags and add the load-test override on top, so they cannot run beside `make test-e2e` (same ports and tags). It needs k6, the `ledger` profile and about 8 GB.

```bash
export SEATFLOW_PROJECT=sf-load SEATFLOW_ENV_FILE=.tmp/load.env
export SEATFLOW_COMPOSE_OVERRIDE=deploy/compose/docker-compose.e2e.yml

# once: the env file with this stack's secrets and host ports
make env
grep -q '^SEAT_HOST_PORT=' .tmp/load.env || cat >> .tmp/load.env <<'EOF'
POSTGRES_HOST_PORT=15432
REDIS_HOST_PORT=16379
KAFKA_HOST_PORT=19094
KEYCLOAK_HOST_PORT=18080
SEAT_HOST_PORT=18090
WAITING_ROOM_HOST_PORT=18091
BOOKING_HOST_PORT=18092
PAYMENT_HOST_PORT=18093
NOTIFICATION_HOST_PORT=18094
MAILHOG_HOST_PORT=18025
SIM_PUBLIC_HOST_PORT=18095
RECONCILE_LEDGER_HOST_PORT=18097
EOF

dc() { docker compose -f deploy/compose/docker-compose.yml -f deploy/compose/docker-compose.e2e.yml \
  -f deploy/compose/docker-compose.loadtest.yml -p sf-load --env-file .tmp/load.env --profile core --profile ledger "$@"; }

# 1. the stack without the load-test override (Keycloak must be up before the mint)
make up-ledger
# 2. mint: jwks.json = the minted key plus Keycloak's realm keys (there must be no warning)
(cd loadtest && go run ./tokens -users 500)
# 3. add the override (recreates seat, waiting-room, booking, gateway-simulator, mailhog)
dc up -d --build --wait
# 4. seed the show that pricing-loadtest.json prices
MSYS_NO_PATHCONV=1 dc exec -T seat /seat-cli seed-show --show 6c0a7f10-0000-4000-8000-000000000500 --seats 500 --hot
# 5. run: 50 VUs first
export SEAT_URL=http://127.0.0.1:18090 BOOKING_URL=http://127.0.0.1:18092 SIM_URL=http://127.0.0.1:18095
export LEDGER_PUBLISHABLE_KEY="$(sed -n 's/^LEDGER_PUBLISHABLE_KEY=//p' .tmp/load.env)"
export PATH="$PWD/.tools/k6/k6-v2.4.0-windows-amd64:$PATH"   # or any installed k6
make loadtest SCRIPT=checkout.js VUS=50 RAMP_S=10
```

While k6 runs, record memory and CPU from a second shell with the same `dc` function: `docker stats --no-stream $(dc ps -q)`.

After the run, wait until nothing is in flight: abandoned holds live 5 minutes, and no booking may be left in a non-final state.

```bash
dc exec -T postgres sh -c 'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -c "SELECT status, count(*) FROM booking.booking GROUP BY 1"'
make reconcile
make reconcile MONEY=1
```

Pass: both reconciles report no discrepancy and hold p99 < 150 ms. Report a miss as a miss.

For the 500-VU run start from empty volumes, so the show is free again: `dc down -v` (this deletes the `sf-load` volumes only; check the `-p` in `dc` first), then repeat steps 1 to 5 with `VUS=500 RAMP_S=30`. Run `dc down -v` again when finished, and `unset SEATFLOW_PROJECT SEATFLOW_ENV_FILE SEATFLOW_COMPOSE_OVERRIDE`.

Reading the numbers: `create_latency` includes Booking's one inline reserve attempt. `confirm_latency` runs from sending the pay request to the first poll that shows `CONFIRMED`, so it is coarse by up to `POLL_MS` (500). `outcome_no_seats` is a VU that found nothing free in `HOLD_ATTEMPTS` tries, which is expected once the show is nearly sold. MailHog keeps one mail with QR images per confirmed booking in memory (256 MB in this override) and is restarted empty if it runs out; mail delivery is not measured here.

## Reconcile

`make reconcile` runs `invariants.sql` in a read-only transaction and compares every Redis `hold:{show}:*` key with `seat_booking` (names the same booking, directly or through the reservation's hold id). Postgres wins; differences are reported and counted, never repaired. Exit 0 clean, 1 discrepancies, 2 could not run.
