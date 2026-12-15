# RFC 0003: Failure and Recovery

- Status: Draft, started 2026-12-07 (sub-project 2, Task 14). Grows with each sub-project; every `pending` row is owned by the sub-project named in it and must be replaced by a real test link before that sub-project is done.
- Authority: design spec rev 3, RFC 0001 (Seat ownership and concurrency, with errata 1-5), project-rules.md sections 3 and 4. If this RFC and the spec disagree, the spec wins.
- Scope: what each dependency failure does to each seat workflow step, and which test proves it. Section 2 covers the Seat and Waiting Room side; section 3 holds the booking, payment and provider rows of RFC 0002 (added 2026-12-13, sub-project 3).

## 1. How to read the table

Rows are a dependency that fails (or a process that dies at a precise point); columns are the workflow steps. A cell states the expected behavior and the test that proves it. Test names are Go test functions; paths are relative to `services/`. Tests marked (int) need the Compose stack and run in `make test-int`.

Steps: **hold** (Lua script), **reserve** (`ReserveSeats`, two-stage), **confirm** (`ConfirmSeats`), **release** (conditional delete, cancel or payment failure), **expiry** (sweeper), **feed** (live seat WebSocket).

Principles that every cell must respect: Postgres is the final authority on seats; Redis down means holds fail closed (never a Postgres shortcut); no failure may produce two owners of one seat; no unconditional delete exists; every consumer deduplicates on `eventId`.

## 2. Dependency x step

### 2.1 Redis lost, restarted, restored or failed over

| Step | Expected behavior | Proof |
|---|---|---|
| hold | Fails closed (`503`) while Redis is unreachable or the generation is not yet bumped. After a restart, snapshot restore or `sf:gen` loss the generation is bumped exactly once across replicas under an advisory lock; old holds are `STALE_GENERATION`. | `seat/internal/generation/generation_test.go`: `TestRedisRestartBumpsExactlyOnceAcrossReplicas`, `TestOldGenerationHoldIsStaleAfterBump`, `TestRedisUnreachableFailsClosed`, `TestGenKeyDeletedBumps`, `TestSnapshotRestartKeepingGenKeyBumpsOnce`. Hold API: `seat/internal/hold/integration_test.go` `TestFailClosedOnRedisAndGeneration` (int). |
| reserve | Fails closed while Redis or the generation is unavailable; a fencing token from an older generation is rejected, re-checked under `FOR SHARE` inside the transaction. | `seat/internal/reserve/reserve_test.go`: `TestFailsClosedWhenGenerationNotReadyOrRedisDown`, `TestFencingGenerationBumpInvalidatesOldToken`, `TestFencingGenerationReCheckedUnderShareLock` (int). |
| reserve (reply of `to_reserving.lua` lost) | `503 REDIS_UNAVAILABLE`; the hold goes back to `HELD` with its original expiry only if this attempt had moved it, never another attempt's `RESERVING` hold. If the restore fails too, the `RESERVING` TTL frees the keys. | `seat/internal/reserve/reserve_test.go`: `TestTransientFailureKeepsHold/ToReserving_reply_lost`, `TestFailedAttemptLeavesAnotherAttemptsHoldReserving`; `redisgate/gate_test.go`: `TestRestoreHeldPutsTheOriginalHoldBack`, `TestRestoreHeldRefusals`, `TestRestoreHeldRemovesAnExpiredHold`, `TestToReservingReSendOfTheSameAttempt` (int). |
| confirm | Postgres commit is the decision; a failed Redis step never fails the confirm. A `redis_repair` row is the retry; the sweeper heals. A confirmed seat stays refused after Redis loss via rebuild. | `seat/internal/reserve/confirm_test.go`: `TestConfirmSucceedsWhenRedisStepFailsAndRepairHeals`, `TestConfirmedSeatStaysRefusedAfterRedisLossViaRebuild` (int). |
| release | Postgres delete commits with a `redis_cleanup` row in the same transaction; failed Redis clear is retried with backoff and never harms a newer owner. | `seat/internal/reserve/release_test.go`: `TestReleaseSucceedsWhenRedisCleanupFails`, `TestCancelledReleaseWithRedisDownIsHealedBySweeper`, `TestRetriedCleanupNeverHarmsANewOwner` (int). |
| expiry | Expiry decides in Postgres; Redis cleanup is queued and retried. | `seat/internal/reserve/sweeper_test.go`: `TestSweepExpiresRowsAndCleansRedis`; `release_test.go` `TestExpiryWithRedisDownQueuesCleanupAndBacksOff` (int). |
| rebuild | After Redis loss, owner markers are rebuilt from Postgres once per show per generation; a rebuilt seat survives stale-hold cleanup; the rebuild fails closed on a generation change. | `seat/internal/reserve/recovery_test.go`: `TestRebuildRedisRestoresSeatKeysFromPostgres`, `TestEnsureRebuiltRunsOncePerGeneration`, `TestRebuildFailsClosedAndDoesNotRecordOnGenerationChange`, `TestRebuiltSeatSurvivesStaleHoldCleanup` (int). |
| feed | Redis pub/sub loss never fails or delays a hold; clients resync from the snapshot (Postgres overrides stale Redis). | `seat/internal/feed/scenarios_integration_test.go`: `TestFeedFailureNeverFailsOrDelaysAHold`, `TestSnapshotPostgresOverridesStaleRedis`; `feed/hub_integration_test.go` `TestResyncAfterSubscriberReconnect` (int). |
| waiting room | Join and status fail closed (`503 QUEUE_UNAVAILABLE`); admission leases live in Redis only. Loss of Redis loses queue positions, which is accepted (users rejoin). | `waiting-room/internal/api/handlers_test.go` (queue backend errors map to `503 QUEUE_UNAVAILABLE`). Redis-loss behavior of the queue itself: `pending` (sub-project 8 chaos suite, Toxiproxy). |

