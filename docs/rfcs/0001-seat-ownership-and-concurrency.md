# RFC 0001: Seat Ownership and Concurrency

- Status: Accepted 2026-12-06 (decisions in section 13 approved by the owner; gate for sub-project 2, Seat Service + Waiting Room). Amendment 1 (2026-12-07) in section 5 is approved and implemented.
- Date: 2026-12-06
- Authority: design spec rev 3 (`docs/design/2026-12-06-booking-engine-design.md`, sections 4.1-4.5, 6). If this RFC and the spec disagree, the spec wins and this RFC is wrong.
- Scope: Seat Service ownership model, Redis hold script, generation fencing, `ReserveSeats` / `ConfirmSeats` / release, expiry, recovery, show-change handling, live feed. Out of scope: booking and payment sagas (RFC 0002), waiting-room internals beyond the token contract.

## 1. Problem

10,000 users compete for ~500 seats on one show. Requirements, in priority order:

1. A seat is never owned by two bookings (hard invariant, checked by reconciliation).
2. A customer is never charged for a seat they cannot get.
3. The hot path (hold) stays under p99 150 ms.
4. Loss of Redis never loses a paid-for or payment-pending seat.

Redis is fast but not durable enough to be authoritative. Postgres is authoritative but too slow to arbitrate 10k racers directly. The design is therefore: **Redis is a front gate that sheds contention; Postgres is the only source of truth for ownership.**

## 2. Ownership model

Two layers, strictly ordered:

| Layer | Holds | Authority | Lifetime |
|---|---|---|---|
| Redis hold | `HELD`, `RESERVING`, `RESERVED` | Advisory (optimization) | 5 min TTL (`HELD`), ~10 s (`RESERVING`), reservation deadline (`RESERVED`) |
| Postgres `seat_booking` | `PENDING_PAYMENT`, `CONFIRMED` | **Final** | Until release or show end |

Rules:

- `seat_booking` primary key is `(show_id, seat_id)`. One row per currently-owned seat; a released seat has no row, so it can be rebooked without key conflicts. History goes to `seat_hold_history` (every ownership transition).
- Each row carries `booking_id`, `ownership_version` (drawn from a global Postgres sequence, see Erratum 1; never reused), `status`, `reserved_until`.
- Every mutation is conditional on `(booking_id, ownership_version)`. No unconditional delete or update exists in the codebase. A delayed or duplicated cancel therefore cannot free a seat now owned by another booking.
- If Redis and Postgres disagree, Postgres wins; Redis is rebuilt from it.

> **Erratum 1 (2026-12-06, Task 8).** `ownership_version` is drawn from one global Postgres sequence (`ownership_seq`), not a per-show one. The invariant is unchanged: every version is unique and never reused (a rolled-back reservation merely leaves a gap). A per-show counter would have forced every reservation of a show to serialize on one row; with the global sequence a reservation needs only `FOR SHARE` on `redis_generation` and `show_state`, so reservations do not block each other.
>
> **Erratum 2 (2026-12-06, Task 8).** Implementation notes that refine section 5: `reserved_until` is Postgres `statement_timestamp()` plus the clamped deadline (never the caller's clock); seat rows are inserted in seat-id order so overlapping reservations cannot deadlock on the unique index; a retry that finds the hold in `RESERVING` (an earlier attempt in flight or crashed) gets `409 RESERVE_IN_PROGRESS`, not `HOLD_INVALID`; after commit Redis is repaired with owner markers (`{"h":"booking:<id>","u":""}`) when the hold can no longer be moved to `RESERVED`; the recovery worker rebuilds the same markers lazily, once per show per generation (`rebuilt:{S}`).

> **Erratum 3 (2026-12-06, Task 9).** Refinements of sections 6 and 7. (a) `ConfirmSeats` and `ReleaseSeats` take the `(seatId, ownershipVersion)` pairs from `ReserveSeats` and must name every row the booking holds (whole booking only); confirm is all-or-nothing, locks the booking's rows `FOR UPDATE` in (show, seat) order and deliberately does not take the `redis_generation` / `show_state` locks (the Postgres rows are the authority and exist before payment). A confirmed row has `reserved_until = 'infinity'`; `SeatsConfirmed` is written only on the first transition. After the commit the Redis marker becomes non-expiring and the consumed hold is dropped; a Redis failure never fails the confirm, a `redis_repair` row written in the confirm transaction lets the sweeper redo it. (b) Release: a replay of an ownership that history shows as already released or expired is a no-op success (also after a rebook, the newer owner is never touched); any other version mismatch is `409 STALE_OWNERSHIP` and changes nothing; a CONFIRMED seat is released only with reason `CANCELLED`. (c) The sweeper expires each booking in its own transaction (`FOR UPDATE SKIP LOCKED`), selects candidates in SQL without payment-unknown rows inside `reserved_until + RESERVE_HARD_CAP` so they cannot starve the batch, and never touches CONFIRMED rows. The grace for payment-unknown bookings is computed, not stored: `reserved_until` is not rewritten, instead the Redis markers are extended to `reserved_until + hard cap` (on `PaymentUnknown`, and by the rebuild). (d) `processed_event` is keyed `(consumer, event_id)`.

> **Erratum 4 (2026-12-06, Task 9 fix round 1).** Correction to Erratum 3: a CONFIRMED seat's Redis owner marker has no TTL, so neither TTL nor rebuild cleans it up after a cancel; a failed Redis clear would strand the seat as `SEAT_HELD` forever. Every release, cancel and expiry therefore inserts a `redis_cleanup` row (migration 0005: booking, show, seat -> owner marker, stale hold id/user, attempts, next_attempt_at) in the SAME transaction that deletes the seat rows. After the commit the clear runs (compare-by-marker `ClearOwnerMarks`, plus dropping the stale hold, which deletes only keys naming that hold id, so a new owner's key is never touched) and deletes the row on success. A fresh row is invisible to the sweeper for 30 s (`cleanupGrace`, set in the INSERT) so the inline cleanup normally wins. The sweeper retries due rows oldest first: a short statement claims them (`FOR UPDATE SKIP LOCKED`, `attempts = attempts + 1`, `next_attempt_at` pushed out by an exponential backoff capped at 5 min), the Redis cleanup runs with no Postgres transaction open, and the row is deleted on success. `attempts` therefore counts claims; ERROR log from the 10th claim, retried indefinitely. A pure replay of Release also re-runs the clear. `booking_hold_flag` now holds only currently payment-unknown bookings: resolve events delete the row.

