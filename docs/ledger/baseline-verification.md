# Ledger baseline verification (Task A1)

Date: 2026-12-07. Subject: `services/ledger` exactly as imported in `26ac55f` (no file under it differs). Every later Ledger change is compared with this.

`26ac55f` is a pre-rewrite id: the baseline was measured on that commit, which exists only in the local bundle made by plan Task A2c. The import commit in the current history is `c1d57b3`, and its tree is already pruned and parameterised, so it cannot reproduce these results.

## Verdict

**Not green.** Java tests and the smoke test pass. Red: the web test command on the host Node, chaos scenario 04 (stale assertion), chaos scenario 09 when run straight after 08 (harness race), and the Trivy scan. Nothing was fixed.

| Suite | Result |
|---|---|
| `mvn verify` (6 modules) | PASS, 422 tests, 0 failures, 0 errors, 0 skipped |
| `make web-test` (Node 26) | FAIL, 144/147 |
| Web tests with Node's webstorage off, and `npm run build` | PASS, 147/147 |
| Stack up and provision | PASS (ports remapped) |
| `make smoke-test` | PASS |
| Chaos 01, 02, 03, 05, 06, 07, 08 | PASS |
| Chaos 04 | FAIL 3 of 3 |
| Chaos 09 | FAIL once (in sequence), then PASS 3 of 3 |
| Trivy HIGH/CRITICAL | 15 critical and 75 high unique IDs, 0 secrets |

## Red items afterwards (not a waiver)

RFC 0002 section 9.0 asks for each failure to be fixed or waived. No waiver by the owner is recorded. State after Task A2 and its follow-up:

- Web test: the web app was deleted (D19), so the failing command no longer exists.
- Chaos 04 and 09: the scripts were deleted (D11) without being fixed; Part B Task 17 adds the new failure tests.
- Trivy: open until Task A2b, or its dated D13 exception; either is required before the first push of `main`.

## Environment

- Java 21.0.8 (Temurin), Maven 3.9.12, Docker Engine 29.10.1 (VM: 7.6 GiB, 20 CPUs), Node 26.12.1, Trivy 0.77.0.
- Host: 15.7 GB RAM, 2.7 GB free at the start.

## Deviations from the plan

- **SeatFlow was not stopped** (Step 1). The tool permission check denied `docker stop` on its containers, so the Ledger ran beside the running `core` stack, against the plan's Global Constraint. Both stayed healthy.
- Compose project `ledgerbaseline`, with a temporary override outside the repo: gateway 8080 to 18080 (a host Apache `httpd` owns 8080), ledger-service 8090 to 18090 (SeatFlow seat), transaction-processor 8081 to 18081 (SeatFlow Keycloak), ledger Postgres 5433 to 15440, Grafana bound to 127.0.0.1.
- `provision.sh` hardcodes 8080, 8081 and 8090, so a shell `curl` wrapper rewrote those three ports. `make up` was replaced by per-service `docker compose build`, `docker compose up -d` and `bash scripts/provision.sh`.
- `mvn` ran with `-fae` and a repository under `.tools/m2`.

## Unit and integration tests

`mvn -B -fae -f services/ledger/pom.xml verify`: BUILD SUCCESS in 12:01.

| Module | Tests | Failures | Errors | Skipped | Time |
|---|---|---|---|---|---|
| ledger-service | 197 | 0 | 0 | 0 | 4:01 |
| transaction-processor | 50 | 0 | 0 | 0 | 3:18 |
| holds-service | 66 | 0 | 0 | 0 | 1:23 |
| api-gateway | 32 | 0 | 0 | 0 | 1:07 |
| fx-service | 21 | 0 | 0 | 0 | 0:27 |
| gateway-simulator | 56 | 0 | 0 | 0 | 1:36 |

## Web

- `make -C services/ledger web-test`: 1 of 26 files failed, 3 of 147 tests, all in `src/accounts/AccountContext.test.tsx` (`window.localStorage` is undefined). The make target stopped before the build.
- Cause: Node 26 defines its own `localStorage` global, which hides jsdom's. `NODE_OPTIONS=--no-experimental-webstorage npx vitest run` passes 147/147, and `npm run build` passes. The web image builds on `node:20-alpine`.
- `npm install` also reported 11 audit findings (5 moderate, 4 high, 2 critical), dev dependencies included.

## Stack, smoke and memory