### 2.2 Postgres unavailable or slow

| Step | Expected behavior | Proof |
|---|---|---|
| hold | Hold needs the generation to be ready; a Postgres error while checking it fails closed. Holds do not write Postgres. | `seat/internal/generation/generation_test.go`: `TestPostgresErrorFailsClosed`, `TestNotReadyWhileAdvisoryLockHeld`. |
| reserve | Commit outcome unknown returns `503 DB_UNAVAILABLE`; retrying the same `bookingId` is idempotent and never double-inserts. A rollback leaves no partial rows; a definitive failure frees the Redis keys (a transient one: next row). | `seat/internal/reserve/reserve_test.go`: `TestBeforeCommitFailureRollsBackAndFreesKeys`, `TestReserveIdempotentRetry`, `TestConcurrentDuplicateReserve`, `TestConflictReportsAllConflictingSeatsAndLeavesNoPartialRows` (int). |
| reserve (transient failure before commit) | `503` (`DB_UNAVAILABLE`, `GENERATION_RECOVERING`); the hold goes back to `HELD` with its original expiry (removed if that has passed) and the same `bookingId` can be retried. Definitive failures still release the hold. A replay that finds the committed booking's hold `HELD` writes owner markers and drops the hold records. | `seat/internal/reserve/reserve_test.go`: `TestTransientFailureKeepsHold`, `TestTransientFailureAfterHoldExpiryRemovesHold`, `TestDefinitiveFailureStillReleasesHold`, `TestReplayOverAHeldRecordRepairsAndDropsIt`, `TestUnknownCommitLeavesTheHoldReserving`, `TestFailedRestoreLeavesTheReservingTTLAsBackstop`, `TestRefusedRestoreIsLoggedAndResynced` (int). |
| confirm | Commit failure is `503` and retryable; confirm is idempotent and writes `SeatsConfirmed` once. | `seat/internal/reserve/confirm_test.go`: `TestConfirmIsIdempotentAndWritesOneEvent`, `TestConcurrentFirstConfirmsWriteExactlyOneEvent` (int). |
| release / expiry | Conditional on `(booking_id, ownership_version)`; stale versions change nothing; two sweepers never double-release. | `seat/internal/reserve/release_test.go`: `TestReleaseWrongVersionIsStaleAndChangesNothing`, `TestDelayedReleaseAfterRebookLeavesNewOwnerUntouched`; `sweeper_test.go` `TestTwoSweepersNeverDoubleRelease` (int). |
| feed | The snapshot reads Postgres; the live feed itself is Redis-only. | `seat/internal/feed/scenarios_integration_test.go`: `TestSnapshotReflectsHoldReservationAndConfirmation` (int). |

### 2.3 Seat process killed at a precise point

| Crash point | Expected behavior | Proof |
|---|---|---|
| After `HELD -> RESERVING`, before the Postgres transaction | The `RESERVING` keys expire after their short TTL; nothing is owned in Postgres. | `seat/internal/reserve/reserve_test.go` `TestCrashAfterToReservingFreesKeysAfterTTL` (int). |
| After the Postgres commit, before Redis `RESERVED` | Postgres owns the seats; the retry (same `bookingId`) is a success and repairs Redis with owner markers. | `TestCrashAfterCommitBeforeToReservedThenRetryRepairs` (int). |
| Retry while the first attempt is in flight | `409 RESERVE_IN_PROGRESS`, never a second reservation. | `TestRetryWhileReservingIsInFlight`, `TestSecondInsertBlocksOnUncommittedFirstThenConflicts` (int). |
| Mid-hold (Lua is atomic) | Either all seat keys are written or none. | `seat/internal/redisgate/gate_test.go` (Lua unit tests, real Redis); orphaned-hold recovery: `seat/internal/hold/integration_test.go` `TestOrphanedHoldIsRecoveredNotDuplicated` (int). |
| After outbox commit, before Kafka publish (relay killed) | The row stays unpublished and is redelivered; consumers deduplicate. | `seat/internal/outbox/relay_test.go`: `TestRelayCrashBeforeMarkRedeliversAndInboxDedupes`, `TestRelayPartialFailureMarksOnlyAckedRows`, `TestTwoRelaysNeverDeliverSameRowConcurrently` (int). |
| Sweeper killed mid-batch | Each booking expires in its own transaction (`SKIP LOCKED`); never a subset of a booking. | `seat/internal/reserve/sweeper_test.go`: `TestSweepNeverExpiresASubsetOfABooking`, `TestSweepSkipsLockedRows`, `TestConfirmSweeperRaceIsConsistent` (int). |

