# Cancel a Show Implementation Plan

**Goal:** An admin cancels a show, and every buyer whose booking is live gets 100% back with no fee.

**Architecture:** Catalog marks the show cancelled and publishes the existing `ShowCancelled` event through its outbox. Seat already applies it (no Seat change). Booking records the show in `cancelled_show`, and one more deadline sweep moves each of that show's bookings down an existing path: expiry, compensation (B12) or cancel (B17, at 100%). Payment, the Ledger and the refund machinery are unchanged.

**Tech Stack:** Java / Spring Boot (Catalog, Booking, Notification), JSON Schema, React admin console.

**Spec:** `docs/design/2026-12-06-booking-engine-design.md`, `docs/rfcs/0002-booking-and-payment-saga.md` (sections 5.1, 6.7, 7), `docs/project-rules.md`. This plan brings back row 6 of `docs/deferred-scope.md` (cancel only, not reschedule), by owner decision of 2026-12-14.

**Prerequisite:** the show-creation task of `2026-12-14-admin-console.md` is merged (`AdminShows`, `AdminShowController`, `admin/src/pages/ShowsPage.tsx`).

## Global Constraints

- Every buyer of a cancelled show gets a 100% refund with no fee. Customer self-cancel slabs are unchanged.
- No new Ledger contract, no Payment code change, no envelope change.
- Every `docs/project-rules.md` section 3 invariant holds: one refund per booking with key `refund:{bookingId}`, refunds never above the payment, outbox for every event, inbox for every consumer, seats released only on `booking_id` + `ownership_version`, booking status only through `BookingMachine`.
- Migrations are forward-only and backward-compatible. No new dependency.
- Reschedule stays out: cancel, then create a new show.

## What happens to each booking state