> **Erratum 5 (2026-12-06).** Migration 0004 changes the `processed_event` key to `(consumer, event_id)` in one step. See `docs/adr/0001-processed-event-key.md`: it is not rolling-update compatible with the first build and future migrations must use expand/contract.
>
> **Erratum 6 (2026-12-15, checkout burst load test).** Once `to_reserving.lua` has run, `ReserveSeats` no longer ties stage 2 (the Postgres transaction) to the caller's request context: the handoff runs under `context.WithoutCancel`, still bounded by `TxTimeout`. Booking's 3.5 s timeout used to cancel `COMMIT` ("context already done"), which was answered as "commit outcome unknown" and left the hold `RESERVING` with only the 10 s `RESERVING_TTL`; Booking's backed-off retry arrived after the TTL (`HOLD_INVALID`, the customer lost a seat that was never taken from them), and when the commit had in fact happened the seat was free in Redis until the retry repaired it, so another user could hold it and lose at `ReserveSeats` with `SEAT_CONFLICT` (stopped by the primary key). A genuine unknown commit (connection lost during `COMMIT`) is unchanged: untouched `RESERVING`, as in the table of Amendment 1.
>
> **Erratum 7 (2026-12-15, owner approved; changes the "Commit outcome unknown" row of Amendment 1).** When `COMMIT` returns an error (connection lost, or `TxTimeout` firing during it) the outcome is unknown. `ReserveSeats` now calls `restore_held.lua` (same attempt-id guard as Amendment 1), so the hold is `HELD` again at its original expiry: the TTL is not extended and the renewal count is untouched. It then reads the booking's rows once; if they exist it runs the `finishRedis` repair at once (`to_reserved.lua`, else owner markers over the restored hold). Why: a hold left `RESERVING` kept only the 10 s `RESERVING_TTL`; Booking's retry arrives 20 to 33 s later, so either the hold was gone (`HOLD_INVALID`, the commit never happened and the customer lost a seat nobody took, meanwhile free for another user) or the commit had landed and Postgres owned a seat Redis no longer showed (another user got a hold and lost at reserve with `SEAT_CONFLICT`, stopped by the primary key). Both worlds are correct now: rows present, the retry replays by `bookingId` and finishes Redis; rows absent, the retry commits normally. While the hold lives its seat keys stay owned, so no other user can hold seats Postgres owns, and the `seat_booking` primary key remains the arbiter. Not covered: if the commit landed, nobody retried and the hold expires on its own, the `PENDING_PAYMENT` rows stay until the expiry sweeper frees them at `reserved_until`, and Redis shows the seats free meanwhile (a hold there loses at reserve with `SEAT_CONFLICT`). Best effort as before: if the restore fails the `RESERVING_TTL` is still the backstop.