### 2.4 Kafka unavailable, duplicated or poisoned

| Step | Expected behavior | Proof |
|---|---|---|
| any producer step | Events are written to the outbox in the business transaction; Kafka down only delays publication; `aggregateSeq` is gapless for committed events. | `seat/internal/outbox/outbox_test.go`: `TestAddAssignsGaplessSeqPerAggregate`, `TestRollbackDoesNotConsumeSeq`, `TestConcurrentWritersSerializePerAggregate` (int). |
| consumers (booking and catalog events) | Duplicate `eventId` is a no-op (inbox row in the same transaction); poison messages go to the DLQ with the original `eventId`; a DLQ produce failure does not commit the offset. | `seat/internal/inbox/inbox_test.go`: `TestDoRunsOnce`, `TestDoConcurrentSameEventRunsOnce`, `TestDoDedupesPerConsumer`; `kafka_test.go`: `TestPoisonMessageLandsOnDLQWithOriginalEventID`, `TestDLQProduceFailureDoesNotCommit` (int). |
| expiry vs payment unknown | A reservation flagged payment-unknown is skipped until `reserved_until` + hard cap. | `seat/internal/reserve/sweeper_test.go`: `TestSweepSkipsPaymentUnknownUntilHardCap`, `TestHeldBackRowsDoNotStarveTheBatch`; `seat/internal/inbox/booking_consumer_test.go` `TestBookingConsumerSetsAndClearsTheFlag` (int). |
| show changed/cancelled (catalog event) | Holds of that show only are invalidated; redelivery heals; old `showVersion` is refused by reserve. | `seat/internal/inbox/catalog_consumer_test.go`: `TestInvalidationOnlyTouchesTargetShow`, `TestInvalidationHealsOnRedelivery`; `reserve_test.go` `TestOutdatedShowVersionRejected` (int). |
| Kafka outage while `make loadtest` runs | Seat hold path is unaffected (holds do not touch Kafka); backlog drains afterwards. | Proven by `tests/chaos` (`KafkaChaosIT`, 2026-12-15): outbox backlog grows during a SIGKILL and a graceful stop, drains to 0, all journeys CONFIRMED, audit has no gap; the run is under 90 journeys, not the k6 spike. |

### 2.5 Keycloak / JWKS unavailable

| Step | Expected behavior | Proof |
|---|---|---|
| all authenticated endpoints | A warm JWKS cache keeps serving; a cold cache with the provider down yields `503 AUTH_UNAVAILABLE`, never `200`; unknown `kid` refresh is bounded. | `libs/platform/authn/authn_test.go`: `TestStaleCacheServedWhenJWKSDown`, `TestColdStartJWKSDownBoundedFetches`, `TestForcedRefreshUnknownKid`. End-to-end with a live identity provider: `tools/checks/seat.sh`, `tools/checks/waiting-room.sh` (`make smoke`). |
| Waiting Room admission | Seat verifies the signature offline with the public key; Keycloak is not on the hold path after login. | `tools/checks/waiting-room.sh`; `seat/internal/hold/integration_test.go` `TestHotShowAdmissionWithRealRevocationKey` (int). |

### 2.6 Process roles: relay, sweeper, generation manager, waiting-room scheduler

| Process | Failure | Expected behavior | Proof |
|---|---|---|---|
| Outbox relay | killed or duplicated replicas | `FOR UPDATE SKIP LOCKED`: no row is delivered by two relays at once; published marks only acked rows. | `seat/internal/outbox/relay_test.go` (above). |
| Expiry sweeper | killed, two replicas | Idempotent, transactional per booking; leftovers retried. | `seat/internal/reserve/sweeper_test.go`: `TestSweeperRunStopsOnCancelAndSweepsPeriodically`, `TestTwoSweepersNeverDoubleRelease`. |
| Generation manager | replica starts while another bumps | Advisory lock; one bump; not ready while held. | `seat/internal/generation/generation_test.go`: `TestNotReadyWhileAdvisoryLockHeld`, `TestRunStopsOnCancel`. |
| Waiting-room scheduler | leader dies | Another replica takes the leader lock after `LEADER_TTL`; admission rate preserved. | `waiting-room/internal/admit/integration_test.go`: `TestSchedulerAdmitsAtConfiguredRate`, `TestTwoSchedulersOnlyLeaderAdmitsAndStopReleasesLock`; `scheduler_test.go`: `TestNotLeaderAdmitsNothingAndKeepsNoBudget`. |
| Waiting-room rate and FIFO at 10,000 users | n/a (load) | Admission rate within +-10% of `ADMIT_PER_SEC`; positions never regress. | `loadtest/waiting-room.js` (run by hand; results only from real runs). |

### 2.7 Whole-system invariants after load

| Check | Proof |
|---|---|
| No duplicate seats, history and outbox complete, `ownership_version` unique, confirmed deadlines infinite, Redis names the Postgres owner | `loadtest/invariants.sql` and `tools/reconcile`: `tools/reconcile/integration_test.go` (each check flagged by deliberately inconsistent rows; clean DB reports zero); `make reconcile` after every `make loadtest`. |
| 500 seats, 10,000 racers: at most one owner per seat | `seat/internal/hold/integration_test.go` `TestRace100UsersOneSeat`, `TestRace100UsersTenSeats`; `seat/internal/reserve/race_test.go` `TestRaceNoDoubleOwnership` (int); the 1,000 and 10,000 VU runs (`pending`: results file, Task 14 part B). |