- Image builds: 20 minutes, one service at a time. Up 34 s, provision 39 s.
- `make smoke-test`: PASS in 14 s, reconciliation 0/0/0.
- Network was available: fx-service returned a fresh USD/EUR rate.
- `docker stats --no-stream` after provisioning, 17 Ledger containers: about 2.9 GiB (about 3.1 GiB after the chaos runs). Largest: Keycloak 515 MiB, each JVM service 260-340 MiB, RabbitMQ 153 MiB. SeatFlow used about 1.1 GiB at the same time.

## Chaos

| Scenario | Result | Duration |
|---|---|---|
| 01 RabbitMQ down mid-publish | PASS | 11 s |
| 02 ledger DB crash after commit | PASS | 11 s |
| 03 processor crash mid-consume | PASS | 14 s |
| 04 duplicate delivery | FAIL, FAIL, FAIL | 13 s each |
| 05 partition during lock | PASS | 18 s |
| 06 FX saga crash mid-leg | PASS (resolved COMPENSATED) | 82 s |
| 07 duplicate webhook | PASS | 9 s |
| 08 withdrawal timeout sweep | PASS | 31 s |
| 09 out-of-order confirmation | FAIL, then PASS, PASS, PASS | 2 s, then 7, 6, 5 s |

Scenarios 01-05 ran as `make chaos-test-0N`. The aggregate `make chaos-test` would stop at 04.

**04.** `expected status still CONSUMED after duplicates, got DUPLICATE_IGNORED`. The scenario is out of date: `DedupGateService` sets `DUPLICATE_IGNORED` on purpose and `OutboxEventPublishConsumeIntegrationTest` asserts it. The script exits before its balance and reconciliation checks; checked by hand after the third run: delivery_count 11, `chaos4-a` 9500 and `chaos4-b` 500 (one debit), reconciliation 0/0/0.

**09.** First run: `expected 409 ... got 500`. The gateway log shows `Connection refused: gateway-simulator`: scenario 08's exit trap recreates that container and does not wait for it. Two harness defects:
1. 08 returns before `gateway-simulator` is healthy.
2. 09 has no exit trap, so a failure leaves its 5 s latency toxic in place and the simulator's health endpoint stops answering until the toxic is removed (done by hand before the reruns).

## Trivy

`trivy fs --scanners vuln,secret --severity HIGH,CRITICAL --ignore-unfixed` on `services/ledger`, mounted read-only, with `node_modules`, `target` and `dist` skipped.

- 601 findings (102 critical, 499 high) counted per POM; 90 unique IDs (15 critical, 75 high) in 33 package versions. No secrets reported at these severities.
- Critical, by package: `tomcat-embed-core` 10.1.30 (8), `bcprov-jdk18on` 1.78 (2), `spring-security-web` 6.3.3 (2), `netty-handler` 4.1.113 (1), `spring-webmvc` 6.1.13 (1), `spring-webflux` 6.1.13 (1).
- High only, among others: jackson 2.17.2, netty codecs, `postgresql` 42.7.4, `amqp-client` 5.21.0, Spring Boot 3.3.4, `spring-cloud-gateway-server` 4.1.5, Jetty 12.0.13, `react-router` 6.30.6 (npm).
- Most come from the Spring Boot 3.3.4 BOM (plan Task A2b). The CI `scan` job covers the whole repo with `exit-code: 1`, so it will fail once the import is pushed. The import (`c1d57b3`) is not on any remote branch yet.

## BUG_REPORT status (Critical and High)

All 9 Critical and 15 High items are fixed in code. 22 have tests that passed in the run above; H6 and H15 are only partly covered. The report describes V5 and was not updated.