## 3. Redis hold script (`hold.lua`)

One versioned `.lua` file with unit tests against a real Redis. Inputs: `showId`, `userId`, `holdId` (random UUIDv4), `seatIds[]`, `ttl`, `generation`, `showVersion`.

**Validate everything first** (Lua cannot roll back partial writes), and return the first failing class:

1. `generation` equals the current known generation (else `STALE_GENERATION`, fail closed).
2. Seat count 1..6 (`CAP_EXCEEDED`), no duplicate IDs (`DUPLICATE_SEAT`), every ID exists in the show layout (`UNKNOWN_SEAT`).
3. User has no other active hold for this show (`ACTIVE_HOLD_EXISTS`).
4. Every `hold:{show}:{seat}` key is free; otherwise return the **list of failing seat IDs** (`SEAT_HELD`).

**Then write**, atomically: each seat key = `{holdId,userId}` with TTL; `hold:{holdId}` record (`userId, showId, showVersion, seatIds, createdAt, expiresAt, generation, state=HELD`); `INCR` the per-show counter; set `user-hold:{show}:{user}` -> `holdId` with the same TTL.

Returned fencing token: `(generation, counter)`.

Other scripts (all `.lua`, all tested): `renew.lua` (one renewal only, requires `holdId` + owner), `release_hold.lua`, `to_reserving.lua` (`HELD -> RESERVING`, verifies `holdId`/`userId`/generation, short TTL), `to_reserved.lua` / `abort_reserving.lua`.

Keys use a hash tag per show (`{show}`) so a future Redis Cluster keeps one show's keys in one slot. MVP runs a single Redis; this costs nothing and avoids a rewrite.

## 4. Generation fencing

`redis_generation` is one Postgres row: `(generation, redis_run_id)`.

- On startup and every N seconds each replica compares Redis `INFO server` `run_id` with the stored one.
- Mismatch (restart, restored snapshot, failover): take `pg_advisory_lock`, re-read, and if still mismatched bump `generation` and store the new `run_id` in **one transaction**; release the lock.
- Until the bump finishes, every replica **fails closed** for holds (503). A replica that loses the lock race re-reads and adopts the new generation.
- Old-generation holds never match the new generation; they are simply dead. Acceptable because paying customers are already protected by Postgres rows.

We never try to prove Redis continuity; we bump whenever continuity cannot be proven.

## 5. `ReserveSeats` (two-stage handoff)

Called by Booking: `ReserveSeats(holdId, userId, fencingToken, showVersion, bookingId, deadline)`.

1. **Redis:** `to_reserving.lua` atomically moves `HELD -> RESERVING` (verifies `holdId`, `userId`, generation) with ~10 s TTL. Other users still cannot take the seats.
2. **Postgres transaction:**
   - `SELECT ... FOR SHARE` on `redis_generation` row and on the show's `show_state` row. A generation bump takes the first `FOR UPDATE`; a show-change event takes the second `FOR UPDATE`; both serialize against reservations.
   - Check generation equals the token's, `showVersion` equals `show_state.show_version`, `show_state.status` is open for booking.
   - `INSERT` one `PENDING_PAYMENT` row per seat with `booking_id`, new `ownership_version`, `reserved_until = deadline`; write history rows and the `SeatsReserved` outbox event.
   - Commit. A unique violation means another booking owns the seat: return `CONFLICT` with the seat IDs, nothing committed.
3. **Redis:** `to_reserved.lua` marks `RESERVED` and sets key TTL to the reservation deadline so the seat map stays accurate. On Postgres failure, `abort_reserving.lua` releases the keys.
4. **Crash between steps:** the `RESERVING` TTL (~10 s) frees the Redis keys. A recovery worker rebuilds Redis from Postgres `PENDING_PAYMENT` + `CONFIRMED` rows.

Idempotency: `ReserveSeats` is keyed by `bookingId`. A retry for the same booking whose rows already exist returns success with the existing `ownership_version`s.

Why this order: the Postgres rows exist **before** payment starts, so a customer never pays for a seat that someone else's insert can still win.

