# Ledger provider failure tests (Task 17, the integration gate)

Date: 2026-12-09. Subject: `services/ledger` at commit 7da4b9bc48f5e633a44e2f321cd58b7f8b901e7b (clean working tree when the final pass ran). Run with
`make -C services/ledger failure-test` or `bash services/ledger/failure/run.sh [--only 01,03] [--keep]`. Needs Docker, Git Bash (bash >= 4.3, GNU date, cygpath), Compose >= 2.24, about 2 GB.

## What runs

The deployment's own `ledger` profile (`ledger-postgres`, `gateway-simulator`, `ledger-service`, real Postgres, real simulator) plus
`webhook-sink` (`python:3.12-alpine`, `sink.py`: verifies `X-Ledger-Signature`, appends every delivery to a file on a volume). It runs
in Compose project `t17fail` with its own generated env file (random secrets, never `deploy/compose/.env`), its own image tags and
remapped host ports (28095 simulator, 28097/ephemeral ledger-service, 28099 sink). `lib.sh` refuses the project name `seatflow`
(or empty) and every docker command is a `compose -p` command; scenario 07 kills a replica by an id taken from this project's own
`compose ps`. The stack is created and removed with its volumes on every run. Payment, Booking and Kafka are not involved.

`FailPoint` (`ledger:provider/FailPoint.java`) halts the JVM with exit 137 at `after-capture`, `after-card-refund`, `after-void-call`,
only with `ledger.failpoints.enabled=true`; a point set while disabled, or an unknown name, stops the start (unit tests, and scenario 00
against a real container). The deployment's Compose files and their rendered config contain no failpoint setting (checked by
`run.sh` preflight); only `failure/docker-compose.failure.yml` sets it.

## Scenarios

| # | Action | End state asserted |
|---|---|---|
| 00 | start a container with a failpoint set and the switch off; with an unknown name | both refuse to start |
| 01 | stop `ledger-postgres` under 20 card creates (capture slowed to 600 ms, creates 100 ms apart, so the stop lands mid-flow), restart after 10 s | at least one create interrupted (else "inconclusive" = fail); each payment succeeded/failed; resend with same key replays the same payment; one payment and one CHARGE per key |
| 02 | failpoint `after-capture` | capture applied at the card but not recorded (the window); after restart `succeeded`, one authorize, one capture, one CHARGE |
| 03 | failpoint `after-card-refund` | card refund applied, refund `PROCESSING`; after restart `succeeded`, one card refund, one REFUND, payment refunded amount right, nothing reserved |
| 04 | revenue account frozen, failpoint `after-void-call` | `VOID_PENDING` when killed; after restart `failed` (`LEDGER_UNRECOVERABLE`), one void, no refund, no posting |
| 05 | simulator stopped; then per operation `TIMEOUT_APPLIED` (authorize, refund, void), `SLOW:2000` capture, `TIMEOUT_NOT_APPLIED` (authorize, capture, refund, void) | no card operation twice; applied ones finish by retry; unapplied authorize/capture are ended by `resolve` (capture: authorization voided once); unapplied refund/void finish once the simulator is repaired |
| 06 | sink stopped 2 minutes during 10 payments | 10 webhooks owed, none delivered at 2 min, none dead; all delivered after restart, verified `payment.succeeded` for every payment at the sink |
| 07 | `--scale ledger-service=2`, 60 payments, then 140 payments and 60 refunds mixed, every 10th payment sent to both replicas at once, replica 1 SIGKILLed at operation 100, everything resent to the survivor | kill felt by clients (fallbacks counted); 200 payments and 60 refunds all succeeded, one per key, amounts add up, one succeeded webhook per object |
| 08 | negative controls | each invariant query reports 1 on a deliberately broken, rolled-back copy |

Every scenario ends with the brief's invariants (balanced entries; no reference charged twice; no FAILED payment with a posting; no
PENDING webhook, none DEAD; no card scope with two successes) plus: each succeeded payment/refund has its posting and its card
operation and vice versa, and every `DELIVERED` webhook is at the sink with a valid signature. These are only added to, never relaxed.