## 3. Booking, Payment and provider (RFC 0002 section 12)

One row per row of RFC 0002 section 12. The test names there were written before the code; the names here are the ones that exist.

**Count (75 rows: 19 X, 43 F, 7 W, 6 M): 68 covered, 7 partial (F14, F22, F25, F27, F31, F44, W5), 0 with no test.**

What "covered" means here:

- The named tests were found and read; they were not run when this section was written.
- A crash is mostly staged: the test leaves the rows as a dead process would (inline run off, lease expired, hook or trigger throwing) and runs the recovery. Real process kills are in `services/ledger/failure` and in the end-to-end tests.
- Booking tests run against stub Seat and Payment services, Payment tests against a stub provider. Where a behaviour crosses services, both halves are named.
- `PENDING (Task 41)` marks an end-to-end test (`tests/e2e-checkout`) that is being finished; it is extra evidence only, no row counts on it, and no pass is claimed for it.

Path prefixes (the class name is the file name, plus `.java`):

| Prefix | Path |
|---|---|
| `BK` | `services/booking/src/test/java/dev/seatflow/booking/` |
| `PY` | `services/payment/src/test/java/dev/seatflow/payment/` |
| `NT` | `services/notification/src/test/java/dev/seatflow/notification/` |
| `LG` | `services/ledger/ledger-service/src/test/java/com/ledger/ledgerservice/` |
| `PF` | `libs/platform/java/src/test/java/dev/seatflow/platform/` |
| `ST` | `services/seat/internal/` (Go) |
| `E2E` | `tests/e2e-checkout/src/test/java/dev/seatflow/e2e/` |
| `LF` | `services/ledger/failure/` (shell scenarios, `make -C services/ledger failure-test`; recorded passes: `docs/ledger/provider-failure-tests.md`) |

### 3.1 Crash points

| # | Crash or loss: recovery | Status | Proof | Not covered / note |
|---|---|---|---|---|
| X1 | After B1, before reserve: saga sweep reserves | covered | `BK` `CheckoutCrashIT.afterCreate`; dead lease holder: `.afterTheReserveStartedAndTheLeaseHolderDied` | |
| X2 | Seat committed, answer lost: replay by `bookingId` | covered | `BK` `CheckoutCrashIT.seatCommittedNoReply`; Seat side `ST` `reserve/reserve_test.go` `TestReserveIdempotentRetry` | Real kill: `E2E` `FailureE2EIT.checkoutCrashSeatCommittedNoReply`, PENDING (Task 41) |
| X3 | After B5, before Payment create: `START_PAYMENT` retries with the stored token | covered | `BK` `PaymentStartIT.crashBeforeCall` | |
| X4 | Payment row, worker not started: lease claim | covered | `PY` `PaymentWorkerIT.crashAfterInitiated` | |
| X5 | Request sent to provider, Payment died: lease expiry, then query by reference | covered | `PY` `PaymentWorkerIT.crashDuringProviderCallIsFoundByLeaseExpiryThenQueried` | |
| X6 | Provider row committed, card call lost: provider sweep queries by key | covered | `LG` `provider/ProviderRecoveryIT.aCrashAnywhereIsRecovered` (`created`, `after-authorize`); `provider/CardPaymentIT.aLostAnswerIsRecoveredByTheSweep` | |
| X7 | Card captured, posting not done: provider sweep posts | covered | `LG` `provider/ProviderRecoveryIT.aCrashAnywhereIsRecovered` (`after-capture`, `before-posting`); `LF` `02-kill-after-capture.sh` | |
| X8 | Posted, webhook not delivered: dispatcher resumes, Payment queries after 5 s | covered | `LG` `webhook/WebhookDispatcherIT.crashBeforeSend`, `.aClaimThatDiesIsSentAgainOnlyAfterTheLease`; `PY` `StatusQueryIT.settlesWithoutWebhook`; `BK` `MissingEventIT.aLostSettlementReachesConfirmingSeatsAndThenConfirmed` (event lost on the way to Booking) | |
| X9 | Webhook received, crash before commit: no `2xx`, redelivery applies once | covered | `PY` `WebhookReceiverIT.crashBeforeCommit` | |
| X10 | `SETTLED` committed, relay not run: outbox relay | covered | `PF` `outbox/OutboxRelayIT.crashBeforePublish`, `.aFailureBetweenAckAndMarkRedeliversTheSameEventId` | Shared relay, not repeated per service |
| X11 | After B6, before confirm: confirm sweep | covered | `BK` `ConfirmCrashIT.beforeCall` | |
| X12 | Seat confirmed, before B14: replay `alreadyConfirmed` or `SeatsConfirmed` | covered | `BK` `ConfirmCrashIT.afterSeatCommit`, `.seatsConfirmedFirstMakesTheStepANoOp` | Real kill: `E2E` `FailureE2EIT.confirmCrashAfterSeatCommit`, PENDING (Task 41) |
| X13 | After B14, before mail: relay; unique `(booking, kind)` | covered | Relay as X10; `NT` `NotificationIT.duplicateSendsOneMail` | Delivery is at least once by design |
| X14 | After B17, before release: saga sweep; refund proceeds | covered | `BK` `CancelCrashIT.beforeRelease`; refund does not wait: `CancelReleaseIT.alertsWhilePending` | |
| X15 | Released, before B19: replay `alreadyReleased` | covered | `BK` `CancelCrashIT.afterRelease`, `.theSeatsReleasedEventAloneCancelsAndTheStepStillFinishes` | Real kill: `E2E` `FailureE2EIT.cancelCrashAfterRelease`, PENDING (Task 41) |
| X16 | After a `RELEASE_SEATS` decision (B4, B7, B9, B12, B13, B16): saga sweep releases, else Seat expiry | covered | `BK` `ReleaseCrashIT.eachDecision`; `ST` `reserve/sweeper_test.go` `TestSweepExpiresRowsAndCleansRedis` | |
| X17 | Refund sent, Payment died: query by reference, same key | covered | `PY` `RefundCrashIT.duringProviderCallTheRestartQueriesAndNeverSendsASecondRefund`, `.beforeTheProviderCallTheSameReferenceIsSentOnceAfterTheQuery` | |
| X18 | Card refunded, refund posting not done: provider sweep posts | covered | `LG` `provider/ProviderRefundIT.crashBeforePostingEndsWithOneCardRefundAndOnePosting`, `.crashAfterTheCardRefundSendsTheSameKeyAgain`; `LF` `03-kill-during-refund.sh` | |
| X19 | Void requested, provider died: sweep queries the void | covered | `LG` `provider/ProviderVoidIT.crashDuringVoid`; `LF` `04-kill-during-void.sh` | |