> **Amendment 1 (2026-12-07, owner decision D7 of RFC 0002; approved and implemented by task A3 of the sub-project 3 plan).** A transient failure before the Postgres commit must not destroy the customer's hold. This replaces "On Postgres failure, `abort_reserving.lua` releases the keys" in step 3.
>
> | Outcome of an attempt | Hold afterwards |
> |---|---|
> | Pre-commit API error with status 503 (`DB_UNAVAILABLE`, `GENERATION_RECOVERING`) | back to `HELD`, original expiry |
> | Redis error from `to_reserving.lua` itself (the script may have run) | back to `HELD` if this attempt had moved it, else untouched |
> | Definitive (`SEAT_CONFLICT`, `HOLD_INVALID`, `SHOW_VERSION_MISMATCH`, `SHOW_NOT_BOOKABLE`, `SHOW_NOT_FOUND`, `BOOKING_ID_CONFLICT`, `RESERVATION_EXPIRED`, `INTERNAL`, any other error) | aborted and released, as before |
> | Commit outcome unknown | back to `HELD`, original expiry (replaced by erratum 7; was: untouched `RESERVING`) |
> | Process crash between stages | the `RESERVING` TTL frees the keys, as before |
> | Original hold expiry passed during the attempt | hold removed |
>
> - **Attempt guard.** Each call of `to_reserving.lua` carries a random attempt id, which the script stores in the hold record together with the hold's original expiry (`heldUntilMs`, `heldExpiresAt`). The Go gate returns the id even when the call returns an error. A client re-send of the same command (same id, hold still `RESERVING` and owning all its keys) answers ok and writes nothing.
> - A new script `restore_held.lua` moves `RESERVING -> HELD` after the same generation, owner and seat-list checks as `abort_reserving.lua`, and **only if the stored attempt id is the caller's** (`NOT_ATTEMPT` otherwise). So a failed attempt can never revert the hold that a concurrent retry has moved and is committing. Every key goes back to the original expiry: the TTL is never extended and the renewal count is untouched.
> - **`finishRedis` changes with it.** `BAD_STATE` from `to_reserved.lua` no longer means "already `RESERVED`", because a hold can be `HELD` again: it returns early only if the hold is confirmed to be `RESERVED`, otherwise it writes the owner markers.
> - Best effort: if the restore fails (Redis down, or a generation change, which invalidates the hold anyway), the `RESERVING` TTL frees the keys. Until then (at most `RESERVING_TTL`) a retry gets `409 RESERVE_IN_PROGRESS`, afterwards `HOLD_INVALID`. The same applies if a `to_reserving.lua` whose reply was lost executes only after the restore: the hold stays `RESERVING` until that TTL. Booking retries both codes (RFC 0002 section 5).
> - HTTP statuses, codes and `Retry-After` do not change.
>
> Tests required with the change: Lua tests for `restore_held.lua` (state, ownership, attempt id, original TTL, expired hold, stale generation) and reserve tests (`TestTransientFailureKeepsHold` and the cases of task A3) showing that a transient failure keeps the hold and the same `bookingId` retry succeeds, that another attempt's `RESERVING` hold is untouched, and that each definitive failure still releases it.

## 6. `ConfirmSeats` and release

`ConfirmSeats(bookingId)` (caller: Booking, after `PaymentSettled`):

```sql
UPDATE seat_booking SET status='CONFIRMED'
 WHERE booking_id = $1 AND ownership_version = $2 AND status = 'PENDING_PAYMENT';
```

Zero rows with all rows already `CONFIRMED` for this booking = success (idempotent). Zero rows otherwise (reservation expired or lost) = `RESERVATION_LOST`, which Booking turns into the automatic 100% refund. `SeatsConfirmed` is written to the outbox in the same transaction.

Release (payment failed, cancel, expiry):

```sql
DELETE FROM seat_booking WHERE show_id=$1 AND seat_id=$2
   AND booking_id=$3 AND ownership_version=$4;   -- conditional, never bare
```

plus a `seat_hold_history` row and `SeatsReleased` outbox event in the same transaction, then best-effort Redis key cleanup (Redis is cosmetic here; TTL cleans up anyway).

## 7. Expiry