| Id | Item (short) | Status | Evidence (test) |
|---|---|---|---|
| C1 | Clearing accounts can be debited by users | fixed (test) | TransactionControllerIntegrationTest.debitingAClearingAccountWithoutTheInternalCallerHeaderIsForbiddenAndMintsNothing; AccountOwnershipIntegrationTest.userCannotDebitSomeoneElsesOrAnUnownedAccount |
| C2 | No currency check on transactions | fixed (test) | TransactionServiceIntegrationTest.aTransactionWhoseCurrencyDiffersFromAnAccountIsRejectedAndMutatesNothing |
| C3 | FX compensates a leg that never posted | fixed (test) | CrossCurrencyTransferServiceIntegrationTest.leg1InsufficientFundsMarksFailedAndMovesNoMoney |
| C4 | Quote expiry checked before leg-2 replay | fixed (test) | FxTransferRecoverySweepIntegrationTest.sweepCompletesARowWhoseLeg2CommittedBeforeTheCrashEvenAfterTheQuoteExpired |
| C5 | Hold capture blocked by its own hold | fixed (test) | TransactionServiceIntegrationTest.aHoldCaptureIsNotBlockedByTheHoldItCaptures |
| C6 | Withdrawal timeout sweep not transactional | fixed (test) | WithdrawalTimeoutSweepIntegrationTest.reversalFailureLeavesTheRowPendingAndTheNextSweepReversesIt |
| C7 | Withdrawal confirm has no state guard | fixed (test) | WithdrawalResolutionServiceIntegrationTest.confirmedAfterReversedIsRejectedWith409AndChangesNothing |
| C8 | CDC offset advances before publish confirm | fixed (test) | OutboxChangeConsumerTest.offsetIsMarkedProcessedOnlyAfterThePublishConfirmResolves; PublishRetryServiceIntegrationTest.staleCapturedRowIsRetried |
| C9 | Simulator control plane open to any user | fixed (test) | GatewaySecurityRulesTest.controlPlaneRejectsOrdinaryUsers |
| H1 | Concurrent transfers on a shared account 500 | fixed (test) | TransactionServiceIntegrationTest.concurrentTransfersWithDifferentIdempotencyKeysOnASharedAccountAllSucceed |
| H2 | Stuck-outbox check sees only oldest 500 | fixed (test) | ReconciliationServiceIntegrationTest.aNewStuckOutboxRowIsFoundEvenBehindMoreThan500OlderHealthyRows |
| H3 | Invalid amount stuck COMPENSATING | fixed (test) | CrossCurrencyTransferServiceIntegrationTest.rejectsNonPositiveAmountBeforeCreatingAnyRow; FxAmountsTest.rejectsAmountsThatRoundToZero |
| H4 | Concurrent same-key FX requests 500 | fixed (test) | CrossCurrencyTransferServiceIntegrationTest.concurrentRequestsWithTheSameKeyPostOnceAndNeverFail |
| H5 | Permanently failing PENDING rows retried forever | fixed (test) | FxTransferRecoverySweepIntegrationTest.sweepMarksAPendingRowFailedOnAPermanentLeg1Error |
| H6 | No HTTP timeouts on FX and Frankfurter clients | fixed (ledger FX client: test; Frankfurter client: code only, no test) | FxServiceClientIntegrationTest.aHungFxServiceTimesOutInsteadOfBlockingForever; fx-service RestClientConfig |
| H7 | Capture completion does not re-check state | fixed (test) | HoldCaptureIntegrationTest.concurrentDoubleCaptureCallsLedgerOnceAndCapturesOnce |
| H8 | Ledger posts, local completion lost | fixed (test) | HoldCaptureIntegrationTest.unknownLedgerOutcomeLeavesHoldCapturingAndRecoverySweepCompletesIt |
| H9 | Dedup committed before effect | fixed (test) | LedgerTransactionPostedApplierIntegrationTest.failedApplyRollsBackTheDedupGateSoTheRedeliveryIsApplied; gateway-simulator LedgerTransactionPostedConsumerIntegrationTest.aFailedWithdrawalInsertRollsBackTheDedupRowAndTheRedeliveryIsProcessed |
| H10 | Out-of-order event overwrites balance | fixed (test) | LedgerTransactionPostedApplierIntegrationTest.outOfOrderVersionedEventDoesNotOverwriteANewerBalance |
| H11 | Available balance overstated after capture | fixed (test) | HoldCaptureIntegrationTest.fullCaptureMarksHoldCapturedAndFreesHeldBalance |
| H12 | No idempotency-conflict detection for holds | fixed (test) | HoldServiceIntegrationTest.sameIdempotencyKeyWithADifferentBodyIsAConflict |
| H13 | Reversals assume clearing account; only USD seeded | fixed (test) | SchemaMigrationIntegrationTest.externalClearingAccountsAreSeededForEveryPlatformCurrency; WithdrawalResolutionServiceIntegrationTest.reversalDebitsTheStoredClearingAccount |
| H14 | Transient ledger error marks deposit REJECTED | fixed (test) | DepositServiceIntegrationTest.transientLedgerFailureLeavesTheDepositRetryableAndTheRedeliveryCreditsIt |
| H15 | Exception permanently kills Debezium engine | fixed (partly tested: in-place retry and health state have tests; the restart callback in DebeziumEngineLifecycle has none) | OutboxChangeConsumerTest.transientDatabaseFailureIsRetriedInPlaceInsteadOfThrown; CdcEngineHealthIndicatorTest.downWhenEngineDiedAndRestartIsPending |
| B0 | Testcontainers cannot talk to Docker | fixed (build) | pom.xml testcontainers.version 2.0.5; the integration tests ran |

"fixed (test)" means the code was read for the fix or its marker and the named test exists and passed; the tests were not re-run against the unfixed code. Medium and Low items were not checked.