### 3.2 Dependencies and timing

| # | Condition: behaviour | Status | Proof | Not covered / note |
|---|---|---|---|---|
| F1 | Seat transient 503 or `RESERVE_IN_PROGRESS`: retry the same id | covered | `BK` `ReserveTransientIT.eachCode` | |
| F2 | Seat DB fails before commit, Redis up: hold kept, retry succeeds | covered | `ST` `reserve/reserve_test.go` `TestTransientFailureKeepsHold`; `BK` `ReserveTransientIT.eachCode` (`DB_UNAVAILABLE`) | `E2E` `FailureE2EIT.freshReserveAfterDbBlip`, PENDING (Task 41) |
| F3 | As F2 but the hold cannot be restored: `HOLD_INVALID`, B4 | covered | `BK` `ReserveDefinitiveIT.holdLostAfterDbError`; `ST` `reserve/reserve_test.go` `TestFailedRestoreLeavesTheReservingTTLAsBackstop` | |
| F4 | Definitive Seat rejection: B4 | covered | `BK` `ReserveDefinitiveIT.eachCode` | |
| F5 | Create answers `BOOKING_CLOSED` or `PAY_BY_EXPIRED`: B7 and release; anything else retries and alerts | covered | `BK` `PaymentStartIT.definitiveRejection`, `.otherErrorsRetry` | |
| F6 | Compensation before any payment row: `NO_PAYMENT`; late create refused | covered | `PY` `BookingFlagIT.noLateCharge`, `.oneHundredRacesOfCreateAgainstCompensating` | |
| F7 | Card declined or insufficient funds: `FAILED`, B7 | covered | `LG` `provider/CardPaymentIT.aDeclinedAuthorizeFailsThePayment`, `.aDeclinedCaptureFailsThePaymentAndOwesAVoid` (both cases); `PY` `PaymentWorkerIT.declineFailsDefinitivelyAndDropsTheToken`; `BK` `PaymentResultsIT.b7FromPaymentFailedDropsTheTokenAndReleases` | `E2E` `PaymentScenarioIT.decline`, `.insufficientFunds`, PENDING (Task 41) |
| F8 | Card timeout, applied: `processing`, then `succeeded` | covered | `LG` `provider/CardPaymentIT.aLostAnswerIsRecoveredByTheSweep` (`TIMEOUT_APPLIED`); `LF` `05-gateway-down-and-slow.sh` (part B) | `E2E` `PaymentScenarioIT.timeoutApplied`, PENDING (Task 41) |
| F9 | Card timeout, not applied: tombstone after `captureBy`, `FAILED` | covered | `LG` `provider/CardPaymentIT.resolveOfAnUnappliedCaptureTombstonesItAndFails`; `PY` `PaymentProviderDownIT.backAfterPayByResolvesAndFailsWithTheTombstone`; `LF` `05-gateway-down-and-slow.sh` (parts C, D) | `E2E` `PaymentScenarioIT.timeoutNotApplied`, PENDING (Task 41) |
| F10 | Provider unreachable: `UNKNOWN`; resend before `payBy`, then resolve | covered | `PY` `PaymentProviderDownIT.providerDownLeavesUnknownThenResendsWithTheSameKeyBeforePayBy`, `.backAfterPayByResolvesAndFailsWithTheTombstone` | |
| F11 | Posting permanently fails after capture: tracked void | covered | `LG` `provider/ProviderVoidIT.voidsAndFails` | |
| F12 | Void keeps failing: `VOID_ESCALATED`, `attention`, alert, admin retry-void | covered | `LG` `provider/ProviderVoidIT.escalates`; `PY` `PaymentAttentionIT.anUnknownCapturedOrFailedPaymentIsEscalatedWithoutAStatusChange`, `AdminIdempotencyIT.retryVoidTheProviderAcceptsIsAppliedAndAuditedOncePerKey` | |
| F13 | Posting idempotency conflict: query by key, no void | covered | `LG` `provider/ProviderPostingIT.conflictNeverVoids`; `provider/ProviderRecoveryIT.aConflictingLedgerKeyIsRetriedEverMoreSlowlyAndNeverGivenUp` | |
| F14 | Seat sweeper versus payment in flight: flag at `reservedUntil - 45 s` keeps rows | **partial** | `BK` `FlagLeadIT.theFlagIsDueExactlyFortyFiveSecondsBeforeTheReservationEnds`; `ST` `inbox/booking_consumer_test.go` `TestBookingConsumerSetsAndClearsTheFlag`, `reserve/sweeper_test.go` `TestSweepSkipsPaymentUnknownUntilHardCap` | Each half only. The chain Booking event to Seat flag to skipped sweep is only in `E2E` `FailureE2EIT.sweeperDoesNotExpireInFlight`, PENDING (Task 41) |
| F15 | Flag not delivered in time: seats expire; later settlement is refunded 100% | covered | `BK` `FlagLeadIT.lateFlagRefunds`; `PY` `RefundCreatorIT.compensatingASettledPaymentRefundsItInFullInTheSameTransaction` | |
| F16 | Unknown past `unknownDeadline`: B13, late capture refunded | covered | `BK` `UnknownDeadlineIT.pastTheDeadlineTheBookingCompensatesAndALateSettlementStaysThere`; `PY` `BookingFlagIT.aSettledPaymentOwesItsRefundDurablyAndTheEventIsNotReprocessed` | |
| F17 | Settle after expiry: B16, refund | covered | `BK` `LateSettlementIT.settlementAfterTheBookingExpired`; `PY` `RefundCreatorIT.aPaymentThatSettledAfterCompensationIsRefundedBySweepExactlyOnce` | |
| F18 | `RESERVATION_LOST`: B15, refund | covered | `BK` `ConfirmLostIT.aLostReservationCompensatesAndIsRefunded` | `E2E` `FailureE2EIT.confirmLost`, PENDING (Task 41) |
| F19 | Seat down at confirm: wait, alert, no compensation | covered | `BK` `ConfirmTransientIT.seatDownKeepsTheBookingConfirmingUntilItAnswers` | |
| F20 | `STALE_OWNERSHIP` on release: stuck and alert | covered | `BK` `ReleaseStaleIT.neverSucceeds` | |
| F21 | Refund fails or stays unknown: escalated; seats already free | covered | `PY` `RefundEscalationIT.aFailedProviderRefundIsEscalatedAndAnAdminRetryReopensItWithoutReservingTwice`, `.aPendingRefundTheProviderNeverShowsIsEscalatedAfterABoundedNumberOfQueries`, `RefundWorkerIT.twentyAnsweredTooManyRequestsEscalateAndKeepTheReservation`, `.aRefundUnsettledOverAnHourIsAlertedOnce` | A plain outage alerts and does not escalate (RFC 0002 5.3) |
| F22 | Kafka down: outbox accumulates; sweeps and queries progress; flag cannot reach Seat (F15) | **partial** | `BK` `KafkaOutageIT.theOutboxGrowsTheSweepsGoOnAndDeliveryResumes`; `PF` `outbox/OutboxRelayIT.withTheBrokerDownNothingIsMarkedAndTheCallIsBounded` | Booking only, with a stub Payment. No test runs Payment's workers or webhook receiver with the broker down; no whole-stack Kafka outage (the RFC 0002 e2e name has no test) |
| F23 | Booking or Payment Postgres down: 503, offsets not committed, webhook not acked | covered | `BK` `DbOutageIT.requestsGet503AndNoOffsetIsCommittedUntilTheDatabaseIsBack`; `PY` `DbOutageIT.nothingIsAcknowledgedUntilTheDatabaseIsBack` | |
| F24 | Redis down: Seat 503 (then F1); confirm and release still work | covered | `ST` `reserve/reserve_test.go` `TestFailsClosedWhenGenerationNotReadyOrRedisDown`, `reserve/confirm_test.go` `TestConfirmSucceedsWhenRedisStepFailsAndRepairHeals`, `reserve/release_test.go` `TestReleaseSucceedsWhenRedisCleanupFails`; `BK` `ReserveTransientIT.eachCode` (`REDIS_UNAVAILABLE`) | `E2E` `FailureE2EIT.redisDownCheckout`, PENDING (Task 41) |
| F25 | Keycloak down: cached token; steps retry | **partial** | `PF` `security/ServiceTokenIT.endpointDownReturnsAStillValidCachedToken`, `.endpointDownWithoutAValidTokenFailsRetryablyAndRecovers`; `BK` `seat/SeatClientTest.withoutServiceCredentialsNothingIsSentAndTheResultIsARetry` | No test runs a saga step with the token endpoint down; the Payment client's `NO_SERVICE_TOKEN` branch has no test |
| F26 | SMTP down: send worker retries and alerts; consumer and booking unaffected | covered | `NT` `NotificationIT.smtpDown` | |
| F27 | Pricing or policy source down at create: `503`, nothing written; cached policy only under 24 h old | **partial** | `BK` `CreateBookingIT.dependencyDownThenRecoveryThenStalePolicy`; `policy/PolicyCacheTest.paymentDownAtTwentyThreeHoursFiftyNineReturnsTheCachedCopy`, `.paymentDownAtTwentyFourHoursIs503` | Policy only. Pricing is a fixture file read at start, so "pricing source down" has no behaviour or test until Catalog exists |
| F28 | Crash mid-saga, two workers: lease and version guard | covered | `BK` `SagaLeaseIT.twoSweepsMakeOneSeatCallPerStep`, `.aStaleLeaseHolderLosesOnTheStepAndOnTheBookingVersion`, `.aLateWorkerCannotWriteAStepAnotherWorkerLeased` | |
| F29 | Create applied, response lost, resend after `captureBy` or token expiry: stored object, no `422` | covered | `LG` `provider/ProviderReplayBeforeValidationIT.aReplayIsAnsweredBeforeAnyValidation` | |
| F30 | Retry of an accepted create after `pay_by`: stored payment replayed, no B7 | covered | `BK` `PaymentStartIT.replayAfterPayBy`; `PY` `PaymentCreateIT.createReplayAndExpiry` | |
| F31 | Provider answers `401`, `403`, `404`, `408`, `429` or an unlisted `409`: `UNKNOWN`, alert, never `FAILED` | **partial** | `PY` `PaymentWorkerIT.nonDefinitiveAnswersStayUnknownNeverFailed`; alert: `provider/ProviderClientTest.aWrongKeyIsUncertainNotFailed` (`401`), `.anUnexpectedClientErrorIsCountedAndAlerted` (bad base URL) | No test asserts the alert for `403`, `404`, `408`, `429` or an unlisted `409` |
| F32 | Posted record for a `FAILED` payment: P9, B16, 100% refund | covered | `PY` `LatePostingAfterFailedIT.p9ForcesTheFullRefundInTheSameTransaction`; `BK` `LateSettlementIT.aForcedRefundSettlementForAFailedPayment` | |
| F33 | `resolve` or attempt exhaustion races posting: one wins; never posted and `failed` | covered | `LG` `provider/ProviderResolveVsPostingIT.aCapturedPaymentIsPostedOrGivenUpNeverBoth` | |
| F35 | Create races the `resolve` tombstone: payment or tombstone, not both | covered | `LG` `provider/ProviderCreateVsResolveIT.createAndResolveOfOneReferenceNeverBothWin` | |
| F36 | Refund or void retried after a definitive refusal: new attempt number; never twice | covered | `LG` `provider/ProviderRetryAfterRefusalIT.refusedThenAllowedUsesTheNextKey`, `.neverTwoSuccessfulOperations`; `provider/ProviderRefundIT.aRefusedCardRefundFailsReleasesTheCapAndARetryUsesANewKey` | |
| F37 | Void permanently refused: operator refunds the capture, `FAILED` | covered | `LG` `provider/ProviderVoidIT.refundInsteadOfVoid` | |
| F38 | Refund request rejected by Payment: escalated row, alert, admin retry | covered | `PY` `RefundRejectedIT.aPolicyRefundOverTheRemainingCapIsRejectedAndReservesOnlyWhatFits`, `RefundEscalationIT.aRetryOfARowRejectedAtCreationPaysThePaymentsOwnAmountNotTheRequestedOne`; alert: `BK` `InboxIT.thePaymentConsumer` | |
| F39 | Refund request event never processed: obligation sweep re-issues it | covered | `BK` `RefundObligationSweepIT.aLostRefundRequestOfACancellationIsIssuedAgain`, `.aLostBookingCompensatingIsIssuedAgainWhilePaymentHasNoRefund` | |
| F41 | Release keeps failing after B17: stays `CANCELLATION_PENDING`, retried, alerted; refund proceeds | covered | `BK` `CancelReleaseIT.alertsWhilePending` | |
| F42 | Internal endpoint called by the wrong service: `403` | covered | `PY` `InternalCallerAllowListIT.onlyTheBookingClientMayCall`, `.theReadEndpointIsAllowListedToo`; `BK` `NotificationContextIT.onlyTheNotificationServiceMayReadIt`; `ST` `api/router_test.go` `TestReservationRoutesAllowOnlyListedCallers`; `services/waiting-room/internal/api/router_test.go` `TestRevokeRouteAllowsOnlyListedCallers` | Seat and the Waiting Room check role `service` and `azp` (`SEAT_RESERVATION_CALLERS`, `WAITING_ROOM_REVOKE_CALLERS`, default `seatflow-booking`) |
| F43 | Admin request refused or failed: `admin.actions` event; duplicate: idempotent replay | covered | `PY` `AdminAuditIT.aSupportTokenGets403AndOneDeniedEventAndNothingChanges`, `.retryingASettledRefundIs409AndOneFailedEvent`, `AdminIdempotencyIT.theSameKeyTwiceRetriesOnceAndReplaysTheSameAnswerWithTheSameProviderKey`; `PF` `admin/AdminGuardIT.anApiExceptionRollsBackAndIsAuditedOnce` | |
| F44 | Posted amount or currency wrong: never confirmed; exactly the posted amount refunded, seats released, alert | **partial** | `PY` `MismatchedPostingIT.refundsExactlyPosted` (below and above), `.neverConfirms`; `BK` `PaymentResultsIT.b16ForAWrongAmountAWrongCurrencyAForcedRefundAndAMismatchNeverConfirms`, `ReleaseCrashIT.eachDecision` (B16) | No test asserts the alert for a mismatch |
| F45 | Webhook shows a wrong amount: the status query decides; unreachable: retried, no refund | covered | `PY` `MismatchedPostingIT.queryDecides`, `.anInconclusiveQueryIsNeverAMismatch` | |