- Redis TTL expires unreserved holds with no coordination needed.
- An **expiry sweeper** (Seat Service) releases `PENDING_PAYMENT` rows past `reserved_until`, using the conditional delete above. It **skips** rows whose booking is `PAYMENT_UNKNOWN` until reconciled or the hard cap passes (the "payment unknown" signal arrives as an event on `booking.events`; Seat keeps a small local table fed by it, never queries Booking's schema).
- Sweeper work is `FOR UPDATE SKIP LOCKED`, batch-sized, so replicas never fight.

## 8. Show changes

Catalog publishes `show_version` bumps and cancellations on `catalog.events`. Seat consumer (inbox-deduplicated):

1. Takes `show_state` row `FOR UPDATE` (serializes with in-flight `ReserveSeats`).
2. Updates version/status, commits.
3. Invalidates outstanding Redis holds for that show (delete keys by show hash tag set).

`ReserveSeats` with an outdated `showVersion` is rejected. Show cancel and reschedule are deferred (D20, `docs/deferred-scope.md`): there is no show-change saga and a show on sale is not changed. Seat's handling above and its rejection of an outdated `showVersion` stay.

## 9. Live seat feed

- Client gets a snapshot with `showVersion`/`feedVersion`, then subscribes over WebSocket.
- Updates carry a monotonically increasing `feedVersion` (per show, `INCR` in Redis). A gap triggers a fresh snapshot. Cross-replica fan-out via Redis pub/sub.
- The feed is a display aid only. It is never read by any booking decision.

## 10. API (internal gRPC/HTTP; final shape in the Seat plan)

| Operation | Caller | Idempotency | Auth |
|---|---|---|---|
| `Hold(showId, seatIds, admissionToken)` | Gateway (user JWT) | `holdId` returned; retry with same request-id returns the same hold | JWT re-validated in Seat; admission token for hot shows |
| `Renew(holdId)` | user | one renewal only | JWT + owner |
| `Release(holdId)` | user | safe to repeat | JWT + owner |
| `ReserveSeats(...)` | Booking | by `bookingId` | service identity |
| `ConfirmSeats(bookingId)` | Booking | by `bookingId` | service identity |
| `ReleaseSeats(bookingId)` | Booking | conditional | service identity |

Status codes: `409 SEAT_ALREADY_HELD` (expected contention, carries failing seat IDs), `429`, `503 SEAT_SERVICE_OVERLOADED` (also generation recovery / Redis down). Per-show concurrency bounded and metered.

## 11. Failure matrix

| Event | Outcome |
|---|---|
| Redis down | Holds fail closed (503). Existing Postgres reservations and confirms unaffected. No Postgres fallback that skips the lock. |
| Redis restart/restored/failover | `run_id` mismatch -> generation bump -> old holds dead; recovery rebuilds Redis from Postgres. |
| Two replicas detect mismatch together | Advisory lock; one bumps, the other adopts. |
| Seat crashes after step 1, before Postgres | `RESERVING` TTL frees keys; user retries hold. |
| Seat crashes after Postgres commit, before step 3 | Rows exist; recovery marks Redis `RESERVED` from Postgres; retry of `ReserveSeats` is idempotent. |
| Transient failure of `ReserveSeats` before commit (amendment 1) | The attempt that moved the hold restores it to `HELD` with its original expiry; a retry with the same `bookingId` can succeed. If the restore fails, the `RESERVING` TTL frees the keys. |
| Postgres down | `ReserveSeats`/`ConfirmSeats` fail; holds still work until TTL but nobody can pay; users see expiry. |
| Duplicate `ConfirmSeats` | No-op success. |
| Delayed release after rebook | `ownership_version` mismatch -> zero rows, no effect. |
| Duplicate/reordered `catalog.events` | Inbox dedupe + version compare (older version ignored). |
| Kafka down | Outbox accumulates; reservations and confirms still commit. |
| Clock skew between replicas | Deadlines are computed from Postgres `now()` for `reserved_until`; Redis TTLs are relative. |

## 12. Test plan

- **Lua unit tests** (real Redis, table-driven, `-race`): every validation branch; all-or-nothing under injected conflicts; no partial writes; failing-seat list exact; renew-once; state transitions.
- **Concurrency tests** (real Redis + Postgres): N goroutines race the same seats; exactly one wins; invariant SQL shows zero duplicates.
- **Fencing tests**: simulate `run_id` change mid-flight; stale generation rejected; two replicas bump once.
- **ReserveSeats fault injection** (Toxiproxy): kill between each step; assert recovery converges and no seat is double-owned.
- **Idempotency tests**: repeat `ReserveSeats`/`ConfirmSeats`/release; stale-version release is a no-op.
- **Early k6** (build-order item 2): single hot show, ramp to 1k then 10k VUs, then run the invariant SQL (`loadtest/`). Pass: zero discrepancies, hold p99 < 150 ms.

## 13. Decisions (all four approved 2026-12-06)

1. **Hash-tagged keys per show** (section 3): accepted unless you object; negligible cost.
2. **Expiry sweeper in Seat Service**, not a separate job: simpler, uses `SKIP LOCKED`.
3. **Local "payment unknown" table in Seat fed by events** (section 7) vs. Booking calling Seat to extend deadlines. Recommendation: events (no cross-service query, matches the spec).
4. **`reserved_until` hard cap** value (suggest 15 min total, 10 min base + one bounded extension): confirm.

## 14. Non-goals

Partial-seat cancellation, seat transfers, multi-region Redis, Redis Cluster operation (key layout is ready for it, nothing more).