| State when Booking learns of the cancel | What happens | Money |
|---|---|---|
| Seat hold only (no booking) | Seat drops the show's holds; new holds and reserves are refused | none |
| `PENDING`, `RESERVING_SEATS` | Left alone. Seat refuses the reserve (B4). If it got through first, the booking reaches `AWAITING_PAYMENT` and the sweep takes it | none |
| `AWAITING_PAYMENT`, not paid | B9: `EXPIRED`, reason `SHOW_CANCELLED`, seats released | none |
| `AWAITING_PAYMENT` paid, or `PAYMENT_UNKNOWN` | B12: `COMPENSATING`, seats released. Payment refunds whatever settled, now or later | 100% |
| `CONFIRMING_SEATS` | Left alone. The confirm finishes (`CONFIRMED`, then swept) or loses the seats (B15) | 100% |
| `CONFIRMED` | B17 with a 100% decision: tickets `VOID`, `CANCELLATION_PENDING`, release, `RefundRequested` | 100% |
| `CANCELLATION_PENDING`, `CANCELLED` (customer's own cancel) | Unchanged: their decision stands (open question 1) | slab |
| `COMPENSATING`, `REFUND_PENDING`, `REFUNDED` | Unchanged | already 100% |
| `FAILED_*`, `EXPIRED` | Unchanged. Money that settles late is refunded by B16 | none, or 100% |

**Races and recovery**

- Pay pressed after the cancel: `409 SHOW_CANCELLED`. A payment already in flight ends in B12, or in B6, confirm, then the sweep. Both refund 100%.
- Customer cancel after the cancel: quote and confirm answer `409 SHOW_CANCELLED`, so nobody pays a fee for a show that is off.
- Create after the cancel: Catalog pricing says `CANCELLED`, so `SHOW_CHANGED`. A create priced just before it is caught by the sweep.
- Duplicate events: inbox, plus `ON CONFLICT DO NOTHING`. Replicas: the sweep claim and the row lock.
- Crash: the sweep is driven by state, so it resumes. Lost `RefundRequested`: the refund obligation sweep reissues it. Lost `ShowCancelled`: the admin repeats the cancel, which publishes it again.

## Contract, state machine and invariant changes

| Change | Kind | Owner approval |
|---|---|---|
| `booking.refund-requested.v1`: `trigger` enum gains `SHOW_CANCELLED` | Additive (compat checker allows added enum values); version stays 1 | Not needed |
| `ShowCancelled` v1 gets its first producer | Schema unchanged | Not needed |
| New consumer group `booking-service-catalog` and its `.dlq` | New consumer | Not needed |
| `BookingMachine`: new trigger `SHOW_CANCELLED` (B9, B12, B17). No new state or transition; B17 gets a system actor | State machine (RFC 0002 5.1) | Covered by the 2026-12-14 decision |
| `cancellation.trigger = SHOW_CANCELLED`, `slabPercent 100`, `feePaise 0` | Second 100% exception to the slabs; defaults unchanged | Covered by the 2026-12-14 decision |
| Internal notification context and `BookingView` gain `showCancelled` | Additive API | Not needed |
| Section 3 invariants, envelope, audit grants, Ledger contract | No change | n/a |

---

### Task 1: Catalog cancels a show

**Files:**
- Create: `services/catalog/src/main/resources/db/migration/V4__show_cancelled.sql` (next free number)
- Modify: `services/catalog/src/main/java/dev/seatflow/catalog/show/{AdminShows,ShowSeeder}.java`, `api/{AdminShowController,PricingController,BrowseQueries}.java`
- Test: `services/catalog/src/test/java/dev/seatflow/catalog/AdminShowIT.java`

**Interfaces:**
- Produces: `POST /admin/v1/catalog/shows/{showId}/cancel`, header `Idempotency-Key`, body `{"reasonCode":"..."}`, answering 200 `{"showId"}`; refusals 404 `SHOW_NOT_FOUND`, 409 `SHOW_STARTED`, 403 `REAUTH_REQUIRED`.
- Produces: `GET /admin/v1/catalog/shows?date=YYYY-MM-DD` answering `[{showId, movieTitle, venueName, screenName, venueTz, startsAt, cancelled}]` (not yet started, at most 200).
- Produces: `ShowCancelled {showId, showVersion, reason}` on `catalog.events`; `GET /v1/shows/{showId}` gains `cancelled`.

- [ ] **Step 1: Failing tests** in `AdminShowIT`, on a show made through the create endpoint:
  - cancel answers 200; `show.cancelled_at` is set; `show_version` is 2; one `ShowCancelled` outbox row with actor role `admin`, `showVersion` 2 and the reason code;
  - a repeat answers 200, leaves `cancelled_at` and `show_version` alone and writes a second event with `showVersion` 2;
  - `GET /v1/shows` no longer lists it; `GET /v1/shows/{id}` has `"cancelled":true`; internal pricing says `"status":"CANCELLED"`;
  - a past show is `409 SHOW_STARTED`; an unknown id is 404; a customer is 403 and audited as `AdminActionDenied`;
  - `republish()` writes `ShowCancelled`, not `ShowUpserted`, for it.

Run `mvn -B verify -pl services/catalog -am`. Expected: FAIL (404 on the cancel route).

- [ ] **Step 2: Implement.** Migration:

```sql
-- A cancelled show is kept: it blocks the seeder from recreating its slot and lets a repeat publish again.
ALTER TABLE show ADD COLUMN cancelled_at timestamptz;
```

In `AdminShows`:

```java
public void cancel(UUID showId, String reason, Actor admin) {
    tx.executeWithoutResult(status -> {
        var row = jdbc.queryForList("SELECT starts_at, cancelled_at, show_version FROM show WHERE show_id = ? FOR UPDATE", showId)
                .stream().findFirst().orElseThrow(() -> new ApiException(404, "SHOW_NOT_FOUND"));
        long version = ((Number) row.get("show_version")).longValue();
        if (row.get("cancelled_at") == null) {
            if (!((Timestamp) row.get("starts_at")).toInstant().isAfter(clock.instant())) {
                throw new ApiException(409, "SHOW_STARTED");
            }
            version++;
            jdbc.update("UPDATE show SET cancelled_at = ?, show_version = ? WHERE show_id = ?",
                    Timestamp.from(clock.instant()), version, showId);
        }
        // also on a repeat: the operator's way to send a lost event again; consumers are idempotent
        outbox.add(new EventDraft("ShowCancelled", showId.toString(), admin, null,
                ShowSeeder.cancelledPayload(showId, version, reason)), ShowSeeder.TOPIC, showId.toString());
    });
}
```

`ShowSeeder.cancelledPayload` builds the three fields. `republish()` also selects `cancelled_at, show_version` and sends `ShowCancelled` (reason `REPUBLISH`) for cancelled shows. This matters: an `OPEN` upsert to a Seat that lost its rows would reopen the show. `PricingController.status` returns `CANCELLED` when `cancelled_at` is set. `BrowseQueries.where` adds `AND s.cancelled_at IS NULL`; `ShowDetail` gains `boolean cancelled`. The controller method follows `create`: `guard.run(auth, "CancelShow", target(showId), reasonOf(body), ...)`, `RecentLogin.require(auth)`, key required, `reasonCode` matching `[A-Za-z0-9_.:-]{1,64}`. The list uses `guard.viewed(auth, "ListShows", "shows")`.

- [ ] **Step 3:** Run the same command. Expected: PASS. Commit `feat(catalog): an admin can cancel a show`.

### Task 2: Booking refunds the show's bookings

**Files:**
- Create: `services/booking/src/main/resources/db/migration/V10__cancelled_show.sql`, `store/CancelledShowStore.java`, `app/CatalogEventConsumer.java`, `cancel/CancelDecision.java`
- Modify: `domain/{Trigger,BookingMachine,Sweep}.java`, `store/SweepStore.java`, `saga/DeadlineSweep.java`, `app/{BookingTransitions,RequestPayment}.java`, `cancel/CancelService.java`
- Modify: `libs/events/schema/payloads/booking.refund-requested.v1.json`, `deploy/compose/kafka/create-topics.sh` (`create booking-service-catalog.dlq 1`)
- Test: `BookingMachineTest`, new `ShowCancelledIT` (set up as `CancelIT`)

**Interfaces:**
- Consumes: `ShowCancelled` from Task 1.
- Produces: `CancelledShowStore.add(String showId, UUID eventId)`, `contains(String showId)`, `Optional<UUID> eventId(String showId)`; `CancelDecision.record(Booking b, Trigger trigger, Code code, Cancellation decision, Actor actor, String causationId, Instant now)` (caller's transaction, row locked); table `cancelled_show`.

- [ ] **Step 1: Failing machine test**, plus the new row in the existing grid table:

```java
@Test
void aCancelledShowUsesTheExistingPaths() {
    assertThat(decide(AWAITING_PAYMENT, SHOW_CANCELLED, Facts.NONE).transition()).isEqualTo(9);
    assertThat(decide(AWAITING_PAYMENT, SHOW_CANCELLED, new Facts(true, false)).transition()).isEqualTo(12);
    assertThat(decide(PAYMENT_UNKNOWN, SHOW_CANCELLED, new Facts(true, false)).transition()).isEqualTo(12);
    assertThat(decide(CONFIRMED, SHOW_CANCELLED, new Facts(true, true)).transition()).isEqualTo(17);
    for (BookingStatus s : EnumSet.complementOf(EnumSet.of(AWAITING_PAYMENT, PAYMENT_UNKNOWN, CONFIRMED))) {
        assertThat(decide(s, SHOW_CANCELLED, Facts.NONE).kind()).isEqualTo(Code.Kind.STALE);
    }
}
```

- [ ] **Step 2: Failing `ShowCancelledIT`**, one test per line; deliver `ShowCancelled`, then call `DeadlineSweep.tick()`:
  - `CONFIRMED` 1 hour before start (self-cancel would be refused): `CANCELLATION_PENDING`, tickets `VOID`, `cancellation` has trigger `SHOW_CANCELLED`, percent 100, fee 0; one `RefundRequested` for the full amount; the release is called with reason `CANCELLED`; then `CANCELLED`.
  - `AWAITING_PAYMENT` unpaid: `EXPIRED` / `SHOW_CANCELLED`. Paid and `PAYMENT_UNKNOWN`: `COMPENSATING` / `SHOW_CANCELLED` with `BookingCompensating`.
  - `CONFIRMING_SEATS`: untouched; after `CONFIRM_OK` the next tick cancels it at 100%.
  - A booking the customer already cancelled keeps its amounts; another show's booking is untouched.
  - The same event twice, and two ticks in parallel: one `RefundRequested`.
  - Pay, quote and cancel answer `409 SHOW_CANCELLED`.

Run `mvn -B verify -pl services/booking -am`. Expected: FAIL (compile).

- [ ] **Step 3: Migration.**

```sql
CREATE TABLE cancelled_show (
  show_id      text PRIMARY KEY,
  event_id     uuid NOT NULL,
  cancelled_at timestamptz NOT NULL DEFAULT now()
);
ALTER TABLE sweep_state DROP CONSTRAINT sweep_state_sweep_check;
ALTER TABLE sweep_state ADD CONSTRAINT sweep_state_sweep_check CHECK (sweep IN ('FLAG_LEAD','UNKNOWN_DEADLINE',
  'UNPAID_EXPIRY','RESERVE_DEADLINE','MISSING_EVENT','REFUND_OBLIGATION','SHOW_CANCELLED'));
```

- [ ] **Step 4: Consumer.** Same shape as `PaymentEventConsumer`: topic `catalog.events`, group `booking-service-catalog`, types `Set.of("ShowCancelled")`, and `inbox.once(GROUP, event.eventId(), () -> shows.add(showId, event.eventId()))` (`add` is `INSERT ... ON CONFLICT DO NOTHING`).

- [ ] **Step 5: Machine and sweep.** `SHOW_CANCELLED` is the last `Trigger` and the last `Sweep`. Grid row, and in `decide`'s `AWAITING_PAYMENT` block:

```java
row(Trigger.SHOW_CANCELLED, S, S, b(9), b(12), S, b(17), S, S, S, S, S, S, S, S);
// ...
if (trigger == Trigger.SHOW_CANCELLED) {
    return facts.paymentRequested() ? b(12) : b(9);
}
```

`SweepStore.query` (the age is zero):

```java
case SHOW_CANCELLED -> new Query("b.status IN ('AWAITING_PAYMENT','PAYMENT_UNKNOWN','CONFIRMED') "
        + "AND EXISTS (SELECT 1 FROM cancelled_show c WHERE c.show_id = b.show_id "
        + "AND now() >= c.cancelled_at + ? * interval '1 millisecond')",
        "(SELECT c.cancelled_at + ? * interval '1 millisecond' FROM cancelled_show c WHERE c.show_id = b.show_id)");
```

`DeadlineSweep.tick` adds `+ run(Sweep.SHOW_CANCELLED, Duration.ZERO)`, and `apply` adds `case SHOW_CANCELLED -> transitions.apply(due.bookingId(), Trigger.SHOW_CANCELLED, TriggerData.NONE);`.

- [ ] **Step 6: Effects.** Move the body of B17 from `CancelService.decide` (from `ObjectNode document` to the second `outbox.add`) into `CancelDecision.record`, unchanged apart from the parameters: `actor` and `actorId` come from the argument, `causationId` goes on both events. The release reason stays `CANCELLED`, because Seat deletes `CONFIRMED` rows only with that reason. `CancelService` calls it with the customer. In `BookingTransitions`:

```java
case 17 -> {
    UUID policy = bookings.policyTerms(b.bookingId()).orElseThrow().policyId();
    cancellations.record(b, trigger, code, new Cancellation("SHOW_CANCELLED", "show-cancelled:" + b.showId(),
            100, b.amountPaise(), 0, policy.toString()), SYSTEM,
            shows.eventId(b.showId()).map(UUID::toString).orElse(null), bookings.dbNow());
}
```

For B9 (`expired`), the event reason and `status_reason` are `SHOW_CANCELLED` when the trigger is. For case 12, use `String why = trigger == Trigger.SHOW_CANCELLED ? "SHOW_CANCELLED" : "SEATS_EXPIRED";` in `ending`, `release` and `compensating`.

- [ ] **Step 7: Guards.** `RequestPayment.start`, after the `paymentRequestedAt` replay check, and `CancelService.quote` and `decide`, after the ownership check (a `REPLAY` of the customer's own cancel still replays): `if (shows.contains(b.showId())) throw new ApiException(409, "SHOW_CANCELLED");`.

- [ ] **Step 8: Schema.** `"trigger": { "enum": ["CUSTOMER", "SHOW_CANCELLED"] }`. Payment needs no change: it computes `amount * 100 / 100`, fee 0. Add one `RefundRequested` case with `SHOW_CANCELLED`, `slabPercent` 100 to Payment's existing refund IT.

- [ ] **Step 9:** Run `mvn -B verify` and `make schema-compat`. Expected: PASS. Commit `feat(booking): refund every booking of a cancelled show in full`.

### Task 3: Tell the customer

**Files:**
- Modify: `services/booking/.../store/{BookingDetail,BookingStore}.java`, `api/{BookingView,NotificationContextController}.java`
- Modify: `services/notification/.../{BookingContext,MailTemplate,SendWorker}.java`
- Modify: `web/site/src/api/types.ts`, `lib/history.ts`, the seat picker page, the error words for `SHOW_CANCELLED` and `SHOW_NOT_BOOKABLE`
- Test: `NotificationContextIT`, the existing mail template and send worker tests, `history` unit test

**Interfaces:**
- Consumes: `cancelled_show`.
- Produces: `boolean showCancelled` on `BookingDetail`, `BookingView` and the notification context.

- [ ] **Step 1: Failing tests:** the context and `BookingView` carry `showCancelled: true`; the `CANCELLED` mail of a show cancel says the show was cancelled and names no fee; a customer's own cancel with a fee keeps today's text; a `CONFIRMED` mail for a cancelled show is closed unsent.
- [ ] **Step 2: Implement.** `DETAIL` selects `EXISTS (SELECT 1 FROM cancelled_show c WHERE c.show_id = booking.show_id) AS show_cancelled`. In `MailTemplate.message`, when `showCancelled`:
  - `CANCELLED` and fee 0: "The show was cancelled and your tickets are no longer valid. The full amount of {refund} goes back to your card."
  - `FAILED`, `EXPIRED`, `COMPENSATING`: "The show was cancelled, so no ticket was issued. Any amount that was charged is returned to your card in full."
  - other cases unchanged.

  `SendWorker.wanted` for `CONFIRMED` also needs `!showCancelled`. On the site, My bookings says "Show cancelled" (for a cancellation state, only when the fee is 0) and the seat picker says "This show was cancelled" when the show has `cancelled`.
- [ ] **Step 3:** Run `mvn -B verify` and `make web-check`. Expected: PASS. Commit `feat: say that a show was cancelled`.

### Task 4: Console button, end to end, documents

**Files:**
- Modify: `web/site/admin/src/pages/ShowsPage.tsx`, `admin/src/lib/words.ts`, `tools/checks/admin.sh`
- Create: `tests/e2e-checkout/src/test/java/dev/seatflow/e2e/CancelShowE2EIT.java`
- Modify: `docs/project-rules.md`, `docs/deferred-scope.md`, the spec, RFC 0002, RFC 0003

- [ ] **Step 1: Failing e2e**, reusing `CancelE2EIT`'s helpers: on one show make a confirmed booking and an unpaid one; cancel the show as the admin user; within 60 s the first is `CANCELLED` with refund status `SETTLED` for the full amount and the second `EXPIRED`; the seat map has no owned seat; a new hold is refused; `AuditTrailIT`'s search by `showId` shows `ShowCancelled` with the admin and `CancellationDecided`.
- [ ] **Step 2: Console.** Under the add form, a date input and the show list from Task 1. "Cancel show" asks "Cancel this show? Every booking is refunded in full. This cannot be undone.", requires a recent sign-in through `confirmed`, and posts `{"reasonCode":"VENUE_CANCELLED"}` with a fresh `Idempotency-Key`. A cancelled row shows "Cancelled" and a "Send again" button (same call). Replace "A show on sale cannot be changed or cancelled." with "A show on sale cannot be changed. Cancelling it refunds every booking in full."
- [ ] **Step 3: Documents.** `docs/project-rules.md`: sections 2 (Catalog, Booking), 3 none, 4 (the flow and the second 100% case), 6/7 topics. `deferred-scope.md`: rows 6 and 19 keep only reschedule and editing; row 5 records the answer to open question 1. Spec and RFC 0002: the grid row, the sweep, section 7.3 replaced by show cancel. RFC 0003 line 210: name `ShowCancelledIT`.
- [ ] **Step 4:** Run `make test lint web-check`, then `make test-e2e` (needs RAM for a full stack). Expected: PASS, both reconciliations clean. Commit `feat(admin): cancel a show from the console`.

## Known risks

- A customer who self-cancels in the few seconds between the admin's cancel and Booking consuming the event pays the slab fee.
- A `STUCK` confirm or release holds that booking until an operator fixes it (existing behaviour, already alerted).
- A full hot show means about 500 refunds at once; any that escalate are retried by hand on the Refunds page.
- A cancelled slot cannot be reused at the same screen and start time (`UNIQUE (screen_id, starts_at)`).

## Open questions (the plan builds the recommendation)

1. **Customers who cancelled themselves before the show was cancelled: refund their fee too?** Recommended: no. They ended their booking on the published terms, and a top-up needs a second refund per booking (Payment's `UNIQUE (booking_id)`, key `refund:{bookingId}`, reconciliation K5). If yes, it is its own task and needs approval for those three.
2. **How late may a show be cancelled?** Recommended: until its start time. After that, `409 SHOW_STARTED`.