### 3.3 Messages, webhooks, races

| # | Case: behaviour | Status | Proof | Not covered / note |
|---|---|---|---|---|
| W1 | Bad signature or stale `t`: `401`, nothing written | covered | `PY` `WebhookReceiverIT.aBadMissingOrStaleSignatureIs401AndNothingIsWritten`; `webhook/WebhookSignatureTest.theContractVectorVerifiesInsideTheWindowOnly`, `.aFlippedBodyByteOrAnotherSecretOrAFlippedSignatureFails` | |
| W2 | Duplicate webhook: inbox no-op | covered | `PY` `WebhookReceiverIT.duplicate`, `InboxIT.theProviderWebhook` | |
| W3 | Webhook before the create response: P6 | covered | `PY` `WebhookReceiverIT.beforeResponse` | |
| W4 | Webhook after a query settled it: no-op | covered | `PY` `WebhookReceiverIT.afterQuery` | |
| W5 | Authentic but mismatched: quarantine without inbox row, alert; redelivery after a fix applies | **partial** | `PY` `WebhookReceiverIT.mismatch`, `.redeliverAfterFix`; amount or currency continues as F44 | No test asserts the `WEBHOOK_QUARANTINED` alert |
| W6 | Receiver down for hours: retries, `DEAD`, redeliver | covered | `LG` `webhook/WebhookDispatcherIT.aFailureBacksOffDoublingToFiveMinutes`, `.deadAndRedeliver`; `LF` `06-webhook-sink-down.sh` | |
| W7 | Two dispatcher replicas: `SKIP LOCKED` | covered | `LG` `webhook/WebhookDispatcherIT.twoReplicas` | |
| M1 | Duplicate Kafka event: inbox no-op, each consumer | covered | `BK` `InboxIT.thePaymentConsumer`, `.theSeatConsumer`; `PY` `InboxIT.bookingCompensating`, `.bookingExpiredAndBookingFailed`, `.refundRequested`; `NT` `NotificationIT.duplicateSendsOneMail`; `ST` `inbox/inbox_test.go` `TestDoRunsOnce` | |
| M2 | `SeatsExpired` and `PaymentSettled` in either order: refund | covered | `BK` `EventOrderingIT.expiryVsSettle` | |
| M3 | Refund events before `PaymentSettled`: B20/B22 from dead states | covered | `BK` `EventOrderingIT.refundFirst`, `.refundBeforeMismatch` | |
| M4 | Poison message: DLQ with original id; a transient error never dead-letters | covered | `BK` `ConsumerDlqIT.poisonGoesToTheDeadLetterTopicWithItsOriginalEventId`, `.aStoppedDatabaseDoesNotDeadLetter`; `PF` `inbox/ConsumerDlqIT.anOutageLongerThanAnyRetryCountNeverDeadLettersAndRecovers` | |
| M5 | Concurrent cancel clicks: one decision | covered | `BK` `CancelRaceIT.differentKeysOneWinsAndTheRestAreRefused`, `.oneKeyEveryClickGetsTheSameDecision` | |
| M8 | Concurrent refunds: cap holds in both systems | covered | `PY` `RefundCapConcurrencyIT.tenThreadsUnderBothLocksCreateOneRefund`; `LG` `RefundCapConcurrencyIT.concurrentRefundsNeverExceedTheCharge`, `provider/ProviderRefundCapConcurrencyIT.tenConcurrentRefundsOfAFifthEachAcceptExactlyFive` | |

## 4. Pending rows (owned elsewhere)

| Dependency x step | Owner | Status |
|---|---|---|
| Kafka outage with the full stack under load, Redis loss under load, kill-mid-reserve under load | `tests/chaos` (`make test-chaos`; killed with `docker kill` under 60-90 journeys, not Toxiproxy and not the k6 spike); three consecutive green passes 2026-12-15 | done at that scale; under the full k6 spike not run |
| HPA scale-out of Seat/Waiting Room/Booking while the spike runs | Sub-project 8 | pending |
| Audit consumption of Seat events including gaps (`GAP` records) | Sub-project 4 (Audit) | pending |
| Show cancelled in Catalog: bookings in the lag window compensated | Booking | built: `ShowCancelledIT` (sweep, RFC 0002 7.3) |
