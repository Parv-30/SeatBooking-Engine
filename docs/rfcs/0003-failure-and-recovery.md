# RFC 0003: Failure and Recovery

- Status: Draft, started 2026-12-07 (sub-project 2, Task 14). Grows with each sub-project; every `pending` row is owned by the sub-project named in it and must be replaced by a real test link before that sub-project is done.
- Authority: design spec rev 3, RFC 0001 (Seat ownership and concurrency, with errata 1-5), project-rules.md sections 3 and 4. If this RFC and the spec disagree, the spec wins.
- Scope: what each dependency failure does to each seat workflow step, and which test proves it. RFC 0002 (booking and payment sagas) will add the saga rows; the Redis/Postgres/Kafka rows here already cover the Seat and Waiting Room side.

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
| Kafka outage while `make loadtest` runs | Seat hold path is unaffected (holds do not touch Kafka); backlog drains afterwards. | `pending`: sub-project 8 chaos suite (Toxiproxy). |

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

## 3. Pending rows (owned elsewhere)

| Dependency x step | Owner | Status |
|---|---|---|
| Booking crashes after `ConfirmSeats` succeeded (recover by replay or `SeatsConfirmed`) | Sub-project 3 (Booking and Payment), RFC 0002 | pending |
| Payment unknown / timeout: reconcile by idempotency key, expiry skip until resolved | Sub-project 3 | pending (Seat side done: 2.4) |
| Ledger event never arrives: timeout sweep, confirm or cancel | Sub-project 3 | pending |
| Reservation lost or expired with payment taken: automatic 100% refund | Sub-project 3 | pending |
| Crash mid-saga: recovery sweep from `saga_state` | Sub-project 3 | pending |
| Kafka outage with the full stack under load, Redis loss under load, kill-mid-reserve under load | Sub-project 8 (chaos tests, Toxiproxy) | pending |
| HPA scale-out of Seat/Waiting Room/Booking while the spike runs | Sub-project 8 | pending |
| Audit consumption of Seat events including gaps (`GAP` records) | Sub-project 4 (Audit) | pending |
| Show cancelled in Catalog: bookings in the lag window compensated | none | deferred (D20, `docs/deferred-scope.md`) |