Changes against the brief: the host-port range for scale 2 is not honoured by Compose, so scenario 07 uses ephemeral ports via a second
override (`docker-compose.failure-scaled.yml`); scenarios 00 and 08, and the stronger end-state checks, are additions; the simulator's
tokenize limit is raised in the test env file (tokens are minted in bulk).

## Results

Final pass: one full run (9 scenarios, 0 failed assertions) on 7da4b9b, after the restart-policy change (`restart: "no"` for ledger-service in the failure override, so a halted process stays down instead of crash-looping with the failpoint armed) and the harness hardening of review round 1. Script total 962 s (00 15, 01 97, 02 53, 03 57, 04 79, 05 318, 06 168, 07 105, 08 15).

Also in round 1: the full `mvn -B verify` in `services/ledger` (ledger-service 238 unit + 279 IT, gateway-simulator 91 unit + 113 IT, 0 failures, BUILD SUCCESS, 422 s) and `check-no-literal-secrets.sh` (both layers clean).

**Not run: `make lint` and CI.**

Earlier evidence, before the restart-policy change (commit bfaabbb), kept for the record:

Three consecutive full runs of the final suite, each from a fresh stack, all 9 scenarios passed, zero failed assertions.

| Run | 00 | 01 | 02 | 03 | 04 | 05 | 06 | 07 | 08 | Total (script) | Wall |
|---|---|---|---|---|---|---|---|---|---|---|---|
| 1 | 15s | 95s | 54s | 58s | 80s | 336s | 166s | 105s | 15s | 948s | 954s |
| 2 | 17s | 98s | 54s | 59s | 81s | 276s | 260s | 103s | 14s | 983s | 989s |
| 3 | 15s | 96s | 54s | 57s | 79s | 278s | 285s | 102s | 14s | 1002s | 1007s |

Scenario 06 varies (166 to 285 s) because webhook back-off is capped at 5 minutes and the retry after the sink returns lands anywhere in it.

## History: flaky or wrong tests and what changed (none was a provider bug)

- 01 first passed with nothing interrupted (the creates finished before `compose stop` returned). Now the stop runs in the background, the capture is slowed, and the scenario fails as inconclusive if no create was interrupted.
- 05 originally used `SLOW:5000` on capture. SLOW applies to every call, replays included, so a delay above ledger-service's 3 s read timeout is a permanent outage (a payment took 7 min 50 s). Now `SLOW:2000`. The frozen-account case also unfroze too early (the payment then posted); it now waits for the end.
- `wait_until ... test "$(cmd)" = x` evaluated `cmd` once, so a condition false at that moment waited the full timeout: it made 05D fail in an earlier pass (run 2 of a first attempt; run 1 of that attempt passed). Fixed with `wait_eq` (commit bfaabbb); the three counted runs above are all after that fix. That earlier attempt is not counted.
- 07: an arithmetic expansion inside one `local` line broke the load generator once; replica host ports needed ephemeral ports; both fixed in the harness.
- A first compose override bound `./sink.py` relative to `deploy/compose`, so Docker created an empty directory `deploy/compose/sink.py`; it was removed and the path is now absolute.

- Known limits (review minors, not changed): scenario 05 has no `TIMEOUT_APPLIED` on capture (only `SLOW:2000`); 01 counts any non-clean first answer as interrupted (slow answers included); `LEDGER_FAILPOINTS_ENABLED` is set literally in the failure override (the lib.sh guard is what protects other projects); `python:3.12-alpine` is not digest-pinned; the test card number is on a curl command line against the local simulator; the agreement checks have no negative controls in 08.

## Observations

- No provider bug was found, so no provider fix commit exists. The simulator's `SLOW` semantics (above) is a test-double property.
- Gateway timeouts that never get an answer rely on `resolve` (05C, 05D); refunds and voids have no resolve and just retry (05E).
- Not covered: Payment, Booking and Kafka; network partitions between ledger-service and the simulator only (no Toxiproxy); webhook receiver slowness (only down).
